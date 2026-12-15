package com.ultimatemule.app.ed2k

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/**
 * FIX KAD-15: porte TCP/UDP realmente configurabili. Prima erano costanti
 * hardcoded (4662/4672) sparpagnate nel codice: il campo esisteva nelle
 * impostazioni ma non veniva letto da nessuno. Ora:
 *  - la porta UDP binda il socket Kad (KadClient.start);
 *  - la porta TCP va nell'HELLO eD2K dei peer e nell'HELLO Kad;
 *  - cambiarle dalle impostazioni riavvia il nodo Kad al volo.
 * Valori fuori range vengono riportati nel range valido (1024-65535).
 */
object Ed2kNetConfig {
    const val DEFAULT_TCP_PORT = 4662
    const val DEFAULT_UDP_PORT = 4672

    @Volatile
    var tcpPort: Int = DEFAULT_TCP_PORT
        private set

    @Volatile
    var udpPort: Int = DEFAULT_UDP_PORT
        private set

    /** Applica (clampando in un range valido) e ritorna true se qualcosa e' cambiato. */
    fun apply(tcp: Int, udp: Int): Boolean {
        val newTcp = tcp.coerceIn(1024, 65535)
        val newUdp = udp.coerceIn(1024, 65535)
        val changed = newTcp != tcpPort || newUdp != udpPort
        tcpPort = newTcp
        udpPort = newUdp
        return changed
    }
}

/**
 * Un trasferimento eMule. Ogni file ha il suo stato: prima esisteva un unico
 * stato condiviso, quindi avviare un secondo download cancellava il primo e il
 * file spariva dall'elenco senza che l'utente lo avesse eliminato.
 */
data class Ed2kTransfer(
    val md4Hash: String,
    val fileName: String,
    val fileSize: Long,
    val partFile: File,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val progressPercent: Int = 0,
    val speedKbps: Int = 0,
    val activeSources: Int = 0,
    val statusText: String = "In coda",
    val completed: Boolean = false,
    /** FIX EMULE-2: messo in pausa dall'utente (il job e' fermo, il .part resta). */
    val paused: Boolean = false,
    val finalFile: File? = null,
    val error: String? = null
)

/**
 * Motore Nativo Rete eD2K (Multi-server.met) e Rete KAD (Multi-nodes.dat).
 * Completamente separato dal motore BitTorrent.
 *
 * FIX EMULE-1 (ripresa): i blocchi completati vengono salvati in <nome>.part.ctrl
 * accanto al .part e ricaricati al riavvio: un download interrotto RIPRENDE dal
 * punto in cui era, non ricomincia da zero (la cartella Temp serve proprio a questo).
 * FIX EMULE-2 (pausa per file): pauseTransfer/resumeTransfer singoli + pausa di
 * massa; la UI puo' mettere in pausa un file e riprenderlo con un tocco.
 */
class Ed2kKadManager(private val configDir: File) {

    init {
        // FIX KAD-15: le impostazioni devono poter raggiungere l'istanza attiva
        // del motore (per riavviare KAD sulle nuove porte) anche dalla UI.
        activeManager = this
    }

    data class Ed2kServer(
        val ip: String,
        val port: Int,
        var name: String = "Server eD2K",
        var description: String = "",
        var users: Int = 0,
        var files: Int = 0
    )

    data class Ed2kRawFileHit(
        val fileName: String,
        val fileSize: Long,
        val md4HashHex: String,
        val sources: Int,
        val completeSources: Int
    )

