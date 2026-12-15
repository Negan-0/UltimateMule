package com.ultimatemule.app.irc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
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
 * FIX IRC-1 (porta 0): la porta arrivava non inizializzata/vuota dalle impostazioni e il socket
 * tentava di collegarsi a "server:0" — connessione sempre fallita dopo 15 s. Ora la porta e'
 * validata e, se non usabile, si prova una catena di fallback per trovare quella aperta.
 * FIX IRC-2 (fallback): catena 6697-TLS (se SSL attivo) -> 6667 -> 7000 -> 6660; ogni tentativo
 * e' registrato nel log con il motivo dell'eventuale fallimento.
 * FIX IRC-3 (timeout): 15 s per tentativo, e alla fine il messaggio dice QUANTE porte sono state
 * provate e perche', invece del solo "failed Port (0)".
 * FIX IRC-4 (topic): gestione di RPL_TOPIC (332) e del TOPIC live: il topic dei canali XDCC
 * contiene quasi sempre l'URL del loro sito (banner + attesa 30 s) o addirittura link ed2k
 * pronti: ora viene mostrato in console, dove la UI lo rende cliccabile.
 * FIX IRC-6 (utenti + privato): NAMES 353/366 -> Event.ChannelUsers (tutti i nick del
 * canale, come la lista utenti di mIRC); Event.PrivateMessage per la query privata;
 * comando /query e testo libero inviato all'ultimo target della query, come mIRC.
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

    companion object {
        val sharedChannelPacks: MutableMap<String, ChannelPackItem> =
            Collections.synchronizedMap(linkedMapOf())

        /** FIX IRC-1/2: catena di porte di fallback provate in ordine. */
        private val PORT_FALLBACKS = intArrayOf(6667, 6697, 7000, 6660)
        private const val CONNECT_TIMEOUT_MS = 15_000
    }

    sealed class Event {
        data class Log(val text: String) : Event()
        data class Connected(val server: String, val cloaked: Boolean) : Event()
        data class ChannelJoined(val channel: String, val allJoined: Set<String>) : Event()
        data class ChannelMessage(val from: String, val target: String, val text: String) : Event()
        /** FIX IRC-6: lista dei nick presenti nel canale (risposta NAMES 353/366). */
        data class ChannelUsers(val channel: String, val users: List<String>) : Event()
        /** FIX IRC-6: messaggio PRIVATO (query 1-a-1): il rito "incolla il link del banner"
         * dei canali XDCC avviene in privato col bot, es. [TILT LIST] <Mule1264>. */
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

    /** FIX IRC-1/2: porta su cui la connessione e' AVVENUTA davvero (per log e riconnessione). */
    var connectedPort: Int = 0
        private set

    val joinedChannels = linkedSetOf<String>()
    var currentChannel: String? = null
        private set

    /** FIX IRC-6: nick dell'ultima query privata aperta con /query. */
    var queryTarget: String? = null
        private set

    /** FIX IRC-6: lista utenti per canale (cache dell'ultimo NAMES ricevuto). */
    private val channelUsersByChannel = linkedMapOf<String, List<String>>()

    /** FIX IRC-6: accumulo dei nick tra i 353 (multi-riga) e il 366 finale. */
    private val pendingNamesByChannel = linkedMapOf<String, List<String>>()

    /** FIX IRC-6: chiede al server la lista utenti del canale (NAMES).
     * Ritorna la cache dell'ultimo NAMES ricevuto per quel canale (se c'e'). */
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
                // FIX IRC-1/2: la porta richiesta e la catena di fallback.
                // Una porta richiesta valida viene provata per prima; se non
                // accetta la connessione si passa alle altre. L'SSL si prova
                // solo dove richiesto (e su 6697).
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

                // Avvia il singolo consumer FIFO per garantire l'ordine rigoroso dei comandi RFC 2812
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

                // Handshake RFC 2812 in ordine garantito: prima NICK, poi USER (bitmask 8 = +i invisibile)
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

    /**
     * FIX IRC-2: la creazione del socket riceve la porta da provare e se usare
     * TLS per questo tentativo. Il timeout di connessione e' 15 s per porta.
     */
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
        joinedChannels.clear()
        currentChannel = null
        isRegisteredOnServer = false
        try { socket?.close() } catch (_: Exception) {}
    }

    fun executeMircCommand(rawInput: String) {
        val input = rawInput.trim()
        if (input.isEmpty()) return

        if (!input.startsWith("/")) {
            // FIX IRC-6: se c'e' una query privata aperta (e nessun canale attivo),
            // il testo va' al nick della query: e' il flusso del rito banner+30s.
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
                // FIX IRC-6: chiude la query privata (non esce dal canale).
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
                    // FIX IRC-6: /query NICK apre la finestra privata (come mIRC):
                    // da qui il testo senza "/" va in privato a quel nick.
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
    }

    private fun sendRaw(line: String) {
        outgoingQueue.trySend(line)
    }

    private fun emitLog(text: String) = events.tryEmit(Event.Log(text))

    private fun handleLine(line: String) {
        // Risposta immediata ai PING anti-spoof (sia "PING :token" che ":srv PING :token")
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
                // Applica il cloaking IP una sola volta dopo la conferma 001 del server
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
                // FIX IRC-4: RPL_TOPIC, inviato dal server quando ENTRIAMO in un canale
                // (non durante la /list, che usa 322: niente alluvione di topic).
                val topicChannel = msg.params.getOrNull(1) ?: return
                val topicText = msg.trailing.orEmpty()
                if (topicText.isNotBlank()) emitLog("Topic $topicChannel: $topicText")
            }
            "TOPIC" -> {
                // FIX IRC-4: cambio topic a runtime mentre siamo dentro il canale.
                val topicChannel = msg.params.firstOrNull() ?: return
                val topicText = msg.trailing.orEmpty()
                if (topicText.isNotBlank()) emitLog("Topic $topicChannel: $topicText")
            }
            "353" -> {
                // FIX IRC-6: RPL_NAMREPLY: ":server 353 nick = #canale :nick1 nick2 @op +v..."
                // il simbolo (@ + . %) e' il grado dell'utente nel canale: si ripulisce.
                val namesChannel = msg.params.getOrNull(2)?.trim() ?: return
                val rawNicks = msg.trailing.orEmpty().trim()
                if (namesChannel.startsWith("#") && rawNicks.isNotBlank()) {
                    val users = rawNicks.split(' ')
                        .map { it.trim().trimStart('@', '+', '.', '%', '~', '&').removePrefix("") }
                        .filter { it.isNotBlank() && it != activeNick }
                    if (users.isNotEmpty()) {
                        pendingNamesByChannel[namesChannel] =
                            (pendingNamesByChannel[namesChannel] ?: emptyList()) + users
                    }
                }
            }
            "366" -> {
                // FIX IRC-6: RPL_ENDOFNAMES: la lista e' completa, si emette l'evento.
                val namesChannel = msg.params.getOrNull(1)?.trim() ?: return
                val users = pendingNamesByChannel.remove(namesChannel) ?: return
                channelUsersByChannel[namesChannel] = users
                events.tryEmit(Event.ChannelUsers(namesChannel, users))
                emitLog("Utenti in $namesChannel: ${users.size} (bot e persone)")
            }
            "433", "432" -> { // Nickname in uso o non valido
                activeNick = "Mule" + (10000..99999).random()
                emitLog("Cambio nick automatico in $activeNick...")
                sendRaw("NICK $activeNick")
            }
            "451" -> { // ERR_NOTREGISTERED: reinvia registrazione se richiesto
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
                    emitLog("[$from] $text")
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
            // FIX IRC-6: messaggio in PRIVATO (query 1-a-1): e' la finestra del rito
            // "incolla il link della pubblicita'" dei canali XDCC (#tilt e simili).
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
            val offer = parseDccSend(from, payload) ?: return
            events.tryEmit(Event.DccOfferReceived(offer))
            if (autoAcceptDcc) {
                scope.launch(Dispatchers.IO) { startDccDownload(offer) }
            }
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

    private suspend fun startDccDownload(offer: DccOffer) = withContext(Dispatchers.IO) {
        val safeName = sanitizeFilename(offer.filename)
        tempDir.mkdirs()
        incomingDir.mkdirs()

        val partFile = File(tempDir, "$safeName.part")
        val finalFile = File(incomingDir, safeName)

        emitLog("Download DCC da ${offer.botNick}: $safeName (${offer.size / 1024} KB)")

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
            val input = s.getInputStream()
            val output = s.getOutputStream()

            var received = 0L
            var lastTime = System.currentTimeMillis()
            var lastBytes = 0L
            val buffer = ByteArray(64 * 1024)

            FileOutputStream(partFile).use { fos ->
                while (received < offer.size) {
                    val toRead = minOf(buffer.size.toLong(), offer.size - received).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    fos.write(buffer, 0, read)
                    received += read

                    output.write(ByteBuffer.allocate(4).putInt((received and 0xFFFFFFFF).toInt()).array())
                    output.flush()

                    val now = System.currentTimeMillis()
                    if (now - lastTime >= 1000) {
                        fos.fd.sync()
                        val speed = (received - lastBytes) * 1000 / (now - lastTime)
                        events.tryEmit(Event.DownloadProgress(safeName, partFile, received, offer.size, speed))
                        lastTime = now
                        lastBytes = received
                    }
                }
            }

            if (received >= offer.size) {
                if (finalFile.exists()) finalFile.delete()
                val moved = partFile.renameTo(finalFile)
                val targetFile = if (moved) finalFile else partFile
                // FIX NOTIFY-1: notifica visiva+audio anche per il download DCC IRC.
                com.ultimatemule.app.ed2k.DownloadNotifier.onCompleted(safeName, "mIRC XDCC")
                events.tryEmit(Event.DownloadComplete(targetFile))
            } else {
                events.tryEmit(Event.DownloadFailed(safeName, "Interrotto a $received/${offer.size} byte"))
            }
        } catch (e: Exception) {
            events.tryEmit(Event.DownloadFailed(safeName, e.message ?: "Errore socket DCC"))
        } finally {
            try { dccSocket?.close() } catch (_: Exception) {}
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
