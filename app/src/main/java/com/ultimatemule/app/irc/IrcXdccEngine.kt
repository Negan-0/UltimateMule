package com.ultimatemule.app.irc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Motore mIRC + XDCC con Protezione/Offuscamento IP (+x/+i Cloaking, Anti-CTCP Leak, Proxy SOCKS5 e SSL).
 * Coda di scrittura rigorosamente sequenziale (FIFO) per evitare il rifiuto dell'handshake dai server IRC.
 *
 * FIX IRC-DCC1 (download nella scheda Download): ogni download DCC ha una riga
 * propria con PAUSA/RIPRENDI/ANTEPRIMA come eMule: i trasferimenti vivono in una
 * StateFlow pubblica (dccTransfers) che la scheda Download osserva e disegna.
 * FIX IRC-DCC2 (pausa per file): pauseDccDownload() chiude il socket DCC ma
 * LASCIA il .part in Temp: la ripartenza NON ricomincia da zero.
 * FIX IRC-DCC3 (ripresa): al momento della RIPRESA si richiede di nuovo il
 * pacchetto al bot; appena arriva il DCC SEND, se il .part esiste gia', parte
 * la trattativa DCC RESUME/ACCEPT (quella vera di mIRC):
 *   1) client -> bot: "DCC RESUME <file> <pos> <port>"
 *   2a) bot -> client: "DCC ACCEPT <file> <pos> <port>"  => il flusso dati
 *       riparte ESATTAMENTE dal byte <pos>: si appende e si ACKa da li'.
 *   2b) il bot non supporta la ripresa e riptara con un nuovo DCC SEND da
 *       zero: il client scarta (senza scrivere) i primi <pos> byte del flusso
 *       (gia' posseduti nel .part) e poi appende il resto: il risultato e'
 *       identico, nessun byte perso.
 * FIX IRC-DCC4 (anteprima): il .part resta sempre sul disco durante il
 * download (FileOutputStream in append + sync ogni secondo): l'ANTEPRIMA VLC
 * funziona in qualunque momento, come con eMule.
 * FIX IRC-DCC5 (velocita' reale): la velocita' mostrata e' quella misurata
 * sul socket (KB/s), non un numero fisso.
 */
class IrcXdccEngine(
    val server: String,
    private val port: Int,
    private val nickname: String,
    private val incomingDir: File,
    private val tempDir: File,
    private val scope: CoroutineScope,
    private val useSsl: Boolean = false,
    private val ipCloakMode: Boolean = true,
    private val blockCtcpInfo: Boolean = true,
    private val socksProxyHost: String = "",
    private val socksProxyPort: Int = 0,
    private val autoJoinChannel: String? = null,
    private val autoAcceptDcc: Boolean = true
) {

    data class DccOffer(
        val botNick: String,
        val filename: String,
        val ip: String,
        val port: Int,
        val size: Long
    )

    data class IrcChannelInfo(
        val channel: String,
        val usersCount: Int,
        val topic: String
    )

    data class ChannelPackItem(
        val server: String,
        val channel: String,
        val botNick: String,
        val packNumber: Int,
        val filename: String,
        val fileExtension: String,
        val sizeText: String
    )

    /**
     * FIX IRC-DCC1: stato di UN download DCC, con gli stessi concetti di
     * Ed2kTransfer (nome, byte ricevuti/totali, velocita', pausa, completato,
     * errore, file .part) cosi' la scheda Download lo disegna uguale agli altri.
     */
    data class DccTransfer(
        val id: String,
        val botNick: String,
        val fileName: String,
        val totalBytes: Long,
        val receivedBytes: Long = 0L,
        val speedKbps: Long = 0L,
        val paused: Boolean = false,
        val completed: Boolean = false,
        val error: String? = null,
        val partFile: File? = null,
        val finalFile: File? = null,
        val statusText: String = "In attesa del bot..."
    )

    companion object {
        val sharedChannelPacks: MutableMap<String, ChannelPackItem> =
            Collections.synchronizedMap(linkedMapOf())

        /** FIX IRC-DCC1: stato di tutti i download DCC visibili alla scheda Download. */
        private val _dccTransfers = MutableStateFlow<List<DccTransfer>>(emptyList())
        val dccTransfers: StateFlow<List<DccTransfer>> = _dccTransfers.asStateFlow()

        private fun updateDccTransfer(id: String, transform: (DccTransfer) -> DccTransfer) {
            synchronized(_dccTransfers) {
                val list = _dccTransfers.value.toMutableList()
                val idx = list.indexOfFirst { it.id == id }
                if (idx >= 0) {
                    list[idx] = transform(list[idx])
                    _dccTransfers.value = list
                }
            }
        }

        private fun addDccTransfer(transfer: DccTransfer) {
            synchronized(_dccTransfers) {
                val list = _dccTransfers.value.toMutableList()
                // FIX IRC-DCC3: se lo stesso file e' gia' in lista (ripresa), si
                // aggiorna la riga esistente, non si duplica.
                val existing = list.indexOfFirst { it.id == transfer.id }
                if (existing >= 0) list[existing] = transfer
                else list.add(0, transfer)
                _dccTransfers.value = list
            }
        }

        private fun removeDccTransferById(id: String) {
            synchronized(_dccTransfers) {
                _dccTransfers.value = _dccTransfers.value.filter { it.id != id }
            }
        }

        fun findDccTransfer(id: String): DccTransfer? =
            _dccTransfers.value.firstOrNull { it.id == id }

        /** FIX IRC-1/2: catena di porte di fallback provate in ordine. */
        private val PORT_FALLBACKS = intArrayOf(6667, 6697, 7000, 6660)
        private const val CONNECT_TIMEOUT_MS = 15_000
    }

    sealed class Event {
        data class Log(val text: String) : Event()
        data class Connected(val server: String, val cloaked: Boolean) : Event()
        data class ChannelJoined(val channel: String, val allJoined: Set<String>) : Event()
        data class ChannelMessage(val from: String, val target: String, val text: String) : Event()
        data class ChannelUsers(val channel: String, val users: List<String>) : Event()
        data class PrivateMessage(val from: String, val text: String) : Event()
        data class ChannelListStart(val server: String) : Event()
        data class ChannelListItem(val info: IrcChannelInfo) : Event()
        data class ChannelListEnd(val totalFound: Int) : Event()
        data class ChannelPacksDiscovered(val packs: List<ChannelPackItem>) : Event()
        data class DccOfferReceived(val offer: DccOffer) : Event()
        data class DownloadProgress(
            val filename: String,
            val partFile: File,
            val received: Long,
            val total: Long,
            val speedBps: Long
        ) : Event()
        data class DownloadComplete(val file: File) : Event()
        data class DownloadFailed(val filename: String, val reason: String) : Event()
        data class Disconnected(val reason: String) : Event()
    }

    val events = MutableSharedFlow<Event>(extraBufferCapacity = 512)

    private var socket: Socket? = null
    private var reader: BufferedReader? = null
    private var writer: OutputStreamWriter? = null
    private var connectionJob: Job? = null
    private var writerJob: Job? = null
    private var outgoingQueue = Channel<String>(Channel.UNLIMITED)

    private var activeNick: String = nickname
    private var isRegisteredOnServer: Boolean = false
    private var listedChannelCount = 0

    /** FIX IRC-DCC2: socket dei download DCC aperti, per id trasferimento. */
    private val dccSockets = Collections.synchronizedMap(linkedMapOf<String, Socket>())
    /** FIX IRC-DCC2: id dei trasferimenti messi in pausa dall'utente. */
    private val dccPausedIds = Collections.synchronizedSet(mutableSetOf<String>())
    /** FIX IRC-DCC3: (bot, pack) da richiedere alla RIPRESA, per id. */
    private val resumeRequests = Collections.synchronizedMap(linkedMapOf<String, Pair<String, Int>>())
    /**
     * FIX IRC-DCC3: offerte DCC SEND in attesa: se il .part esiste si manda prima
     * "DCC RESUME" e si aspetta l'ACCEPT del bot prima di collegarsi al socket.
     * Chiave = transferId, valore = offerta in sospeso.
     */
    private val pendingResumeOffers = Collections.synchronizedMap(linkedMapOf<String, DccOffer>())

    var connectedPort: Int = 0
        private set

    val joinedChannels = linkedSetOf<String>()
    var currentChannel: String? = null
        private set

    var queryTarget: String? = null
        private set

    private val channelUsersByChannel = linkedMapOf<String, List<String>>()
    private val pendingNamesByChannel = linkedMapOf<String, List<String>>()

    fun requestChannelUsers(channel: String? = null): List<String> {
        val ch = channel ?: currentChannel ?: return emptyList()
        val cached = channelUsersByChannel[ch]
        sendRaw("NAMES $ch")
        return cached.orEmpty()
    }

    private val botPackRegex = Regex("""#(\d+)\s+\d*x?\s*\[\s*([0-9.,]+\s*[KMGTPBi]+)\s*]\s+(.+)""", RegexOption.IGNORE_CASE)

    fun connect() {
        if (connectionJob?.isActive == true) return
        isRegisteredOnServer = false
        activeNick = sanitizeNickname(nickname)
        outgoingQueue = Channel(Channel.UNLIMITED)

        connectionJob = scope.launch(Dispatchers.IO) {
            var lastError: String = "nessun tentativo"
            try {
                val wanted = if (port in 1..65535) port else 0
                val chain = buildList {
                    if (wanted > 0) add(wanted)
                    PORT_FALLBACKS.filter { it != wanted }.forEach { add(it) }
                }

                val proxyInfo = if (socksProxyHost.isNotBlank() && socksProxyPort > 0) {
                    " tramite Proxy SOCKS5 ($socksProxyHost:$socksProxyPort)"
                } else {
                    ""
                }
                emitLog("Connessione a $server$proxyInfo: porte in cascata ${chain.joinToString("/")}...")

                var connected = false
                for ((index, candidatePort) in chain.withIndex()) {
                    val tls = useSsl && candidatePort == 6697
                    try {
                        emitLog("Tentativo ${index + 1}/${chain.size}: $server:$candidatePort${if (tls) " (SSL)" else ""}...")
                        val rawSocket = createProtectedSocket(candidatePort, tls)
                        socket = rawSocket
                        connectedPort = candidatePort
                        reader = rawSocket.getInputStream().bufferedReader(Charsets.UTF_8)
                        val outWriter = OutputStreamWriter(rawSocket.getOutputStream(), Charsets.UTF_8)
                        writer = outWriter
                        connected = true
                        break
                    } catch (e: Exception) {
                        lastError = "${candidatePort}: ${e.message ?: e.javaClass.simpleName}"
                        emitLog("Porta $candidatePort non accettata (${e.message ?: e.javaClass.simpleName})")
                        try { socket?.close() } catch (_: Exception) {}
                        socket = null
                    }
                }

                if (!connected) {
                    emitLog("Impossibile collegarsi a $server: tutte le porte tentate. Ultimo errore: $lastError")
                    events.tryEmit(Event.Disconnected("Connessione fallita (porte: ${chain.joinToString("/")})"))
                    return@launch
                }

                emitLog("Collegato a $server:$connectedPort! Handshake IRC in corso...")

                writerJob = launch(Dispatchers.IO) {
                    for (cmdLine in outgoingQueue) {
                        try {
                            writer?.write(cmdLine + "\r\n")
                            writer?.flush()
                        } catch (e: Exception) {
                            break
                        }
                    }
                }

                val anonIdent = "u" + (1000..9999).random()
                sendRaw("NICK $activeNick")
                sendRaw("USER $anonIdent 8 * :mIRC Client")

                while (isActive) {
                    val line = reader?.readLine() ?: break
                    handleLine(line)
                }
            } catch (e: Exception) {
                emitLog("Errore connessione IRC ($server): ${e.message}")
            } finally {
                writerJob?.cancel()
                events.tryEmit(Event.Disconnected("Connessione terminata ($server:$connectedPort)"))
            }
        }
    }

    private fun sanitizeNickname(raw: String): String {
        val clean = raw.replace(Regex("[^a-zA-Z0-9_\\-\\[\\]]"), "")
        return if (clean.length < 3 || clean[0].isDigit()) {
            "Mule" + (1000..9999).random()
        } else {
            clean.take(15)
        }
    }

    private fun createProtectedSocket(candidatePort: Int, tls: Boolean): Socket {
        val useProxy = socksProxyHost.isNotBlank() && socksProxyPort in 1..65535
        val baseSocket = if (useProxy) {
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(socksProxyHost.trim(), socksProxyPort))
            Socket(proxy).apply {
                soTimeout = 0
                keepAlive = true
                connect(InetSocketAddress(server, candidatePort), CONNECT_TIMEOUT_MS)
            }
        } else {
            Socket().apply {
                soTimeout = 0
                keepAlive = true
                connect(InetSocketAddress(server, candidatePort), CONNECT_TIMEOUT_MS)
            }
        }

        return if (tls) {
            val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, trustAllCerts, SecureRandom())
            val sslSocket = sslContext.socketFactory.createSocket(baseSocket, server, candidatePort, true)
            sslSocket
        } else {
            baseSocket
        }
    }

    fun disconnect() {
        sendRaw("QUIT :Client closed")
        writerJob?.cancel()
        connectionJob?.cancel()
        // FIX IRC-DCC2: alla disconnessione si fermano anche i download DCC
        // (i .part restano in Temp: la ripresa e' possibile al prossimo giro).
        pauseAllDccDownloads()
        joinedChannels.clear()
        currentChannel = null
        isRegisteredOnServer = false
        try { socket?.close() } catch (_: Exception) {}
    }

    fun executeMircCommand(rawInput: String) {
        val input = rawInput.trim()
        if (input.isEmpty()) return

        if (!input.startsWith("/")) {
            val target = currentChannel ?: queryTarget
            if (!target.isNullOrBlank()) {
                sendMessage(target, input)
                if (target.startsWith("#")) {
                    events.tryEmit(Event.ChannelMessage(activeNick, target, input))
                } else {
                    emitLog("-> [$target] $input")
                }
            } else {
                emitLog("Nessun canale o query attiva. Usa /join #canale o /query nick")
            }
            return
        }

        val parts = input.substring(1).split(" ", limit = 3)
        val cmd = parts[0].lowercase()
        val arg1 = parts.getOrNull(1).orEmpty()
        val arg2 = parts.getOrNull(2).orEmpty()

        when (cmd) {
            "list" -> {
                listedChannelCount = 0
                events.tryEmit(Event.ChannelListStart(server))
                if (arg1.isNotBlank()) sendRaw("LIST $arg1") else sendRaw("LIST")
                emitLog("Scansione canali (/list) avviata...")
            }
            "join", "j" -> {
                if (arg1.isNotBlank()) {
                    arg1.split(",").forEach { ch ->
                        if (ch.isNotBlank()) joinChannel(ch.trim())
                    }
                }
            }
            "part", "leave" -> {
                val ch = if (arg1.isNotBlank()) arg1 else currentChannel.orEmpty()
                if (ch.isNotBlank()) {
                    sendRaw("PART $ch")
                    joinedChannels.remove(ch)
                    currentChannel = joinedChannels.lastOrNull()
                    emitLog("Uscito da $ch")
                }
            }
            "close" -> {
                if (queryTarget != null) {
                    emitLog("Query privata con ${queryTarget} chiusa")
                    queryTarget = null
                }
            }
            "msg", "privmsg", "query" -> {
                if (arg1.isNotBlank() && arg2.isNotBlank()) {
                    sendMessage(arg1, arg2)
                    emitLog("-> [$arg1] $arg2")
                }
                if (cmd == "query" && arg1.isNotBlank()) {
                    queryTarget = arg1
                    emitLog("Query privata aperta con $arg1 (il testo va' in privato)")
                }
            }
            "nick" -> if (arg1.isNotBlank()) {
                activeNick = sanitizeNickname(arg1)
                sendRaw("NICK $activeNick")
            }
            "whois" -> if (arg1.isNotBlank()) sendRaw("WHOIS $arg1")
            "names" -> {
                val ch = if (arg1.isNotBlank()) arg1 else currentChannel.orEmpty()
                if (ch.isNotBlank()) sendRaw("NAMES $ch")
            }
            else -> sendRaw(input.substring(1))
        }
    }

    fun requestChannelList() = executeMircCommand("/list")

    fun joinMultipleChannels(channels: List<String>) {
        channels.forEach { joinChannel(it) }
    }

    fun joinChannel(channel: String) {
        val ch = if (channel.startsWith("#")) channel else "#$channel"
        currentChannel = ch
        joinedChannels.add(ch)
        sendRaw("JOIN $ch")
        emitLog("Ingresso nel canale $ch...")
        events.tryEmit(Event.ChannelJoined(ch, joinedChannels.toSet()))
    }

    fun sendSearchCommandToActiveChannels(query: String) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        joinedChannels.forEach { ch ->
            sendMessage(ch, "@find $clean")
            sendMessage(ch, "!search $clean")
        }
    }

    private fun extractFileExt(filename: String): String {
        val ext = filename.substringAfterLast('.', "").uppercase()
        return if (ext.length in 2..4) ext else "FILE"
    }

    fun sendMessage(target: String, text: String) = sendRaw("PRIVMSG $target :$text")

    fun requestPack(botNick: String, packNumber: Int) {
        sendRaw("PRIVMSG $botNick :xdcc send #$packNumber")
        emitLog("Richiesto pacchetto #$packNumber al bot $botNick")
        // FIX IRC-DCC3: si ricorda (bot, pack) per ogni download: alla RIPRESA
        // si sa esattamente cosa chiedere di nuovo al bot.
        lastRequestedPack[botNick] = packNumber
    }

    /** FIX IRC-DCC3: ultimo pacchetto richiesto per bot (per la ripresa DCC). */
    private val lastRequestedPack = Collections.synchronizedMap(linkedMapOf<String, Int>())

    // =========================================================================
    // FIX IRC-DCC2/3: PAUSA / RIPRESA / RIMUOVI del download DCC per file.
    // =========================================================================

    /**
     * FIX IRC-DCC2: mette in PAUSA un download DCC: chiude il socket dati ma
     * il .part resta in Temp con tutti i byte gia' ricevuti.
     */
    fun pauseDccDownload(transferId: String) {
        dccPausedIds.add(transferId)
        try { dccSockets.remove(transferId)?.close() } catch (_: Exception) {}
        updateDccTransfer(transferId) {
            it.copy(paused = true, speedKbps = 0L, statusText = "In pausa (byte conservati: ${it.receivedBytes})")
        }
        emitLog("Download DCC in pausa: ${findDccTransfer(transferId)?.fileName ?: transferId}")
    }

    /**
     * FIX IRC-DCC3: RIPRENDE il download in pausa: si richiede lo stesso
     * pacchetto allo stesso bot; quando il bot riptira il DCC SEND, il .part
     * esiste gia' e parte la trattativa DCC RESUME (vedi handleCtcpDccSend).
     */
    fun resumeDccDownload(transferId: String) {
        val transfer = findDccTransfer(transferId) ?: return
        if (transfer.completed) return
        dccPausedIds.remove(transferId)
        updateDccTransfer(transferId) {
            it.copy(paused = false, error = null, statusText = "Ripresa: richiesta del pacchetto al bot...")
        }
        // FIX IRC-DCC3: la coppia (bot, pack) della ripresa viene da
        // resumeRequests (se registrata) o dall'ultimo pacchetto chiesto al
        // bot del trasferimento (lastRequestedPack).
        val request = resumeRequests[transferId]
            ?: lastRequestedPack[transfer.botNick]?.let { pack -> transfer.botNick to pack }
        if (request != null) {
            requestPack(request.first, request.second)
            emitLog("Richiesta di ripresa inviata a ${request.first} per il pacchetto #${request.second}")
        } else {
            updateDccTransfer(transferId) {
                it.copy(statusText = "Ripresa: in attesa del nuovo DCC SEND dal bot...")
            }
        }
    }

    /** Mette in pausa tutti i download DCC (usato alla disconnessione IRC). */
    fun pauseAllDccDownloads() {
        _dccTransfers.value
            .filter { !it.completed && !it.paused }
            .forEach { pauseDccDownload(it.id) }
    }

    /** Rimuove il trasferimento dall'elenco (il .part NON viene cancellato). */
    fun removeDccDownload(transferId: String, deletePart: Boolean = false) {
        dccPausedIds.add(transferId)
        try { dccSockets.remove(transferId)?.close() } catch (_: Exception) {}
        if (deletePart) {
            findDccTransfer(transferId)?.partFile?.let { part ->
                try { if (part.exists()) part.delete() } catch (_: Exception) {}
            }
        }
        removeDccTransferById(transferId)
        resumeRequests.remove(transferId)
        pendingResumeOffers.remove(transferId)
    }

    private fun sendRaw(line: String) {
        outgoingQueue.trySend(line)
    }

    private fun emitLog(text: String) = events.tryEmit(Event.Log(text))

    private fun handleLine(line: String) {
        if (line.startsWith("PING ", ignoreCase = true)) {
            val token = line.substring(5).trim()
            sendRaw("PONG $token")
            return
        }

        val msg = parseLine(line)
        when (msg.command.uppercase()) {
            "PING" -> {
                val token = msg.trailing ?: msg.params.firstOrNull().orEmpty()
                sendRaw("PONG :$token")
            }
            "001" -> {
                isRegisteredOnServer = true
                msg.params.firstOrNull()?.takeIf { it.isNotBlank() }?.let { confirmedNick ->
                    activeNick = confirmedNick
                }
                if (ipCloakMode) {
                    sendRaw("MODE $activeNick +ix")
                    emitLog("Scudo Privacy IRC attivato: MODE $activeNick +ix")
                }
                emitLog("Registrazione completata su $server:$connectedPort (benvenuto $activeNick)")
                events.tryEmit(Event.Connected(server, ipCloakMode))
                autoJoinChannel?.takeIf { it.isNotBlank() }?.let { joinChannel(it) }
            }
            "396" -> {
                val maskedHost = msg.params.getOrNull(1) ?: "vhost.cloaked"
                emitLog("IP Offuscato dal Server: ora appari come '$maskedHost'")
            }
            "JOIN" -> {
                val who = msg.prefix?.substringBefore('!').orEmpty()
                val ch = msg.trailing ?: msg.params.firstOrNull().orEmpty()
                if (who.equals(activeNick, ignoreCase = true) && ch.startsWith("#")) {
                    joinedChannels.add(ch)
                    currentChannel = ch
                    events.tryEmit(Event.ChannelJoined(ch, joinedChannels.toSet()))
                }
            }
            "321" -> {
                listedChannelCount = 0
                events.tryEmit(Event.ChannelListStart(server))
            }
            "322" -> {
                val chName = msg.params.getOrNull(1) ?: return
                val count = msg.params.getOrNull(2)?.toIntOrNull() ?: 0
                val topic = msg.trailing.orEmpty()
                if (chName.startsWith("#")) {
                    listedChannelCount++
                    events.tryEmit(Event.ChannelListItem(IrcChannelInfo(chName, count, topic)))
                }
            }
            "323" -> {
                events.tryEmit(Event.ChannelListEnd(listedChannelCount))
                emitLog("Fine /list: trovati $listedChannelCount canali.")
            }
            "332" -> {
                val topicChannel = msg.params.getOrNull(1) ?: return
                val topicText = msg.trailing.orEmpty()
                if (topicText.isNotBlank()) emitLog("Topic $topicChannel: $topicText")
            }
            "TOPIC" -> {
                val topicChannel = msg.params.firstOrNull() ?: return
                val topicText = msg.trailing.orEmpty()
                if (topicText.isNotBlank()) emitLog("Topic $topicChannel: $topicText")
            }
            "353" -> {
                val namesChannel = msg.params.getOrNull(2)?.trim() ?: return
                val rawNicks = msg.trailing.orEmpty().trim()
                if (namesChannel.startsWith("#") && rawNicks.isNotBlank()) {
                    val users = rawNicks.split(' ')
                        .map { it.trim().trimStart('@', '+', '.', '%', '~', '&').removePrefix("\u0003") }
                        .filter { it.isNotBlank() && it != activeNick }
                    if (users.isNotEmpty()) {
                        pendingNamesByChannel[namesChannel] =
                            (pendingNamesByChannel[namesChannel] ?: emptyList()) + users
                    }
                }
            }
            "366" -> {
                val namesChannel = msg.params.getOrNull(1)?.trim() ?: return
                val users = pendingNamesByChannel.remove(namesChannel) ?: return
                channelUsersByChannel[namesChannel] = users
                events.tryEmit(Event.ChannelUsers(namesChannel, users))
                emitLog("Utenti in $namesChannel: ${users.size} (bot e persone)")
            }
            "433", "432" -> {
                activeNick = "Mule" + (10000..99999).random()
                emitLog("Cambio nick automatico in $activeNick...")
                sendRaw("NICK $activeNick")
            }
            "451" -> {
                if (!isRegisteredOnServer) {
                    val anonIdent = "u" + (1000..9999).random()
                    sendRaw("NICK $activeNick")
                    sendRaw("USER $anonIdent 8 * :mIRC Client")
                }
            }
            "NOTICE" -> {
                val from = msg.prefix?.substringBefore('!') ?: "Server"
                val text = msg.trailing.orEmpty()
                if (text.startsWith('\u0001')) {
                    handleCtcp(from, text.trim('\u0001'))
                } else {
                    // FIX IRC-DCC3: il bot risponde alla RESUME in NOTICE:
                    // "DCC RESUME accepted/rejected" va' mostrato come log di ripresa.
                    if (text.contains("Resume", ignoreCase = true)) {
                        emitLog("[resume] $from: $text")
                    } else {
                        emitLog("[$from] $text")
                    }
                    checkAndCaptureBotAnnouncement(from, currentChannel ?: "#irc", text)
                }
            }
            "PRIVMSG" -> handlePrivmsg(msg)
            "ERROR" -> emitLog("Server: ${msg.trailing}")
        }
    }

    private fun handlePrivmsg(msg: IrcMessage) {
        val from = msg.prefix?.substringBefore('!') ?: "?"
        val target = msg.params.firstOrNull() ?: return
        val text = msg.trailing ?: return

        if (text.startsWith('\u0001')) {
            handleCtcp(from, text.trim('\u0001'))
        } else if (!target.startsWith("#")) {
            events.tryEmit(Event.PrivateMessage(from, text))
        } else {
            events.tryEmit(Event.ChannelMessage(from, target, text))
            checkAndCaptureBotAnnouncement(from, target, text)
        }
    }

    private fun checkAndCaptureBotAnnouncement(botNick: String, channel: String, text: String) {
        val cleanText = text.replace(Regex("\\x03\\d{0,2}(,\\d{1,2})?|[\\x02\\x0F\\x16\\x1D\\x1F]"), "").trim()
        val match = botPackRegex.find(cleanText) ?: return
        val packNum = match.groupValues[1].toIntOrNull() ?: return
        val sizeStr = match.groupValues[2].trim()
        val fileName = match.groupValues[3].trim()

        val item = ChannelPackItem(
            server = server,
            channel = if (channel.startsWith("#")) channel else (currentChannel ?: "#xdcc"),
            botNick = botNick,
            packNumber = packNum,
            filename = fileName,
            fileExtension = extractFileExt(fileName),
            sizeText = sizeStr
        )
        sharedChannelPacks["${botNick}#${packNum}"] = item
        events.tryEmit(Event.ChannelPacksDiscovered(listOf(item)))
    }

    private fun handleCtcp(from: String, payload: String) {
        val upper = payload.uppercase()
        if (upper.startsWith("DCC ")) {
            handleCtcpDcc(from, payload)
            return
        }

        if (upper.startsWith("PING")) {
            val arg = payload.substringAfter("PING", "").trim()
            sendRaw("NOTICE $from :\u0001PING $arg\u0001")
            return
        }

        if (blockCtcpInfo) {
            if (upper.startsWith("VERSION")) {
                sendRaw("NOTICE $from :\u0001VERSION mIRC v7.72\u0001")
                emitLog("Protetto da scansione CTCP VERSION di $from (Risposto: mIRC PC)")
            } else {
                emitLog("Bloccata richiesta di tracciamento CTCP ($upper) da $from")
            }
        }
    }

    /**
     * FIX IRC-DCC3: gestione del trio CTCP DCC: SEND / ACCEPT / RESUME.
     *
     * SEND   -> nuovo pacchetto in arrivo: se il .part esiste con dei byte si
     *           manda DCC RESUME e si attende ACCEPT (non ci si collega!),
     *           altrimenti si scarica subito da zero.
     * ACCEPT -> il bot onora la ripresa: ci si collega e si appende da <pos>.
     * RESUME -> (noi non lo riceviamo mai come client) ignorato.
     */
    private fun handleCtcpDcc(from: String, payload: String) {
        val args = payload.removePrefix("DCC ").trim()
        val verb = args.substringBefore(' ').uppercase()

        when (verb) {
            "ACCEPT" -> {
                // "DCC ACCEPT <filename> <position> <port>"
                val parts = args.removePrefix("ACCEPT ").trim().split(' ').filter { it.isNotBlank() }
                val filename = parts.getOrNull(0) ?: return
                val position = parts.getOrNull(1)?.toLongOrNull() ?: return
                val port = parts.getOrNull(2)?.toIntOrNull() ?: 0

                val transferId = transferIdOf(from, sanitizeFilename(filename))
                val offer = pendingResumeOffers.remove(transferId)
                if (offer != null && offer.port == port) {
                    emitLog("DCC ACCEPT da $from: ripresa autorizzata dal byte $position")
                    events.tryEmit(Event.DccOfferReceived(offer))
                    if (autoAcceptDcc) {
                        scope.launch(Dispatchers.IO) {
                            startDccDownload(offer, resumeFromByte = position)
                        }
                    }
                }
            }
            "RESUME" -> {
                // Arriva solo se QUALCUNO chiede a noi la ripresa: non applicabile.
            }
            "SEND" -> {
                val offer = parseDccSend(from, payload) ?: return
                events.tryEmit(Event.DccOfferReceived(offer))

                val safeName = sanitizeFilename(offer.filename)
                val transferId = transferIdOf(offer.botNick, safeName)
                val partFile = File(tempDir, "$safeName.part")
                val existingBytes = if (partFile.exists()) partFile.length() else 0L

                if (autoAcceptDcc && existingBytes in 1 until offer.size) {
                    // FIX IRC-DCC3: .part gia' presente -> trattativa RESUME:
                    // si chiede al bot di ripartire da existingBytes e si aspetta
                    // l'ACCEPT prima di collegarsi (come fa mIRC).
                    addDccTransfer(
                        DccTransfer(
                            id = transferId,
                            botNick = offer.botNick,
                            fileName = safeName,
                            totalBytes = offer.size,
                            receivedBytes = existingBytes,
                            paused = false,
                            completed = false,
                            partFile = partFile,
                            statusText = "Ripresa DCC: attesa ACCEPT dal bot (byte $existingBytes)"
                        )
                    )
                    pendingResumeOffers[transferId] = offer
                    sendRaw("PRIVMSG ${offer.botNick} :\u0001DCC RESUME ${offer.filename} $existingBytes ${offer.port}\u0001")
                    emitLog("Inviato DCC RESUME a ${offer.botNick}: file $safeName dal byte $existingBytes")
                } else if (autoAcceptDcc) {
                    scope.launch(Dispatchers.IO) {
                        startDccDownload(offer, resumeFromByte = 0L)
                    }
                }
            }
        }
    }

    private fun parseDccSend(from: String, payload: String): DccOffer? {
        val args = payload.removePrefix("DCC ").trim()
        if (!args.startsWith("SEND ")) return null
        var rest = args.removePrefix("SEND ").trim()

        val filename: String
        if (rest.startsWith("\"")) {
            val endQuote = rest.indexOf('"', 1)
            if (endQuote < 0) return null
            filename = rest.substring(1, endQuote)
            rest = rest.substring(endQuote + 1).trim()
        } else {
            val sp = rest.indexOf(' ')
            if (sp < 0) return null
            filename = rest.substring(0, sp)
            rest = rest.substring(sp + 1).trim()
        }

        val parts = rest.split(' ').filter { it.isNotBlank() }
        val ipLong = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val dccPort = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val size = parts.getOrNull(2)?.toLongOrNull() ?: return null

        return DccOffer(from, filename, longToIp(ipLong), dccPort, size)
    }

    private fun longToIp(ipLong: Long): String {
        return "${(ipLong shr 24) and 0xFF}.${(ipLong shr 16) and 0xFF}.${(ipLong shr 8) and 0xFF}.${ipLong and 0xFF}"
    }

    private fun sanitizeFilename(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    }

    /** Identificatore stabile del trasferimento: bot + nome file sicuro. */
    private fun transferIdOf(botNick: String, safeName: String): String = "$botNick::$safeName"

    /**
     * FIX IRC-DCC2/3/4: ciclo di download DCC con pausa dal'utente e ripresa.
     *
     * resumeFromByte > 0: il bot ha ACCETTATO la ripresa -> il flusso dati
     * inizia proprio da quel byte: si appende direttamente.
     * resumeFromByte == 0 ma .part presente (il bot ha ignorato la RESUME e
     * riptira da zero): si scartano i primi byte gia' posseduti (senza
     * scriverli, ma ACKando la posizione del flusso del bot, cosi' il bot non
     * si blocca) e si appende il resto.
     */
    private suspend fun startDccDownload(offer: DccOffer, resumeFromByte: Long) = withContext(Dispatchers.IO) {
        val safeName = sanitizeFilename(offer.filename)
        tempDir.mkdirs()
        incomingDir.mkdirs()

        val partFile = File(tempDir, "$safeName.part")
        val finalFile = File(incomingDir, safeName)
        val transferId = transferIdOf(offer.botNick, safeName)

        // Byte gia' nel .part: se il bot riparte da zero vanno SCARTATI (gia' li'
        // abbiamo); se il bot e' partito da resumeFromByte coincidono.
        val existingPartBytes = if (partFile.exists()) partFile.length() else 0L
        val honoredResume = resumeFromByte > 0L && resumeFromByte == existingPartBytes

        // filePos = byte del FILE posseduti (partenza del .part)
        val fileStart = when {
            honoredResume -> resumeFromByte
            existingPartBytes in 1 until offer.size -> existingPartBytes
            else -> 0L
        }
        // streamPos = byte consumati dal flusso del bot (per gli ACK)
        val streamStart = if (honoredResume) resumeFromByte else 0L
        // byte da buttare via all'inizio del flusso (bot ripartito da zero)
        val discardBytes = if (honoredResume) 0L else fileStart

        addDccTransfer(
            DccTransfer(
                id = transferId,
                botNick = offer.botNick,
                fileName = safeName,
                totalBytes = offer.size,
                receivedBytes = fileStart,
                paused = false,
                completed = false,
                partFile = partFile,
                finalFile = finalFile,
                statusText = if (fileStart > 0) {
                    "Ripresa dal byte $fileStart su ${offer.size} ${if (honoredResume) "(DCC ACCEPT)" else "(scarto byte gia' posseduti)"}"
                } else {
                    "Connessione al bot ${offer.botNick}..."
                }
            )
        )
        resumeRequests.remove(transferId)

        emitLog(
            "Download DCC da ${offer.botNick}: $safeName (${offer.size / 1024} KB)" +
                    (if (fileStart > 0) " [ripresa da $fileStart byte]" else "")
        )

        var dccSocket: Socket? = null
        try {
            val s = if (socksProxyHost.isNotBlank() && socksProxyPort in 1..65535) {
                val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(socksProxyHost.trim(), socksProxyPort))
                Socket(proxy)
            } else {
                Socket()
            }
            s.connect(InetSocketAddress(offer.ip, offer.port), 30_000)
            dccSocket = s
            dccSockets[transferId] = s
            val input = s.getInputStream()
            val output = s.getOutputStream()

            var filePos = fileStart
            var streamPos = streamStart
            var toDiscard = discardBytes
            var lastTime = System.currentTimeMillis()
            var lastBytes = filePos
            val buffer = ByteArray(64 * 1024)

            updateDccTransfer(transferId) { it.copy(statusText = "In download da ${offer.botNick}") }

            FileOutputStream(partFile, true).use { fos ->
                while (filePos < offer.size) {
                    if (dccPausedIds.contains(transferId)) {
                        // FIX IRC-DCC2: PAUSA: il .part resta su disco, il socket si chiude.
                        updateDccTransfer(transferId) {
                            it.copy(paused = true, speedKbps = 0L, statusText = "In pausa (conservati $filePos byte)")
                        }
                        try { s.close() } catch (_: Exception) {}
                        dccSockets.remove(transferId)
                        pendingResumeOffers.remove(transferId)
                        return@withContext
                    }

                    val toRead = minOf(buffer.size.toLong(), offer.size - filePos).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    streamPos += read

                    if (toDiscard > 0) {
                        // FIX IRC-DCC3: il bot e' ripartito da zero ma questi byte li
                        // abbiamo gia': si buttano via (ACKando il flusso del bot).
                        val discardNow = minOf(toDiscard, read.toLong()).toInt()
                        toDiscard -= discardNow
                        output.write(ByteBuffer.allocate(4).putInt((streamPos and 0xFFFFFFFF).toInt()).array())
                        output.flush()
                        continue
                    }

                    fos.write(buffer, 0, read)
                    filePos += read

                    // ACK DCC: posizione raggiunta nel flusso del bot
                    output.write(ByteBuffer.allocate(4).putInt((streamPos and 0xFFFFFFFF).toInt()).array())
                    output.flush()

                    val now = System.currentTimeMillis()
                    if (now - lastTime >= 1000) {
                        fos.fd.sync()
                        val speed = (filePos - lastBytes) * 1000 / (now - lastTime)
                        // FIX IRC-DCC5: velocita' reale misurata sul socket
                        updateDccTransfer(transferId) {
                            it.copy(
                                receivedBytes = filePos,
                                speedKbps = speed / 1024,
                                statusText = "In download da ${offer.botNick}"
                            )
                        }
                        events.tryEmit(Event.DownloadProgress(safeName, partFile, filePos, offer.size, speed))
                        lastTime = now
                        lastBytes = filePos
                    }
                }
            }

            if (filePos >= offer.size) {
                if (finalFile.exists()) finalFile.delete()
                val moved = partFile.renameTo(finalFile)
                val targetFile = if (moved) finalFile else partFile
                updateDccTransfer(transferId) {
                    it.copy(
                        receivedBytes = filePos,
                        completed = true,
                        paused = false,
                        speedKbps = 0L,
                        finalFile = targetFile,
                        statusText = "Completato"
                    )
                }
                com.ultimatemule.app.ed2k.DownloadNotifier.onCompleted(safeName, "mIRC XDCC")
                events.tryEmit(Event.DownloadComplete(targetFile))
                resumeRequests.remove(transferId)
                pendingResumeOffers.remove(transferId)
            } else {
                updateDccTransfer(transferId) {
                    it.copy(error = "Interrotto a $filePos/${offer.size} byte", statusText = "Interrotto: premi RIPRENDI")
                }
                events.tryEmit(Event.DownloadFailed(safeName, "Interrotto a $filePos/${offer.size} byte"))
            }
        } catch (e: Exception) {
            if (dccPausedIds.contains(transferId)) {
                updateDccTransfer(transferId) {
                    it.copy(paused = true, speedKbps = 0L, statusText = "In pausa (conservati ${it.receivedBytes} byte)")
                }
            } else {
                updateDccTransfer(transferId) {
                    it.copy(error = e.message ?: "Errore socket DCC", statusText = "Errore: premi RIPRENDI")
                }
                events.tryEmit(Event.DownloadFailed(safeName, e.message ?: "Errore socket DCC"))
            }
        } finally {
            try { dccSocket?.close() } catch (_: Exception) {}
            dccSockets.remove(transferId)
        }
    }

    private data class IrcMessage(
        val prefix: String?,
        val command: String,
        val params: List<String>,
        val trailing: String?
    )

    private fun parseLine(line: String): IrcMessage {
        var rest = line
        var prefix: String? = null
        if (rest.startsWith(":")) {
            val idx = rest.indexOf(' ')
            if (idx > 0) {
                prefix = rest.substring(1, idx)
                rest = rest.substring(idx + 1)
            }
        }
        var trailing: String? = null
        val trailIdx = rest.indexOf(" :")
        if (trailIdx >= 0) {
            trailing = rest.substring(trailIdx + 2)
            rest = rest.substring(0, trailIdx)
        } else if (rest.startsWith(":")) {
            trailing = rest.substring(1)
            rest = ""
        }
        val tokens = rest.split(' ').filter { it.isNotEmpty() }
        return IrcMessage(prefix, tokens.firstOrNull() ?: "", tokens.drop(1), trailing)
    }
}