    data class Ed2kPeerSource(
        val ip: String,
        val port: Int
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    companion object {
        val activeServers = java.util.concurrent.ConcurrentHashMap<String, Ed2kServer>()
        var activeKadNodesCount: Int = 0
        var isConnected: Boolean = false

        /** FIX KAD-15: l'istanza attiva del motore, per applicare le impostazioni. */
        @Volatile
        private var activeManager: Ed2kKadManager? = null

        fun current(): Ed2kKadManager? = activeManager

        private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val transferJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
        private val transfersLock = Any()
        private var kadClient: KadClient? = null
        private val kadLock = Any()

        /**
         * FIX KAD-7: offre un peer TCP del download (gia' connesso e vivo) come
         * possibile seed KAD. I nodi dei nodes.dat pubblici sono quasi tutti
         * morti; i peer da cui scarichiamo sono nodi KAD veri e rispondono.
         */
        fun offerPeerSeed(ip: String, tcpPort: Int) {
            kadClient?.offerPeerSeed(ip, tcpPort)
        }
        private const val MAX_SERVERS_TO_QUERY = 40
        private const val MAX_PEERS_PER_FILE = 20

        /**
         * FIX KAD-START: ondate di ricerca fonti per ciclo e cap fonti per file.
         * Valori portati dallo studio di emulebb-rust (ed2k_sources.rs):
         * retry 500ms / quiet 750ms / cap 64 fonti (ED2K_DOWNLOAD_KAD_SOURCE_*).
         */
        private const val SOURCE_SEARCH_WAVES = 3
        private const val KAD_SOURCE_CAP = 64
        private const val SEARCH_COLLECT_MS = 6_000L
        private const val PROBE_COLLECT_MS = 3_000L

        private val _transfers = MutableStateFlow<List<Ed2kTransfer>>(emptyList())
        val transfers: StateFlow<List<Ed2kTransfer>> = _transfers.asStateFlow()

        private val VERIFIED_LIVE_SERVERS = listOf(
            Ed2kServer("176.125.242.230", 5555, "emule-qt.org - eNode", "Mega Server Globale", 300000, 7000000),
            Ed2kServer("176.116.0.51", 6555, "emule-qt.org - BiG BanG eNode", "Mega Server Globale", 300000, 7000000),
            Ed2kServer("176.116.0.62", 7555, "Razorback 4", "Storico Server Internazionale", 300000, 7000000),
            Ed2kServer("82.192.72.186", 4661, "Drunken Donkey Unlimited", "Server Alta Capacità", 150000, 10000000),
            Ed2kServer("91.200.42.46", 1176, "eMule Security No1", "Server Globale Indice Completo", 145000, 18500000),
            Ed2kServer("91.200.42.47", 3883, "eMule Security No2", "Server Globale High-ID", 132000, 16200000),
            Ed2kServer("91.200.42.119", 9939, "eMule Security No3", "Server Globale Fonti", 118000, 14900000),
            Ed2kServer("85.17.52.92", 5000, "Sharing-Devils No1", "Archivio Globale Video/Audio", 112000, 15300000),
            Ed2kServer("85.17.52.124", 5000, "Sharing-Devils No2", "Archivio Globale Multi-Fonte", 104000, 14100000),
            Ed2kServer("176.103.48.36", 4184, "eMule Security No4", "Server Internazionale", 98000, 12400000),
            Ed2kServer("85.17.116.222", 6082, "ed2k-rust", "Server Veloce Moderno", 75000, 1000000),
            Ed2kServer("212.83.184.152", 7111, "PeerBooter", "Server Europeo Rapido", 64000, 8900000),
            Ed2kServer("176.123.5.89", 4725, "eMule Sunrise", "Server Ricerca Globale", 55000, 7400000),
            Ed2kServer("146.19.8.158", 4325, "Sharing-Devils No.1", "Server Fonti Complete", 50000, 1000000),
            Ed2kServer("143.246.192.192", 4232, "eMule-Nordic", "Server Europeo", 50000, 200000),
            Ed2kServer("5.45.85.226", 6584, "Astra eD2K Server", "Server Indice P2P", 47000, 6200000)
        )

        fun disconnectAll() {
            pauseAllDownloads()
            kadClient?.stop()
            kadClient = null
            activeServers.clear()
            activeKadNodesCount = 0
            isConnected = false
        }

        private fun publish(transfer: Ed2kTransfer) {
            synchronized(transfersLock) {
                val current = _transfers.value
                // Confronto case-insensitive: evita voci duplicate dello stesso file
                // quando il link viene riavviato con l'hash in minuscolo/maiuscolo.
                val key = transfer.md4Hash.uppercase()
                val index = current.indexOfFirst { it.md4Hash.uppercase() == key }
                val normalized = transfer.copy(md4Hash = key)
                _transfers.value =
                    if (index < 0) current + normalized
                    else current.toMutableList().also { it[index] = normalized }
            }
        }

    private fun transferOf(md4Hash: String): Ed2kTransfer? =
            synchronized(transfersLock) { _transfers.value.firstOrNull { it.md4Hash.uppercase() == md4Hash.uppercase() } }

        /** Aggiorna solo il trasferimento indicato: gli altri restano come sono. */
        private fun update(md4Hash: String, transform: (Ed2kTransfer) -> Ed2kTransfer) {
            synchronized(transfersLock) {
                val current = _transfers.value
                val index = current.indexOfFirst { it.md4Hash.uppercase() == md4Hash.uppercase() }
                if (index < 0) return
                _transfers.value = current.toMutableList().also { it[index] = transform(it[index]) }
            }
        }

        fun ensureKadStarted(configDir: File, onLog: (String) -> Unit) {
            Ed2kLog.initDir(configDir.parentFile ?: configDir)
            synchronized(kadLock) {
                if (kadClient == null || !kadClient!!.isConnected()) {
                    // FIX KAD-14: il nodo riparte anche senza nodes.dat se esistono
                    // contatti imparati (kad_contacts.dat) da una sessione precedente.
                    val kadFile = File(configDir, "nodes.dat").takeIf { it.exists() && it.length() > 0L }
                    val client = kadClient ?: KadClient(configDir) { msg ->
                        Ed2kLog.log(msg)   // tutto il log KAD finisce anche su file
                        onLog(msg)
                    }.also { kadClient = it }
                    client.start(kadFile)
                    activeKadNodesCount = client.contactCount()
                }
            }
        }

        fun activeTransfers(): List<Ed2kTransfer> =
            _transfers.value.filter { !it.completed && it.error == null }

        /**
         * FIX EMULE-2: mette in pausa UN solo trasferimento (il .part e il .ctrl
         * restano su disco: la ripresa parte dai blocchi gia' completati).
         */
        fun pauseTransfer(md4Hash: String) {
            val hash = md4Hash.uppercase()
            transferJobs.remove(hash)?.cancel()
            update(hash) {
                if (it.completed || it.error != null) it
                else it.copy(paused = true, speedKbps = 0, statusText = "In pausa (file .part mantenuto)")
            }
        }

        /** Ferma i job attivi senza toccare l'elenco: i .part restano su disco. */
        fun pauseAllDownloads() {
            transferJobs.values.forEach { it.cancel() }
            transferJobs.clear()
            synchronized(transfersLock) {
                _transfers.value = _transfers.value.map {
                    if (it.completed || it.error != null) it
                    else it.copy(paused = true, speedKbps = 0, statusText = "In pausa (.part mantenuto)")
                }
            }
        }

        /** Rimuove un trasferimento dall'elenco; il .part si cancella solo se richiesto. */
        fun removeTransfer(md4Hash: String, deletePart: Boolean = false) {
            val hash = md4Hash.uppercase()
            transferJobs.remove(hash)?.cancel()
            val target = transferOf(hash)
            synchronized(transfersLock) {
                _transfers.value = _transfers.value.filterNot { it.md4Hash == hash }
            }
            if (deletePart) {
                try { target?.partFile?.delete() } catch (_: Exception) {}
            }
        }

        fun removeAllTransfers(deletePart: Boolean = false) {
            transferJobs.values.forEach { it.cancel() }
            transferJobs.clear()
            val removed = synchronized(transfersLock) {
                val snapshot = _transfers.value
                _transfers.value = emptyList()
                snapshot
            }
            if (deletePart) {
                removed.forEach { try { it.partFile.delete() } catch (_: Exception) {} }
            }
        }
    }

    /**
     * FIX KAD-15: applica le nuove porte. La porta TCP viene usata da subito dai
     * nuovi collegamenti peer (nell'HELLO); la porta UDP richiede il riavvio
     * del nodo Kad (il socket va ribindato), che qui avviene mantenendo i
     * contatti imparati (KadClient.stop li salva, start li ricarica).
     */
    fun applyPortConfig(tcpPort: Int, udpPort: Int, onLog: (String) -> Unit) {
        val changed = Ed2kNetConfig.apply(tcpPort, udpPort)
        if (!changed) {
            onLog("Porte invariate: TCP ${Ed2kNetConfig.tcpPort} / UDP ${Ed2kNetConfig.udpPort}")
            return
        }
        onLog("Nuove porte: TCP ${Ed2kNetConfig.tcpPort} / UDP ${Ed2kNetConfig.udpPort}")

        synchronized(kadLock) {
            val client = kadClient
            if (client != null) {
                onLog("Riavvio del nodo Kad sulla nuova porta UDP ${Ed2kNetConfig.udpPort}...")
                client.restart()
                activeKadNodesCount = client.contactCount()
                onLog(
                    "Kad riavviato: ${client.verifiedCount()} nodi verificati " +
                        "su $activeKadNodesCount in tabella"
                )
            }
        }
    }

    suspend fun importMultipleServerMet(urls: List<String>, onLog: (String) -> Unit): List<Ed2kServer> =
        withContext(Dispatchers.IO) {
            activeServers.clear()
            VERIFIED_LIVE_SERVERS.forEach { srv ->
                activeServers["${srv.ip}:${srv.port}"] = srv
            }

            var deadRemovedCount = 0

            for (rawUrl in urls) {
                val url = rawUrl.trim()
                if (url.isEmpty()) continue
                try {
                    onLog("Scaricamento lista GZIP: $url ...")
                    val request = Request.Builder()
                        .url(url)
                        .header("Accept-Encoding", "gzip")
                        .header("User-Agent", "eMule/0.50a UltimateMule-Android")
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val rawBytes = response.body?.bytes() ?: return@use
                            val decompressed = gunzipIfNeeded(rawBytes)
                            val parsed = parseServerMetBinary(decompressed)

                            var aliveFromList = 0
                            parsed.forEach { srv ->
                                if (srv.users > 0 || srv.files > 0) {
                                    val key = "${srv.ip}:${srv.port}"
                                    val existing = activeServers[key]
                                    if (existing == null || srv.users > existing.users) {
                                        activeServers[key] = srv
                                    }
                                    aliveFromList++
                                } else {
                                    deadRemovedCount++
                                }
                            }
                            onLog("Uniti $aliveFromList server attivi da $url")
                        }
                    }
                } catch (_: Exception) {
                    onLog("Lista secondaria saltata ($url): uso server verificati.")
                }
            }

            if (deadRemovedCount > 0) {
                onLog("Pulizia automatica: rimossi $deadRemovedCount server offline (0 utenti).")
            }

            // server.met contiene anche server spenti o IP riciclati: prima di dichiarare
            // la rete "connessa" verifichiamo chi risponde davvero al ping UDP eD2K.
            val aliveCount = probeServersAlive(onLog)
            isConnected = aliveCount > 0
            onLog(
                if (aliveCount > 0) "Server eD2K che hanno risposto: $aliveCount"
                else "ATTENZIONE: nessun server eD2K ha risposto al ping. Connessione non verificata."
            )

            val sortedAlive = activeServers.values.sortedByDescending { it.users }

            try {
                configDir.mkdirs()
                File(configDir, "servers_list.txt").writeText(
                    sortedAlive.joinToString("\n") { "${it.name}|${it.ip}:${it.port}|Utenti:${it.users}|File:${it.files}" }
                )
            } catch (_: Exception) {}

            sortedAlive
        }

    /**
     * Ping UDP eD2K: OP_GLOBSERVSTATREQ (0xE3 0x96 <challenge 4>) e risposta
     * OP_GLOBSERVSTATRES (0x97 <challenge 4><utenti 4><file 4>...).
     * Rimuove dalla lista i server che non rispondono e aggiorna utenti/file reali:
     * senza questo controllo il pulsante "Connesso" era solo cosmetico.
     */
    private suspend fun probeServersAlive(onLog: (String) -> Unit): Int = withContext(Dispatchers.IO) {
        val candidates = activeServers.values.toList()
        if (candidates.isEmpty()) return@withContext 0

        val random = java.util.Random()
        val keyByChallenge = HashMap<Int, String>()
        val aliveKeys = linkedSetOf<String>()

        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.soTimeout = 600

            for (server in candidates.take(MAX_SERVERS_TO_QUERY)) {
                val challenge = random.nextInt()
				val packet = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put(0xE3.toByte())
                    put(0x96.toByte())
                    putInt(challenge)
                }.array()
                try {
                    val address = InetAddress.getByName(server.ip)
                    socket.send(DatagramPacket(packet, packet.size, address, server.port + 4))
                    keyByChallenge[challenge] = "${server.ip}:${server.port}"
                } catch (_: Exception) {
                }
            }

            val buffer = ByteArray(2048)
            val deadline = System.currentTimeMillis() + PROBE_COLLECT_MS
            while (System.currentTimeMillis() < deadline) {
                try {
                    val datagram = DatagramPacket(buffer, buffer.size)
                    socket.receive(datagram)
                    val parsed = unpackUdp(datagram.data, datagram.length) ?: continue
                    val opcode = parsed.first
                    val payload = parsed.second
                    if (opcode != 0x97 || payload.size < 12) continue

                    val challenge = (payload[0].toInt() and 0xFF) or
                        ((payload[1].toInt() and 0xFF) shl 8) or
                        ((payload[2].toInt() and 0xFF) shl 16) or
                        ((payload[3].toInt() and 0xFF) shl 24)
                    val key = keyByChallenge[challenge] ?: continue
                    val server = activeServers[key] ?: continue

                    val users = readLeInt(payload, 4)
                    val files = readLeInt(payload, 8)
                    if (users > 0) server.users = users
                    if (files > 0) server.files = files
                    aliveKeys.add(key)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }

        if (aliveKeys.isNotEmpty()) {
            // FIX D14: rimuove i server che NON hanno risposto. Lo facciamo solo se
            // almeno uno ha risposto, per non svuotare tutto se l'UDP è filtrato.
            val deadKeys = activeServers.keys.filter { it !in aliveKeys }
            deadKeys.forEach { activeServers.remove(it) }
            onLog("Ping eD2K: ${aliveKeys.size} server reattivi, rimossi ${deadKeys.size} server muti.")
        } else {
            onLog("Ping eD2K UDP filtrato dalla rete: mantengo i server verificati.")
        }
        aliveKeys.size
    }

    /** Datagramma server eD2K: 0xE3 <opcode> <payload>, oppure 0xD4 con payload zlib. */
    private fun unpackUdp(data: ByteArray, length: Int): Pair<Int, ByteArray>? {
        if (length < 2) return null
        val protocol = data[0].toInt() and 0xFF
        if (protocol == 0xE3) {
            return (data[1].toInt() and 0xFF) to data.copyOfRange(2, length)
        }
        if (protocol == 0xD4) {
            val plain = try {
                InflaterInputStream(ByteArrayInputStream(data, 2, length - 2)).use { it.readBytes() }
            } catch (_: Exception) {
                return null
            }
            if (plain.isEmpty()) return null
            return (plain[0].toInt() and 0xFF) to plain.copyOfRange(1, plain.size)
        }
        return null
    }

    private fun readLeInt(bytes: ByteArray, offset: Int): Int {
        if (offset + 4 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    suspend fun importMultipleKadNodesDat(urls: List<String>, onLog: (String) -> Unit): Int =
        withContext(Dispatchers.IO) {
            var totalMergedNodes = 0
            configDir.mkdirs()
            Ed2kLog.initDir(configDir.parentFile ?: configDir)

            for (rawUrl in urls) {
                val url = rawUrl.trim()
                if (url.isEmpty()) continue
                try {
                    val request = Request.Builder()
                        .url(url)
                        .header("Accept-Encoding", "gzip")
                        .header("User-Agent", "eMule/0.50a UltimateMule-Android")
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val bytes = gunzipIfNeeded(response.body?.bytes() ?: return@use)
                            // Il formato va validato: alcune URL restituiscono HTML con
                            // codice 200 e prima veniva scritto dentro nodes.dat.
                            val contacts = KadNodesDat.parse(bytes)
                            if (contacts.isNotEmpty()) {
                                val outFile = File(configDir, "nodes.dat")
                                val existingCount = if (outFile.exists()) KadNodesDat.parse(outFile.readBytes()).size else 0
                                if (!outFile.exists() || contacts.size >= existingCount) {
                                    outFile.writeBytes(bytes)
                                    totalMergedNodes = contacts.size
                                    onLog("Caricati ${contacts.size} nodi KAD da $url")
                                } else {
                                    onLog("Ignorati ${contacts.size} nodi da $url (già presenti $existingCount nodi)")
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            // Avvio reale del nodo Kad: socket UDP, bootstrap verso i seed di
            // nodes.dat, tabella di routing e manutenzione.
            val kadFile = File(configDir, "nodes.dat").takeIf { it.exists() && it.length() > 0L }
            val client = synchronized(kadLock) {
                kadClient ?: KadClient(configDir) { msg ->
                    Ed2kLog.log(msg)   // tutto il log KAD finisce anche su file
                    onLog(msg)
                }.also { kadClient = it }
            }
            val seedCount = client.start(kadFile)

            // FIX KAD-3: isConnected() ora conta solo i nodi che hanno RISPOSTO:
            // l'attesa qui sotto ha finalmente un senso vero.
            var waitedSeconds = 0
            while (!client.isConnected() && waitedSeconds < 12) {
                delay(1_000)
                waitedSeconds++
            }

            activeKadNodesCount = client.contactCount()
            if (client.isConnected()) isConnected = true

            onLog(
                if (client.isConnected()) {
                    "KAD connessa: ${client.verifiedCount()} nodi verificati su ${activeKadNodesCount} in tabella (da $seedCount seed)."
                } else {
                    "KAD: bootstrap non completato, ${client.verifiedCount()} nodi verificati su ${activeKadNodesCount} in tabella (UDP filtrato o seed vecchi)."
                }
            )
            activeKadNodesCount
        }

    /**
     * Ricerca per keyword sulla rete Kad (in aggiunta ai server eD2K).
     *
     * Kad indicizza SINGOLE parole: passare l'intera query non troverebbe nulla,
     * quindi si interroga la parola piu' lunga (la piu' rara) e si tengono i file
     * che contengono tutte le parole cercate.
     */
    suspend fun searchKadKeyword(query: String): List<Ed2kRawFileHit> {
        val client = kadClient ?: return emptyList()
        if (!client.isConnected()) return emptyList()

        val tokens = query.lowercase()
            .replace('.', ' ')
            .replace('_', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()

        val keyword = tokens.maxByOrNull { it.toByteArray(Charsets.UTF_8).size } ?: return emptyList()
        if (keyword.toByteArray(Charsets.UTF_8).size < 3) return emptyList()

        val hits = try {
            client.searchKeyword(keyword, 6_000)
        } catch (_: Exception) {
            return emptyList()
        }

        val required = tokens.filter { it.toByteArray(Charsets.UTF_8).size >= 2 }
        val matching = hits.filter { hit ->
            val name = hit.fileName.lowercase().replace('.', ' ').replace('_', ' ')
            required.all { name.contains(it) }
        }

        return (matching.ifEmpty { hits }).map { hit ->
            Ed2kRawFileHit(
                fileName = hit.fileName,
                fileSize = hit.sizeBytes,
                md4HashHex = hit.hashHex,
                sources = hit.sources.coerceAtLeast(1),
                completeSources = hit.completeSources.coerceAtLeast(0)
            )
        }
    }

    /**
     * Ricerca delle fonti di un file sulla rete Kad.
     * FIX: serve anche la dimensione del file, la richiesta 0x34 la richiede.
     */
    suspend fun searchKadSources(md4HashHex: String, fileSize: Long): List<Ed2kPeerSource> {
        val client = kadClient ?: return emptyList()
        if (!client.isConnected()) return emptyList()

        val hash = hexToBytes(md4HashHex)
        if (hash.size != 16) return emptyList()

        return try {
            client.searchSources(hash, fileSize, 6_000).map { Ed2kPeerSource(it.ip, it.port) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Ricerca UDP multi-server.
     * OP_GLOBSEARCHREQ (0x98) e OP_GLOBSEARCHREQ2 (0x92) portano lo stesso <search_tree>
     * e vengono inviati a tutti i server attivi; ogni datagramma di risposta (0x99) puo'
     * contenere piu' file, che vengono letti tutti.
     */
    suspend fun queryEd2kServersUdp(keyword: String): List<Ed2kRawFileHit> = withContext(Dispatchers.IO) {
        val deduplicatedHits = linkedMapOf<String, Ed2kRawFileHit>()
        val serversToQuery = (if (activeServers.isNotEmpty()) {
            activeServers.values.toList()
        } else {
            VERIFIED_LIVE_SERVERS
        }).filter { it.port > 0 }.take(MAX_SERVERS_TO_QUERY)

        val kwBytes = keyword.trim().toByteArray(Charsets.UTF_8)
        if (kwBytes.isEmpty()) return@withContext emptyList()

        // <search_tree>: un singolo termine e' il nodo stringa 0x01 + lunghezza (2) + UTF-8.
        val searchTree = ByteBuffer.allocate(3 + kwBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x01.toByte())
            putShort(kwBytes.size.toShort())
            put(kwBytes)
        }.array()

        // OP_GLOBSEARCHREQ (0x98) e OP_GLOBSEARCHREQ2 (0x92) accettano direttamente
        // <search_tree>. OP_GLOBSEARCHREQ3 (0x90) vuole <tag set><search_tree>: inviarlo
        // con questo stesso payload faceva leggere al server un albero corrotto.
        val pkt98 = ByteBuffer.allocate(2 + searchTree.size).apply {
            put(0xE3.toByte())
            put(0x98.toByte())
            put(searchTree)
        }.array()

        val pkt92 = ByteBuffer.allocate(2 + searchTree.size).apply {
            put(0xE3.toByte())
            put(0x92.toByte())
            put(searchTree)
        }.array()

        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.soTimeout = 1000
            socket.receiveBufferSize = 256 * 1024

            for (srv in serversToQuery) {
                try {
                    val addr = InetAddress.getByName(srv.ip)
                    if (srv.port <= 0) continue
                    val udpPort = srv.port + 4
                    socket.send(DatagramPacket(pkt98, pkt98.size, addr, udpPort))
                    socket.send(DatagramPacket(pkt92, pkt92.size, addr, udpPort))
                } catch (_: Exception) {}
            }

            val recvBuf = ByteArray(65535)
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < SEARCH_COLLECT_MS) {
                try {
                    val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                    socket.receive(recvPacket)
                    val parsedList = parseUdpSearchResMulti(recvPacket.data, recvPacket.length)
                    for (hit in parsedList) {
                        val existing = deduplicatedHits[hit.md4HashHex]
                        if (existing == null || hit.sources > existing.sources) {
                            deduplicatedHits[hit.md4HashHex] = hit
                        }
                    }
                } catch (_: Exception) {
                    // Continua ad ascoltare finche' non scade la finestra di raccolta
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        deduplicatedHits.values.sortedByDescending { it.sources }
    }

    /**
     * FIX EMULE-2 + EMULE-1: riprende UN solo trasferimento: riparte il ciclo
     * fonti+download e i blocchi gia' completati (dal .ctrl) NON si riscaricano.
     *
     * Metodo di ISTANZA (accanto a startEd2kDownload): qui dentro si chiama
     * startEd2kDownload, che vive a livello istanza e NON e' visibile dal
     * companion object. La UI la invoca su activity.ed2kManager.
     */
    fun resumeTransfer(md4Hash: String, tempDir: File, incomingDir: File) {
        val hash = md4Hash.uppercase()
        val t = transferOf(hash) ?: return
        if (t.completed) return
        update(hash) { it.copy(paused = false, error = null, statusText = "Ripresa dal .part: ricerca fonti...") }
        startEd2kDownload(
            ed2kLink = "ed2k://|file|${t.fileName}|${t.fileSize}|${hash}|/",
            tempDir = tempDir,
            incomingDir = incomingDir
        )
    }

    /**
     * Avvia il download di un link ed2k, cercando le fonti su server e KAD.
     * Ogni file ha il suo job: avviarne un secondo non tocca il primo.
     */
    fun startEd2kDownload(
        ed2kLink: String,
        tempDir: File,
        incomingDir: File
    ) {
        val parts = ed2kLink.trim().split("|")
        val rawName = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "file_ed2k.bin"
        val fileSize = parts.getOrNull(3)?.toLongOrNull() ?: 0L
        val md4Hash = parts.getOrNull(4)?.uppercase() ?: ""

        val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        tempDir.mkdirs()
        incomingDir.mkdirs()
        val partFile = File(tempDir, "$safeName.part")
        val finalFile = File(incomingDir, safeName)

        if (md4Hash.length != 32) {
            publish(
                Ed2kTransfer(
                    md4Hash = md4Hash.ifBlank { safeName },
                    fileName = safeName,
                    fileSize = fileSize,
                    partFile = partFile,
                    statusText = "Link eD2K non valido: Hash MD4 mancante.",
                    error = "Hash MD4 mancante"
                )
            )
            return
        }
        if (fileSize <= 0L) {
            publish(
                Ed2kTransfer(
                    md4Hash = md4Hash,
                    fileName = safeName,
                    fileSize = 0L,
                    partFile = partFile,
                    statusText = "Link eD2K non valido: dimensione del file mancante.",
                    error = "Dimensione mancante"
                )
            )
            return
        }
        // Gia' in corso: non si riavvia e non si cancella niente.
        if (transferJobs[md4Hash]?.isActive == true) return

        if (transferOf(md4Hash) == null) {
            publish(
                Ed2kTransfer(
                    md4Hash = md4Hash,
                    fileName = safeName,
                    fileSize = fileSize,
                    partFile = partFile,
                    downloadedBytes = 0L,
                    totalBytes = fileSize,
                    statusText = "Ricerca fonti su Server eD2K + Nodi KAD..."
                )
            )
        } else {
            update(md4Hash) {
                it.copy(statusText = "Ripresa: ricerca fonti...", error = null, completed = false)
            }
        }

        val job = engineScope.launch {
            runTransfer(md4Hash, fileSize, partFile, finalFile)
        }
        if (transferJobs.putIfAbsent(md4Hash, job) != null) {
            job.cancel()
        }
        job.invokeOnCompletion {
            if (transferJobs[md4Hash] === job) transferJobs.remove(md4Hash)
        }
    }

    private suspend fun runTransfer(
        md4Hash: String,
        fileSize: Long,
		partFile: File,
        finalFile: File
    ) {
        val selfJob = currentCoroutineContext()[Job]
        try {
            var completed = false
            var downloaded = 0L
            val clientHash = getOrCreateClientHash()

            // FIX EMULE-1: ripresa reale dal .part: i blocchi completati nella
            // sessione precedente (salvati nel .ctrl) tornano nella mappa condivisa
            // e non vengono richiesti di nuovo. "interrompi e riprendi" funziona.
            val resumedBytes = Ed2kSharedBlocks.restoreInto(
                md4Hash.uppercase(), partFile, Ed2kPeerClient.BLOCK_SIZE, fileSize
            )
            if (resumedBytes > 0L) {
                downloaded = resumedBytes
                update(md4Hash) {
                    it.copy(
                        downloadedBytes = resumedBytes,
                        progressPercent = if (fileSize > 0) ((resumedBytes * 100) / fileSize).toInt().coerceIn(0, 100) else 0,
                        statusText = "Ripresa dal .part: ${resumedBytes / 1024} KB gia' completati"
                    )
                }
            }

            // FIX "mai scarica": ciclo persistente. Finché il job è vivo e il file
            // non è completo, si ricercano le fonti e si riprova, senza limite di tentativi.
            //
            // FIX KAD-START (studio emulebb-rust, ed2k_sources.rs::collect_kad_ed2k_sources):
            // un download KAD-only non parte mai se la ricerca fonti e' "one-shot". Tre difetti
            // rispetto al comportamento eMule/emulebb, ora corretti:
            //  1) ONE-SHOT: emulebb rilancia la 0x34 ogni 500ms (retry delay) finche' la
            //     risposta non sta ferma per 750ms (quiet delay), cap 64 fonti. Noi facevamo
            //     UNA richiesta e poi 90s di sonno: su KAD la fonte si pubblica col delay,
            //     quindi la prima ondata spesso torna vuota. Ora: ondate ripetute.
            //  2) FONTI NON STICKY: ogni ciclo ripartiva da zero. eMule ricorda le fonti
            //     conosciute (CSourceManager): ora restano in knownSources tra i cicli.
            //  3) ZERO AMMISSIONI LIVE: emulebb ammette fonti NUOVE mentre i peer sono
            //     gia' connessi (scheduler 5s). Noi aspettavamo la fine della coorte: se un
            //     peer si fermava per 5 minuti in coda, nessun altro entrava. Ora le fonti
            //     trovate in un ciclo successivo entrano subito nel ciclo stesso.
            val knownSources = linkedMapOf<String, Ed2kPeerSource>()   // sticky tra cicli (CSourceManager)
            /** FIX anti-spam: timestamp dell'ultima ricerca fonti UDP ai server eD2k. */
            var lastServerSourceQueryAt = 0L

            while (!completed && selfJob?.isActive == true) {

                update(md4Hash) {
                    it.copy(statusText = "Ricerca fonti su Server eD2K + Nodi KAD...")
                }

                // FIX KAD-START 1: ondate di ricerca (3 wave per ciclo): emulebb
                // rilancia la 0x34 ogni 500ms con quiet-delay 750ms; qui le ondate sono
                // piu' lunghe perche' coprono anche il giro UDP dei server eD2k.
                // Fonti nuove si aggiungono a quelle sticky, cap 64 (come emulebb).
                // FIX anti-spam server: la ricerca fonti UDP verso i server eD2k non
                // si ripete a ogni ondata (eMule la fa ~ogni 10 min): al massimo una
                // volta al minuto; KAD invece si chiede a ogni ondata, come emulebb.
                val now = System.currentTimeMillis()
                val serverQueryDue = now - lastServerSourceQueryAt > 60_000L
                if (serverQueryDue) lastServerSourceQueryAt = now
                repeat(SOURCE_SEARCH_WAVES) {
                    val fresh =
                        if (serverQueryDue && it == 0) {
                            queryEd2kSourcesUdp(md4Hash, fileSize) + searchKadSources(md4Hash, fileSize)
                        } else {
                            searchKadSources(md4Hash, fileSize)
                        }
                    fresh.forEach { knownSources["${it.ip}:${it.port}"] = it }
                    if (knownSources.size >= KAD_SOURCE_CAP) return@repeat
                }

                val validSources = knownSources.values.toList().filter { peer ->
                    val parts = peer.ip.split(".")
                    if (parts.size != 4) return@filter false
                    val a = parts[0].toIntOrNull() ?: return@filter false
                    val b = parts[1].toIntOrNull() ?: return@filter false
                    when {
                        a == 0 || a >= 224 -> false
                        a == 10 -> false
                        a == 127 -> false
                        a == 192 && b == 168 -> false
                        a == 172 && b in 16..31 -> false
                        else -> true
                    }
                }

                val totalFoundSources = validSources.size

                update(md4Hash) {
                    it.copy(
                        activeSources = totalFoundSources,
                        statusText = if (totalFoundSources > 0) {
                            "$totalFoundSources fonti valide, connessione ai peer..."
                        } else {
                            "Nessuna fonte trovata, nuova ricerca tra 15 secondi..."
                        }
                    )
                }

                val candidatePeers = validSources.take(MAX_PEERS_PER_FILE)
                if (candidatePeers.isNotEmpty()) {
                    kotlinx.coroutines.coroutineScope {
                        val stateMutex = kotlinx.coroutines.sync.Mutex()

                        val peerJobs = candidatePeers.map { peer ->
                            launch {
                                if (selfJob?.isActive != true || completed) return@launch

                                val peerClient = Ed2kPeerClient(
                                    peerIp = peer.ip,
                                    peerPort = peer.port,
                                    fileHash = hexToBytes(md4Hash),
                                    fileSize = fileSize,
                                    partFile = partFile,
                                    clientHash = clientHash,
                                    // FIX KAD-15: la porta TCP dichiarata ai peer e'
                                    // quella configurata nelle impostazioni.
                                    clientTcpPort = Ed2kNetConfig.tcpPort,
                                    onStatus = { downloadedBytes, speed, message ->
                                        launch {
                                            stateMutex.withLock {
                                                // FIX D17: con la mappa blocchi condivisa ogni peer
                                                // scarica blocchi DIVERSI e riporta l'avanzamento
                                                // globale del file: i fratelli NON si cancellano
                                                // piu' (era D11, che riduceva tutto a UNA fonte).
                                                downloaded = maxOf(downloaded, downloadedBytes)
                                                val percent = if (fileSize > 0) {
                                                    ((downloaded * 100) / fileSize).toInt().coerceIn(0, 100)
                                                } else 0
                                                update(md4Hash) {
                                                    it.copy(
                                                        downloadedBytes = downloaded,
                                                        totalBytes = fileSize,
                                                        progressPercent = percent,
                                                        speedKbps = speed,
                                                        activeSources = totalFoundSources,
                                                        statusText = "[${peer.ip}:${peer.port}] $message"
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    isCancelled = {
                                        selfJob?.isActive != true || completed
                                    }
                                )
                                // FIX KAD-7: ogni peer TCP a cui ci connettiamo e' anche
                                // un potenziale nodo KAD: lo si pinga come seed.
                                offerPeerSeed(peer.ip, peer.port)
                                update(md4Hash) {
                                    it.copy(statusText = "Connessione peer ${peer.ip}:${peer.port}...")
                                }
                                val ok = peerClient.download()
                                if (ok) {
                                    stateMutex.withLock { completed = true }
                                    update(md4Hash) {
                                        it.copy(statusText = "Peer ${peer.ip}:${peer.port} completato")
                                    }
                                } else {
                                    update(md4Hash) {
                                        it.copy(statusText = "Peer ${peer.ip}:${peer.port} non riuscito / in coda")
                                    }
                                }
                            }
                        }
                        peerJobs.joinAll()
                    }
                }

                if (completed) break

                // FIX KAD-START 2 (anti-hammering): riconnettersi a un peer appena
                // caduto ogni 20s e' hammering: i client eMule reagiscono con ban
                // automatici. eMule riprova i peer in coda dopo ~11-12 minuti (tempo
                // medio di consegna dello slot) e i falliti con backoff crescente.
                //   - fonti = 0  -> 15s: la fonte potra' essersi pubblicata su KAD;
                //   - fonti > 0  -> 5 min: finestra di coda, NON hammering.
                delay(if (totalFoundSources == 0) 15_000L else 5 * 60_000L)
            }

            if (completed) {
                // FIX D17: resetta la mappa blocchi condivisa, altrimenti un
                // ri-download dello stesso file nella stessa sessione risulterebbe
                // "gia' completo" con il file vuoto.
                Ed2kSharedBlocks.forget(md4Hash.uppercase())
                // FIX EMULE-1: a file completato il contatore di blocchi non serve piu'
                try { File(partFile.parentFile, partFile.name + ".ctrl").delete() } catch (_: Exception) {}
                // FIX D20: il file si dichiara completo SOLO quando il peer ha davvero
                // scaricato tutto (ok = done.all). Niente più "Completato" con file di zeri.
                if (finalFile.exists()) finalFile.delete()
                val renamed = partFile.renameTo(finalFile)
                update(md4Hash) {
                    if (renamed && finalFile.exists()) {
                        it.copy(
                            downloadedBytes = fileSize,
                            totalBytes = fileSize,
                            progressPercent = 100,
                            speedKbps = 0,
                            statusText = "Completato in Incoming",
                            completed = true,
                            finalFile = finalFile
                        )
                    } else {
                        // FIX D12: se il rename fallisce NON si mente all'utente
                        it.copy(
                            speedKbps = 0,
                            statusText = "Download finito ma impossibile spostare in Incoming (file occupato?)"
                        )
                    }
                }
                // FIX NOTIFY-1: "Superman completato" — notifica visiva+audio.
                // Fuori dalla lambda update{} (che deve tornare Ed2kTransfer puro).
                if (renamed && finalFile.exists()) {
                    DownloadNotifier.onCompleted(
                        transferOf(md4Hash)?.fileName ?: finalFile.name,
                        "eMule"
                    )
                }
            } else {
                update(md4Hash) {
                    it.copy(speedKbps = 0, statusText = "In pausa")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            update(md4Hash) {
                it.copy(
                    error = e.message ?: "Errore motore eD2K",
                    statusText = "Errore motore eD2K: ${e.message}"
                )
            }
        }
    }

    private suspend fun queryEd2kSourcesUdp(md4HashHex: String, fileSize: Long): List<Ed2kPeerSource> =
        withContext(Dispatchers.IO) {
            val sources = linkedMapOf<String, Ed2kPeerSource>()
            val hashBytes = hexToBytes(md4HashHex)
            if (hashBytes.size != 16) return@withContext emptyList()

            val servers = if (activeServers.isNotEmpty()) activeServers.values.take(25) else VERIFIED_LIVE_SERVERS.take(10)

            // OP_GLOBGETSOURCES (0x9A) e OP_GLOBGETSOURCES2 (0x94)
            val pkt9A = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(0xE3.toByte())
                put(0x9A.toByte())
                put(hashBytes)
            }.array()

            val pkt94 = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(0xE3.toByte())
                put(0x94.toByte())
                put(hashBytes)
                putInt(fileSize.toInt())
            }.array()

            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                socket.soTimeout = 700
                for (srv in servers) {
                    try {
                        val addr = InetAddress.getByName(srv.ip)
                        val udpPort = srv.port + 4
                        socket.send(DatagramPacket(pkt9A, pkt9A.size, addr, udpPort))
                        if (fileSize in 1..0xFFFFFFFFL) {
                            socket.send(DatagramPacket(pkt94, pkt94.size, addr, udpPort))
                        }
                    } catch (_: Exception) {}
                }

                val recvBuf = ByteArray(16384)
                val start = System.currentTimeMillis()
                while (System.currentTimeMillis() - start < 4000) {
                    try {
                        val dp = DatagramPacket(recvBuf, recvBuf.size)
                        socket.receive(dp)
                        // OP_GLOBFOUNDSOURCES (0x9B)
                        if (dp.length >= 20 && (dp.data[0].toInt() and 0xFF) == 0xE3 && (dp.data[1].toInt() and 0xFF) == 0x9B) {
                            // eD2K e' little-endian: IP e porta della fonte vanno letti in
                            // quest'ordine. Senza order() il buffer usava il big-endian di
                            // default, quindi ogni fonte usciva con l'IP invertito e la
                            // porta scambiata (8080 -> 36895): TCP verso tutti "rifiutato".
                            val buf = ByteBuffer.wrap(dp.data, 2, dp.length - 2).order(ByteOrder.LITTLE_ENDIAN)
                            val respHash = ByteArray(16)
                            buf.get(respHash)
                            val count = buf.get().toInt() and 0xFF
                            for (i in 0 until count) {
                                if (buf.remaining() < 6) break
                                val ipInt = buf.int.toLong() and 0xFFFFFFFFL
                                val port = buf.short.toInt() and 0xFFFF
                                if (port > 0 && ipInt >= 16777216L) {
                                    val ipStr = "${ipInt and 0xFF}.${(ipInt shr 8) and 0xFF}.${(ipInt shr 16) and 0xFF}.${(ipInt shr 24) and 0xFF}"
                                    if (!ipStr.startsWith("0.") && !ipStr.startsWith("127.") && !ipStr.startsWith("10.") && !ipStr.startsWith("192.168.")) {
                                        sources["$ipStr:$port"] = Ed2kPeerSource(ipStr, port)
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
            sources.values.toList()
        }

    /**
     * Hash client eD2K persistente: identifica questo client verso i peer.
     * Cambiarlo a ogni avvio non impedisce il download ma fa perdere i crediti.
     */
    private fun getOrCreateClientHash(): ByteArray {
        val hashFile = File(configDir, "client_hash.bin")
        try {
            if (hashFile.exists() && hashFile.length() == 16L) {
                val existing = hashFile.readBytes()
                if (existing.size == 16) return existing
            }
        } catch (_: Exception) {}

        val fresh = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        fresh[5] = 0x0E.toByte()  // Magic byte ufficiale eMule
        fresh[14] = 0x6F.toByte() // Magic byte ufficiale eMule
        try {
            configDir.mkdirs()
            hashFile.writeBytes(fresh)
        } catch (_: Exception) {}
        return fresh
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.length < 32) return ByteArray(16)
        return ByteArray(16) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /**
     * Parser multi-risultato: legge TUTTI i file presenti nel pacchetto UDP di risposta del server eD2K
     * e gestisce tutti i tipi di tag (incluso Uint64 0x0B per i file > 4GB e stringhe corte 0x11..0x20).
     */
    private fun parseUdpSearchResMulti(data: ByteArray, len: Int): List<Ed2kRawFileHit> {
        val list = mutableListOf<Ed2kRawFileHit>()
        if (len < 25) return list
        val proto = data[0].toInt() and 0xFF
        val opcode = data[1].toInt() and 0xFF

        val payload: ByteArray = if (proto == 0xD4) {
            try {
                InflaterInputStream(ByteArrayInputStream(data, 2, len - 2)).use { it.readBytes() }
            } catch (_: Exception) {
                return list
            }
        } else if (proto == 0xE3 && (opcode == 0x99 || opcode == 0x93)) {
            data.copyOfRange(2, len)
        } else {
            return list
        }

        try {
            val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)

            // Alcuni pacchetti 0x93 iniziano con il numero totale di risultati (uint32)
            while (buf.remaining() >= 26) {
                val hashBytes = ByteArray(16)
                buf.get(hashBytes)
                val hashHex = hashBytes.joinToString("") { "%02X".format(it) }

                buf.int // Client ID
                buf.short // Client Port
                val tagCount = buf.int

                if (tagCount <= 0 || tagCount > 200) break

                var name = ""
                var sizeLow = 0L
                var sizeHigh = 0L
                var sources = 1
                var completeSources = 1

                for (i in 0 until tagCount) {
                    if (buf.remaining() < 2) break
                    var type = buf.get().toInt() and 0xFF
                    val shortTag = (type and 0x80) != 0
                    type = type and 0x7F

                    val tagId = if (shortTag) {
                        if (buf.remaining() < 1) break
                        buf.get().toInt() and 0xFF
                    } else {
                        if (buf.remaining() < 2) break
                        val nl = buf.short.toInt() and 0xFFFF
                        if (buf.remaining() < nl) break
                        if (nl == 1) {
                            buf.get().toInt() and 0xFF
                        } else {
                            buf.position(buf.position() + nl)
                            0
                        }
                    }

                    when (type) {
                        0x01 -> { // Hash 16 bytes
                            if (buf.remaining() < 16) break
                            buf.position(buf.position() + 16)
                        }
                        0x02 -> { // String standard
                            if (buf.remaining() < 2) break
                            val sl = buf.short.toInt() and 0xFFFF
                            if (buf.remaining() < sl) break
                            val sb = ByteArray(sl)
                            buf.get(sb)
                            if (tagId == 0x01) name = String(sb, Charsets.UTF_8)
                        }
                        0x03 -> { // Uint32
                            if (buf.remaining() < 4) break
                            val v = buf.int.toLong() and 0xFFFFFFFFL
                            when (tagId) {
                                0x02 -> sizeLow = v
                                0x3A -> sizeHigh = v
                                0x15 -> sources = v.toInt()
                                0x30 -> completeSources = v.toInt()
                            }
                        }
                        0x04 -> { // Float32
                            if (buf.remaining() < 4) break
                            buf.float
                        }
                        0x05 -> { // Bool
                            if (buf.remaining() < 1) break
                            buf.get()
                        }
                        0x06 -> { // Blob: len16 + dati
                            if (buf.remaining() < 2) break
                            val blobLength = buf.short.toInt() and 0xFFFF
                            if (buf.remaining() < blobLength) break
                            buf.position(buf.position() + blobLength)
                        }
                        0x08 -> { // Uint16
                            if (buf.remaining() < 2) break
                            val v = buf.short.toInt() and 0xFFFF
                            when (tagId) {
                                0x02 -> sizeLow = v.toLong()
                                0x15 -> sources = v
                                0x30 -> completeSources = v
                            }
                        }
                        0x09 -> { // Uint8
                            if (buf.remaining() < 1) break
                            val v = buf.get().toInt() and 0xFF
                            when (tagId) {
                                0x02 -> sizeLow = v.toLong()
                                0x15 -> sources = v
                                0x30 -> completeSources = v
                            }
                        }
                        0x0B -> { // Uint64 (File > 4GB)
                            if (buf.remaining() < 8) break
                            val v64 = buf.long
                            if (tagId == 0x02) sizeLow = v64
                        }
                        in 0x11..0x20 -> { // Short String (lunghezza 1..16)
                            val sl = type - 0x10
                            if (buf.remaining() < sl) break
                            val sb = ByteArray(sl)
                            buf.get(sb)
                            if (tagId == 0x01) name = String(sb, Charsets.UTF_8)
                        }
                        else -> break
                    }
                }

                val finalSize = if (sizeHigh > 0) (sizeHigh shl 32) or sizeLow else sizeLow
                if (name.isNotBlank() && finalSize > 0L) {
                    list.add(
                        Ed2kRawFileHit(
                            fileName = name,
                            fileSize = finalSize,
                            md4HashHex = hashHex,
                            sources = sources.coerceAtLeast(1),
                            completeSources = completeSources.coerceIn(1, sources.coerceAtLeast(1))
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun gunzipIfNeeded(data: ByteArray): ByteArray {
        if (data.size >= 2 && data[0] == 0x1f.toByte() && data[1] == 0x8b.toByte()) {
            return try {
                GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
            } catch (_: Exception) {
                data
            }
        }
        return data
    }

    private fun parseServerMetBinary(bytes: ByteArray): List<Ed2kServer> {
        val result = mutableListOf<Ed2kServer>()
        if (bytes.size < 5) return result

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val header = buf.get().toInt() and 0xFF
        if (header != 0x0E && header != 0xE0) return result

        val serverCount = buf.int
        val maxSafety = minOf(serverCount, 2000)

        for (i in 0 until maxSafety) {
            if (buf.remaining() < 10) break
            val ipInt = buf.int
            val ipStr = "${ipInt and 0xFF}.${(ipInt shr 8) and 0xFF}.${(ipInt shr 16) and 0xFF}.${(ipInt shr 24) and 0xFF}"
            val port = buf.short.toInt() and 0xFFFF
            val tagCount = buf.int

            val server = Ed2kServer(ip = ipStr, port = port)

            for (t in 0 until minOf(tagCount, 50)) {
                if (!readAndApplyTag(buf, server)) break
            }
            result.add(server)
        }
        return result
    }

    private fun readAndApplyTag(buf: ByteBuffer, server: Ed2kServer): Boolean {
        if (buf.remaining() < 2) return false
        var type = buf.get().toInt() and 0xFF
        val isShortName = (type and 0x80) != 0
        type = type and 0x7F

        var tagId = 0
        if (isShortName) {
            if (buf.remaining() < 1) return false
            tagId = buf.get().toInt() and 0xFF
        } else {
            if (buf.remaining() < 2) return false
            val nameLen = buf.short.toInt() and 0xFFFF
            if (buf.remaining() < nameLen) return false
            if (nameLen == 1) {
                tagId = buf.get().toInt() and 0xFF
            } else {
                buf.position(buf.position() + nameLen)
            }
        }

        when (type) {
            2 -> {
                if (buf.remaining() < 2) return false
                val strLen = buf.short.toInt() and 0xFFFF
                if (buf.remaining() < strLen) return false
                val strBytes = ByteArray(strLen)
                buf.get(strBytes)
                val value = String(strBytes, Charsets.UTF_8)
                if (tagId == 0x01) server.name = value
                else if (tagId == 0x0B) server.description = value
            }
            3 -> {
                if (buf.remaining() < 4) return false
                val v = buf.int
                if (tagId == 0x87 || tagId == 0x01) server.users = v
                else if (tagId == 0x88) server.files = v
            }
            4 -> if (buf.remaining() >= 4) buf.float else return false
            8 -> if (buf.remaining() >= 2) buf.short else return false
            9 -> if (buf.remaining() >= 1) buf.get() else return false
            else -> return false
        }
        return true
    }
}
