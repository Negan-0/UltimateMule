package com.ultimatemule.app.ed2k

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.InflaterInputStream

/** Un contatto della rete Kad (un altro client eMule). */
data class KadContact(
    val id: ByteArray,
    val ip: String,
    // FIX utente 12-12 (era val): markAlive aggiorna la porta UDP del contatto
    // quando risponde da una porta esterna diversa (NAT/CGNAT, come fa aMule).
    var udpPort: Int,
    val tcpPort: Int,
    val version: Int,
    var lastSeen: Long = System.currentTimeMillis(),
    var failures: Int = 0
)

/** File trovato tramite una ricerca per keyword su Kad. */
data class KadFileHit(
    val hashHex: String,
    val fileName: String,
    val sizeBytes: Long,
    val sources: Int,
    val completeSources: Int
)

/** Fonte (client) trovata tramite una ricerca per fonte su Kad. */
data class KadSourceHit(
    val ip: String,
    val port: Int
)

/**
 * Tabella di routing Kademlia semplificata ma corretta:
 * 128 bucket (uno per bit del prefisso XOR), massimo 20 contatti per bucket,
 * ricerca dei K contatti piu' vicini al target per distanza XOR.
 */
class KadRoutingTable(private val localId: ByteArray) {

    private val buckets = Array(128) { mutableListOf<KadContact>() }
    private val lock = Any()

    fun add(contact: KadContact): Boolean {
        if (contact.id.size != 16) return false
        if (contact.ip.isBlank() || contact.udpPort <= 0) return false

        val index = bucketIndex(contact.id)
        if (index < 0) return false

        synchronized(lock) {
            val bucket = buckets[index]
            val existing = bucket.firstOrNull { it.id.contentEquals(contact.id) }
            if (existing != null) {
                // Non si azzera nulla: comparire in una lista di qualcun altro non
                // prova che il nodo sia vivo. Solo una risposta diretta (markAlive)
                // lo conferma, altrimenti un nodo morto resterebbe per sempre
                // occupando un posto nel bucket.
                return false
            }
            if (bucket.size >= 20) {
                // bucket pieno: si scarta il piu' vecchio solo se ha fallito
                val oldest = bucket.minByOrNull { it.lastSeen } ?: return false
                if (oldest.failures >= 3) {
                    bucket.remove(oldest)
                    bucket.add(contact)
                    return true
                }
                return false
            }
            bucket.add(contact)
            return true
        }
    }

    fun closestTo(target: ByteArray, count: Int): List<KadContact> {
        val snapshot = synchronized(lock) { buckets.flatMap { it.toList() } }
        return snapshot.sortedWith { left, right -> compareXorDistance(left.id, right.id, target) }
            .take(count)
    }

    fun randomContacts(count: Int): List<KadContact> {
        val snapshot = synchronized(lock) { buckets.flatMap { it.toList() } }
        return snapshot.shuffled().take(count)
    }

    fun allContacts(): List<KadContact> = synchronized(lock) { buckets.flatMap { it.toList() } }

    fun bucketContacts(index: Int): List<KadContact> =
        if (index in 0 until 128) synchronized(lock) { buckets[index].toList() } else emptyList()

    /**
     * ID casuale che cade nello stesso bucket di `index`, cioe' con i bit prima di
     * `index` uguali al nostro, il bit `index` invertito e i successivi casuali.
     * Serve come target del refresh: e' quello che fa eMule in CRoutingZone::RandomLookup().
     */
    fun randomIdInBucket(index: Int, random: SecureRandom): ByteArray? {
        if (index !in 0 until 128) return null

        val byteIndex = index / 8
        val bitIndex = index % 8
        val out = localId.copyOf()
        val noise = ByteArray(16).also { random.nextBytes(it) }

        val upperMask = (0xFF shl (8 - bitIndex)) and 0xFF
        val lowerMask = 0xFF ushr (bitIndex + 1)
        val flippedBit = 0x80 shr bitIndex

        // Il bit va INVERTITO (xor), non messo a 1: se il nostro bit era gia' 1
        // un OR lascerebbe l'ID nel bucket precedente.
        out[byteIndex] = (
            (localId[byteIndex].toInt() and upperMask) or
                ((localId[byteIndex].toInt() xor flippedBit) and flippedBit) or
                (noise[byteIndex].toInt() and lowerMask)
            ).toByte()

        for (i in byteIndex + 1 until 16) out[i] = noise[i]
        return out
    }

    fun size(): Int = synchronized(lock) { buckets.sumOf { it.size } }

    /**
     * Il nodo ha risposto da questo indirizzo: e' vivo, i fallimenti si azzerano.
     * FIX KAD-2: prima si matchava ip E porta; dietro NAT/CGNAT la risposta
     * arriva da una porta esterna diversa, quindi il nodo vivo non veniva mai
     * riconosciuto e continuava ad accumulare fallimenti. Ora si matcha prima
     * ip+porta e poi, se serve, la sola IP, aggiornando la porta del contatto
     * (e' quello che fa aMule in AddContact2: la porta UDP puo' cambiare).
     */
    fun markAlive(ip: String, udpPort: Int) {
        synchronized(lock) {
            for (bucket in buckets) {
                val contact = bucket.firstOrNull { it.ip == ip && it.udpPort == udpPort }
                    ?: bucket.firstOrNull { it.ip == ip }
                    ?: continue
                contact.lastSeen = System.currentTimeMillis()
                contact.failures = 0
                if (contact.udpPort != udpPort) contact.udpPort = udpPort
                return
            }
        }
    }

    /**
     * Nessuna risposta da questo indirizzo entro il timeout.
     * `lastSeen` non viene toccato: e' l'ultima volta che il nodo ha risposto.
     */
    fun markFailure(ip: String, udpPort: Int) {
        synchronized(lock) {
            for (bucket in buckets) {
                val contact = bucket.firstOrNull { it.ip == ip && it.udpPort == udpPort } ?: continue
                contact.failures++
                return
            }
        }
    }

    /** Contatti che hanno superato il numero massimo di richieste senza risposta. */
    fun contactsToPurge(maxFailures: Int): List<KadContact> =
        synchronized(lock) { buckets.flatMap { it.toList() }.filter { it.failures >= maxFailures } }

    fun remove(id: ByteArray): Boolean = synchronized(lock) {
        for (bucket in buckets) {
            val contact = bucket.firstOrNull { it.id.contentEquals(id) } ?: continue
            bucket.remove(contact)
            return true
        }
        false
    }

    /** Indice del bucket = numero di bit iniziali uguali tra i due ID. */
    private fun bucketIndex(other: ByteArray): Int {
        for (i in 0 until 16) {
            val diff = (localId[i].toInt() xor other[i].toInt()) and 0xFF
            if (diff != 0) {
                var bit = 0
                while (bit < 8 && (diff and (0x80 shr bit)) == 0) bit++
                val index = i * 8 + bit
                return if (index in 0 until 128) index else -1
            }
        }
        return -1 // stesso ID del nodo locale
    }

    /** Distanza XOR: confronto lessicografico dei byte XOR. */
    private fun compareXorDistance(a: ByteArray, b: ByteArray, target: ByteArray): Int {
        for (i in 0 until 16) {
            val da = (a[i].toInt() xor target[i].toInt()) and 0xFF
            val db = (b[i].toInt() xor target[i].toInt()) and 0xFF
            if (da != db) return da - db
        }
        return 0
    }
}

/**
 * Parser di nodes.dat.
 *
 * Esistono due layout in circolazione e vanno riconosciuti, non indovinati:
 *  - storico:  <version 1><count 4>                     + count * 25 byte
 *  - v2:       <magic 4><format 4><count 4>             + count * 34 byte
 *              (record piu' lungo per via di UDP key/IP chiave e flag)
 * In entrambi i casi il record inizia con: ID 16, IP 4, porta UDP 2, porta TCP 2,
 * versione Kad 1 (little-endian).
 * Il layout viene scelto validando le entry (IP pubblici, porte, versione 1..10).
 */
object KadNodesDat {

    private const val RECORD_25 = 25
    private const val RECORD_34 = 34

    fun parse(bytes: ByteArray): List<KadContact> {
        if (bytes.size < 12) return emptyList()

        parseModern(bytes)?.let { if (it.size >= 5) return it }
        parseHistoric(bytes)?.let { if (it.size >= 5) return it }
        return emptyList()
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int {
        if (offset + 2 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int {
        if (offset + 4 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun ipString(bytes: ByteArray, offset: Int): String {
        if (offset + 4 > bytes.size) return "0.0.0.0"
        return "${bytes[offset].toInt() and 0xFF}." +
            "${bytes[offset + 1].toInt() and 0xFF}." +
            "${bytes[offset + 2].toInt() and 0xFF}." +
            "${bytes[offset + 3].toInt() and 0xFF}"
    }

    private fun parseHistoric(bytes: ByteArray): List<KadContact>? {
        if (bytes.size < 5) return null
        val version = bytes[0].toInt() and 0xFF
        if (version > 2) return null
        val count = readIntLe(bytes, 1)
        if (count <= 0 || count > 100_000) return null
        if (bytes.size < 5 + count * RECORD_25) return null
        return records(bytes, 5, RECORD_25, count)
    }

    /**
     * Formato moderno: <0><versione 1..3>[<edition 4> se v3]<conteggio> + record.
     *  - v1: record da 25 byte
     *  - v2: record da 34 byte (+ UDP key + byte verified)
     *  - v3: come v2; con edition=1 ("bootstrap edition") i record tornano da 25
     * FIX KAD-5: prima si accettava solo la v2: un file v3 (il formato che
     * eMule 0.49+ scrive oggi) dava 0 semi in silenzio.
     */
    private fun parseModern(bytes: ByteArray): List<KadContact>? {
        if (readIntLe(bytes, 0) != 0) return null
        val version = readIntLe(bytes, 4)
        if (version !in 1..3) return null

        var countOffset = 8
        var recordSize = if (version == 1) RECORD_25 else RECORD_34
        if (version == 3) {
            if (readIntLe(bytes, 8) == 1) recordSize = RECORD_25
            countOffset = 12
        }

        val count = readIntLe(bytes, countOffset)
        if (count <= 0 || count > 100_000) return null
        val start = countOffset + 4
        if (bytes.size < start + count * recordSize) return null
        return records(bytes, start, recordSize, count)
    }

    private fun records(bytes: ByteArray, start: Int, recordSize: Int, count: Int): List<KadContact>? {
        val result = ArrayList<KadContact>(count)
        var valid = 0

        for (i in 0 until count) {
            val p = start + i * recordSize
            if (p + 25 > bytes.size) break
            val ip = ipString(bytes, p + 16)
            val udpPort = readU16(bytes, p + 20)
            val tcpPort = readU16(bytes, p + 22)
            val version = bytes[p + 24].toInt() and 0xFF
            val id = bytes.copyOfRange(p, p + 16)

            if (!isPlausible(ip, udpPort, tcpPort, version)) continue
            if (result.any { it.id.contentEquals(id) }) continue

            result.add(KadContact(id, ip, udpPort, tcpPort, version))
            valid++
        }

        // layout sbagliato = quasi nessuna entry valida
        if (count > 0 && valid * 2 < count) return null
        return result
    }

    private fun isPlausible(ip: String, udpPort: Int, tcpPort: Int, version: Int): Boolean {
        if (udpPort < 1024 || udpPort > 65535) return false
        if (tcpPort != 0 && (tcpPort < 1024 || tcpPort > 65535)) return false
        if (version < 1 || version > 30) return false

        val parts = ip.split(".")
        if (parts.size != 4) return false
        val first = parts[0].toIntOrNull() ?: return false
        val second = parts[1].toIntOrNull() ?: return false
        if (first == 0 || first == 10 || first == 127 || first >= 224) return false
        if (first == 192 && second == 168) return false
        if (first == 172 && second in 16..31) return false
        return true
    }
}

/**
 * Client Kad2 (rete Kademlia di eMule): bootstrap, tabella di routing,
 * ricerca per keyword e ricerca per fonti.
 *
 * Formato pacchetto Kad: <0xE4><opcode><payload>, interi little-endian.
 * 0xE5 = payload compresso zlib.
 */
class KadClient(
    private val configDir: File,
    private val onLog: (String) -> Unit
) {

    companion object {
        private const val PROTOCOL = 0xE4
        private const val PACKED_PROTOCOL = 0xE5

        private const val OP_BOOTSTRAP_REQ = 0x01
        private const val OP_BOOTSTRAP_RES = 0x09
        private const val OP_HELLO_REQ = 0x11
        private const val OP_HELLO_RES = 0x19
        private const val OP_REQ = 0x21
        private const val OP_RES = 0x29
        private const val OP_SEARCH_KEY_REQ = 0x33
        private const val OP_SEARCH_SOURCE_REQ = 0x34
        private const val OP_SEARCH_RES = 0x3B
        private const val OP_SEARCH_RES_OLD = 0x38
        private const val OP_PING = 0x60
        private const val OP_PONG = 0x61

        private const val KAD_VERSION = 0x09
        private const val CONTACT_SIZE = 25
        private const val LOCAL_TCP_PORT = 4662
		private const val MIN_CONTACTS_CONNECTED = 5

        /** Quanti contatti chiedere in una KADEMLIA2_REQ di tipo "nodo" (come eMule). */
        private const val KADEMLIA_FIND_NODE = 11

        /** Un bucket non aggiornato da 10 minuti viene rinfrescato. */
        private const val BUCKET_REFRESH_INTERVAL_MS = 20 * 60 * 1000L

        /** Bucket rinfrescati per ciclo di manutenzione (30 s): limita il traffico. */
        private const val BUCKETS_PER_CYCLE = 4

        /** Nodi a cui si chiede il refresh di un singolo bucket. */
        private const val REQUESTS_PER_BUCKET = 3

        /** Nessuna risposta entro questo tempo = richiesta fallita. */
        private const val ACK_TIMEOUT_MS = 25_000L

        /** Dopo 3 richieste senza risposta il contatto esce dalla tabella. */
        private const val MAX_FAILURES = 10

        /** Un contatto non risentito da 15 minuti va interrogato con un HELLO. */
        private const val IDLE_PING_MS = 15 * 60 * 1000L
        private const val MAX_PINGS_PER_CYCLE = 5

        /** FIX KAD-7: riprova il ping seed alla stessa porta UDP al piu' ogni 10 minuti. */
        private const val PEER_SEED_RETRY_MS = 10 * 60 * 1000L

        /** Nodi interrogati al primo salto di una ricerca. */
        private const val FIRST_HOP = 8

        /** Primo salto piu' due successivi: poi la ricerca a catena si chiude. */
        private const val MAX_LOOKUP_HOPS = 3

        /** Tetto di sicurezza sul numero totale di 0x21 per ricerca. */
        private const val MAX_LOOKUP_REQUESTS = 16
        private const val LOOKUP_TTL_MS = 20_000L
        private const val LOOKUP_NEXT_HOP = 3

        private const val TAG_FILENAME = 0x01
        private const val TAG_FILESIZE = 0x02
        private const val TAG_SOURCES = 0x15
        private const val TAG_COMPLETE_SOURCES = 0x30
        private const val TAG_FILESIZE_HI = 0x3A
        private const val TAG_SOURCE_UPORT = 0xFC
        private const val TAG_SOURCE_PORT = 0xFD
        private const val TAG_SOURCE_IP = 0xFE
    }

    private class SearchCollector(val key: ByteArray) {
        val files = LinkedHashMap<String, KadFileHit>()
        val sources = LinkedHashMap<String, KadSourceHit>()
        val answeredBy = HashSet<String>()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val collectors = ConcurrentHashMap<String, SearchCollector>()

    private var socket: DatagramSocket? = null

    /** FIX KAD-7: "ip:portaUDP" -> istante dell'ultimo ping seed a quel peer. */
    private val peerSeedTried = ConcurrentHashMap<String, Long>()
    private var receiveJob: Job? = null
    private var maintenanceJob: Job? = null
    private var table: KadRoutingTable? = null

    @Volatile
    private var running = false
    private var generation = 0

    var localId: ByteArray = ByteArray(16)
        private set

    /** Nodi che hanno risposto almeno una volta ("ip:portaUDP"): l'unica prova di vita reale. */
    private val aliveNodes: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun verifiedCount(): Int = aliveNodes.size

    /** Una risposta da questo nodo prova che e' vivo: aggiorna tabella e conteggio. */
    private fun markNodeAlive(ip: String, udpPort: Int) {
        table?.markAlive(ip, udpPort)
        aliveNodes.add("$ip:$udpPort")
    }

    /** Richieste in attesa di risposta: indirizzo -> scadenza. */


    /** Ricerche di nodi in corso, per chiave (target in esadecimale). */
    private val lookups = ConcurrentHashMap<String, Lookup>()

    /** Pacchetti ricevuti per opcode: dice cosa risponde davvero la rete. */
    private val rxCounts = ConcurrentHashMap<Int, Int>()

    /** Cosa chiedere ai nodi di un salto: solo nodi, oppure anche una ricerca. */
    private enum class LookupKind { NODES, KEYWORD, SOURCE }

    /** Stato di una ricerca a catena: chi ho gia' interrogato, quante richieste. */
    private class Lookup(val target: ByteArray, val kind: LookupKind, val startedAt: Long) {
        val queried = HashSet<String>()
        var requests = 0
        var hops = 1
        var activityAt: Long = startedAt
    }

    /** Ultimo refresh inviato per ciascun bucket (epoch ms, 0 = mai). */
    private val bucketRefreshedAt = LongArray(128)

    /** Solo per i target casuali del refresh: non serve un PRNG crittografico qui. */
    private val refreshRandom = SecureRandom()

    fun contactCount(): Int = table?.size() ?: 0

    fun isConnected(): Boolean = aliveNodes.size >= MIN_CONTACTS_CONNECTED

    /**
     * FIX KAD-7 (seed dai peer live): i nodes.dat pubblici contengono quasi solo
     * contatti morti (verifica 12-12-2026: 0 risposte su 169 contatti di un file
     * pure aggiornato il giorno prima), mentre i peer eMule a cui il download e'
     * gia' connesso in TCP rispondono al bootstrap [E4 01] in pochi secondi
     * (8 risposte su 19 peer testati). La porta UDP KAD di un peer e' 4672
     * (default), oppure tcpPort+10 o tcpPort+3. Da chiamare per ogni peer TCP
     * a cui il download si connette: le risposte 0x09 popolano la tabella come
     * un normale bootstrap.
     */
    fun offerPeerSeed(ip: String, tcpPort: Int) {
        if (!running) return
        val now = System.currentTimeMillis()
        val ports = linkedSetOf(4672, tcpPort + 10, tcpPort + 3).filter { it in 1..65535 }
        var pinged = 0
        for (p in ports) {
            val last = peerSeedTried["$ip:$p"]
            if (last != null && now - last < PEER_SEED_RETRY_MS) continue
            peerSeedTried["$ip:$p"] = now
            sendTo(buildPacket(OP_BOOTSTRAP_REQ, ByteArray(0)), ip, p)
            pinged++
        }
        if (pinged == 0) return
        if (peerSeedTried.size > 600) {
            peerSeedTried.entries.removeAll { now - it.value > PEER_SEED_RETRY_MS }
        }
        onLog("Kad: ping seed al peer $ip (porte ${ports.joinToString("/")})")
    }

    /**
     * Avvia il nodo: socket UDP, ID persistente, seed da nodes.dat, bootstrap.
     * Ritorna il numero di nodi seed caricati.
     */
    fun start(nodesDat: File?): Int {
        stop()

        localId = loadOrCreateId()
        val routing = KadRoutingTable(localId)
        table = routing

        val sock = try {
            DatagramSocket(4672)
        } catch (_: Exception) {
            DatagramSocket()
        }
        sock.soTimeout = 500
        socket = sock
        running = true
        val myGeneration = ++generation

        var seedCount = 0
        if (nodesDat != null && nodesDat.exists()) {
            try {
                val seeds = KadNodesDat.parse(nodesDat.readBytes())
                seedCount = seeds.size
                seeds.take(300).forEach { routing.add(it) }
                onLog("Kad: $seedCount nodi letti da nodes.dat")
            } catch (_: Exception) {
                onLog("Kad: nodes.dat illeggibile")
            }
        }

        receiveJob = scope.launch { receiveLoop(sock, myGeneration) }

        val seeds = routing.randomContacts(40)
        for (seed in seeds) {
            send(buildPacket(OP_BOOTSTRAP_REQ, ByteArray(0)), seed)
        }

        maintenanceJob = scope.launch { maintenanceLoop(myGeneration) }

        onLog("Kad: bootstrap inviato a ${seeds.size} nodi (ID ${localId.toHex().take(8)}...)")
        return seedCount
    }

    fun stop() {
        running = false
        generation++
        receiveJob?.cancel()
        maintenanceJob?.cancel()
        receiveJob = null
        maintenanceJob = null
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        table = null
        collectors.clear()
        pending.clear()
        lookups.clear()
    }

    // ------------------------------------------------------------------ ricerca

    /** Ricerca per keyword. Usa un solo termine: e' Kad a indicizzare le parole. */
    suspend fun searchKeyword(word: String, timeoutMs: Long = 8_000): List<KadFileHit> {
        val keyword = word.trim().lowercase()
        if (keyword.toByteArray(Charsets.UTF_8).size < 3) return emptyList()

        // Kad abbina l'hash MD4 della keyword in minuscolo.
        val key = Md4.hash(keyword.toByteArray(Charsets.UTF_8))
        val collector = SearchCollector(key)
        val mapKey = key.toHex()
        collectors[mapKey] = collector

        try {
            val nodes = table?.closestTo(key, FIRST_HOP) ?: return emptyList()
            if (nodes.isEmpty()) return emptyList()

            // La ricerca non finisce su questi 8 nodi: si registra una ricerca di
            // nodi sullo stesso target, cosi' ogni 0x29 porta al salto successivo.
            registerLookup(key, nodes, LookupKind.KEYWORD)

            val request = buildSearchKeyRequest(key)
            for (node in nodes) {
                sendTracked(buildFindNodeRequest(key, node.id), node)
                // FIX KAD-2: la richiesta di ricerca NON si traccia. In Kademlia un
                // nodo senza risultati NON risponde affatto: quel silenzio e'
                // legittimo e NON e' un fallimento del nodo.
                send(request, node)
            }

            waitForAnswers(collector, nodes.size, timeoutMs, mapKey)
            return collector.files.values.toList()
        } finally {
            collectors.remove(mapKey)
            lookups.remove(mapKey)
        }
    }

    /** Ricerca delle fonti di un file (hash MD4 a 16 byte). */
    suspend fun searchSources(fileHash: ByteArray, timeoutMs: Long = 8_000): List<KadSourceHit> {
        if (fileHash.size != 16) return emptyList()
        val collector = SearchCollector(fileHash)
        val mapKey = fileHash.toHex()
        collectors[mapKey] = collector

        try {
            val nodes = table?.closestTo(fileHash, FIRST_HOP) ?: return emptyList()
            if (nodes.isEmpty()) return emptyList()

            registerLookup(fileHash, nodes, LookupKind.SOURCE)

            val request = buildSearchSourceRequest(fileHash)
            for (node in nodes) {
                sendTracked(buildFindNodeRequest(fileHash, node.id), node)
                // FIX KAD-2: silenzio = nessuna fonte indicizzata, non un nodo morto
                send(request, node)
            }

            waitForAnswers(collector, nodes.size, timeoutMs, mapKey)
            return collector.sources.values.toList()
        } finally {
            collectors.remove(mapKey)
            lookups.remove(mapKey)
        }
    }

    private suspend fun waitForAnswers(
        collector: SearchCollector,
        expected: Int,
        timeoutMs: Long,
        lookupKey: String? = null
    ) {
        val startedAt = System.currentTimeMillis()
        var lastSize = 0
        var lastChangeAt = startedAt

        while (System.currentTimeMillis() - startedAt < timeoutMs) {
            delay(200)
            val size = collector.files.size + collector.sources.size + collector.answeredBy.size
            if (size != lastSize) {
                lastSize = size
                lastChangeAt = System.currentTimeMillis()
            }

            // finche' la ricerca a catena e' viva si aspetta: i salti successivi
            // possono portare altri risultati
            val walking = lookupKey != null && lookups.containsKey(lookupKey)
            if (!walking && collector.answeredBy.size >= expected) return

            val lookupActivity = if (lookupKey != null) lookups[lookupKey]?.activityAt ?: 0L else 0L
            val lastActivity = maxOf(lastChangeAt, lookupActivity)
            // nessuna attivita' da 2 secondi: inutile aspettare
            if (collector.answeredBy.isNotEmpty() && System.currentTimeMillis() - lastActivity > 2_000) return
        }
    }

    // ------------------------------------------------------------------ ricezione

    private suspend fun receiveLoop(sock: DatagramSocket, myGeneration: Int) {
        val buffer = ByteArray(8192)
        while (running && generation == myGeneration && socket === sock) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                sock.receive(packet)
                handle(packet)
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) {
            }
        }
    }

    private fun handle(packet: DatagramPacket) {
        val length = packet.length
        if (length < 2) return

        val rawIp = packet.address?.hostAddress ?: return
        val ip = rawIp.removePrefix("/").removePrefix("::ffff:") // Risolve il bug delle reti mobili 4G/5G
        val sourcePort = packet.port
        if (sourcePort <= 0) return

        // FIX KAD-2: la risposta si matcha per SOLA IP: dietro NAT/CGNAT puo'
        // arrivare da una porta esterna diversa, e matchare anche la porta
        // brucerebbe nodi perfettamente vivi.
        val matchedKey = pending.entries.firstOrNull { (_, req) ->
		    req.ip == ip
		}?.key
		if (matchedKey != null && pending.remove(matchedKey) != null) {
		    markNodeAlive(ip, sourcePort)
		}

        val data = packet.data
        val protocol = data[0].toInt() and 0xFF

        val opcode: Int
        val payload: ByteArray
        if (protocol == PROTOCOL) {
            opcode = data[1].toInt() and 0xFF
            payload = data.copyOfRange(2, length)
        } else if (protocol == PACKED_PROTOCOL) {
            val packed = inflate(data, 2, length - 2) ?: return
            if (packed.isEmpty()) return
            opcode = packed[0].toInt() and 0xFF
            payload = packed.copyOfRange(1, packed.size)
        } else {
            return
        }

        rxCounts.merge(opcode, 1, Int::plus)

        when (opcode) {
            OP_BOOTSTRAP_RES -> handleBootstrapRes(payload, ip, sourcePort)
            OP_HELLO_RES -> handleHelloAnswer(payload, ip, sourcePort)
            OP_HELLO_REQ -> sendTo(buildHello(OP_HELLO_RES), ip, sourcePort)
            OP_REQ -> handleFindNodeRequest(payload, ip, sourcePort)
            OP_RES -> handleNodesRes(payload)
            // FIX KAD-1: il 0x3B (Kad2) porta l'ID del mittente in testa,
            // il vecchio 0x38 no: il parser deve saperlo.
            OP_SEARCH_RES -> handleSearchRes(payload, ip, sourcePort, true)
            OP_SEARCH_RES_OLD -> handleSearchRes(payload, ip, sourcePort, false)
            OP_PING -> sendTo(buildPacket(OP_PONG, ByteArray(0)), ip, sourcePort)
        }
    }

    private fun handleBootstrapRes(payload: ByteArray, ip: String, sourcePort: Int) {
        val routing = table ?: return

        // layout A: <count 2> (<contact 25>)*
        // layout B: <id 16><tcp 2><ver 1><count 2> (<contact 25>)*
        var headerSize = 0
        var count = 0
        var responderId: ByteArray? = null
        var responderTcp = 0
        var responderVersion = 0

        // FIX KAD-4: il layout B (KADEMLIA2 reale) va provato PER PRIMO: e'
        // quello che mandano i nodi moderni; provando prima l'A si rischia di
        // leggere i primi 2 byte dell'ID del risponditore come "numero contatti".
        if (payload.size >= 21) {
            val candidate = readU16(payload, 19)
            if (candidate in 0..1000 && payload.size >= 21 + candidate * CONTACT_SIZE) {
                headerSize = 21
                count = candidate
                responderId = payload.copyOfRange(0, 16)
                responderTcp = readU16(payload, 16)
                responderVersion = payload[18].toInt() and 0xFF
            }
        }
        if (headerSize == 0 && payload.size >= 2) {
            val candidate = readU16(payload, 0)
            if (candidate in 0..1000 && payload.size >= 2 + candidate * CONTACT_SIZE) {
                headerSize = 2
                count = candidate
            }
        }
        if (headerSize == 0) return

        if (responderId != null) {
            routing.add(KadContact(responderId, ip, sourcePort, responderTcp, responderVersion))
        } else {
            // layout senza ID del risponditore: glielo chiediamo con un HELLO
            sendTo(buildHello(OP_HELLO_REQ), ip, sourcePort)
        }
        // ha risposto al bootstrap: e' vivo, conta come verificato
        markNodeAlive(ip, sourcePort)

        var added = 0
        var offset = headerSize
        for (i in 0 until count) {
            if (offset + CONTACT_SIZE > payload.size) break
            val contact = readContact(payload, offset) ?: break
			offset += CONTACT_SIZE
            if (routing.add(contact)) added++
        }

        if (added > 0) {
            onLog("Kad: +$added contatti dal bootstrap (totale ${routing.size()})")
            val hello = buildHello(OP_HELLO_REQ)
            routing.randomContacts(5).forEach { send(hello, it) }
        } else {
            onLog("Kad: bootstrap da $ip:$sourcePort senza nuovi contatti (totale ${routing.size()})")
        }
    }

    /**
     * KADEMLIA2_REQ (0x21): <quanti contatti 1><target 16><ID destinatario 16>.
     *
     * eMule risponde solo se l'ID destinatario e' il proprio, quindi una richiesta
     * indirizzata altrove va ignorata. Chi non risponde viene prima o poi tolto
     * dalla tabella degli altri nodi, e la nostra tabella si svuota.
     */
    private fun handleFindNodeRequest(payload: ByteArray, ip: String, sourcePort: Int) {
        val routing = table ?: return
        if (payload.size < 33) return

        val wanted = payload[0].toInt() and 0xFF
        val target = payload.copyOfRange(1, 17)
        val receiver = payload.copyOfRange(17, 33)
        if (!receiver.contentEquals(localId)) return

        val contacts = routing.closestTo(target, wanted.coerceIn(1, KADEMLIA_FIND_NODE))
        if (contacts.isEmpty()) return

        val out = ByteBuffer.allocate(17 + contacts.size * CONTACT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        out.put(target)
        out.put(contacts.size.toByte())
        contacts.forEach { writeContact(out, it) }

        sendTo(buildPacket(OP_RES, out.array()), ip, sourcePort)
    }

    /**
     * KADEMLIA2_REQ per il refresh di un bucket: la richiesta e' indirizzata al
     * singolo nodo, quindi il pacchetto va costruito per contatto (contiene il suo ID).
     */
    private fun buildSearchKeyRequest(keywordHash: ByteArray): ByteArray {
        val payload = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(keywordHash)
            putShort(0.toShort()) // start position, bit alto = espressione di ricerca assente
        }.array()
        return buildPacket(OP_SEARCH_KEY_REQ, payload)
    }

    private fun buildSearchSourceRequest(fileHash: ByteArray): ByteArray {
        val payload = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(fileHash)
            putShort(0.toShort())
        }.array()
        return buildPacket(OP_SEARCH_SOURCE_REQ, payload)
    }

    private fun buildFindNodeRequest(target: ByteArray, receiverId: ByteArray): ByteArray {
        val payload = ByteBuffer.allocate(33).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(KADEMLIA_FIND_NODE.toByte()) // 0x00 = KAD2_FIND_NODE (non inviare 11!)
            put(target)
            put(receiverId)
        }.array()
        return buildPacket(OP_REQ, payload)
    }

    /**
     * Refresh dei bucket piu' vecchi: per ciascuno si chiede ai nodi che lo
     * compongono i contatti piu' vicini a un ID casuale interno al bucket.
     */
    private fun refreshBuckets(routing: KadRoutingTable) {
        val now = System.currentTimeMillis()
        var requests = 0
        var bucketsTouched = 0

        // i bucket aggiornati meno di recente hanno la precedenza
        val order = (0 until 128).sortedBy { bucketRefreshedAt[it] }

        for (index in order) {
            if (bucketsTouched >= BUCKETS_PER_CYCLE) break
            val last = bucketRefreshedAt[index]
            if (last != 0L && now - last < BUCKET_REFRESH_INTERVAL_MS) continue

            // Un bucket vuoto non si "rinfresca": e' vuoto perche' nessun contatto
            // cade in quel prefisso. Prima si interrogavano comunque i 3 nodi piu'
            // vicini al target, e siccome con 128 bucket quasi tutti sono vuoti
            // partivano 12 richieste per ciclo sempre verso gli stessi nodi, che
            // finivano per essere rimossi per timeout. La tabella cresce con
            // randomLookup(), che interroga l'intero spazio degli ID.
            val inside = routing.bucketContacts(index)
            if (inside.isEmpty()) {
                bucketRefreshedAt[index] = now
                continue
            }

            val target = routing.randomIdInBucket(index, refreshRandom) ?: continue
            val contacts = inside.take(REQUESTS_PER_BUCKET)

            contacts.forEach { contact ->
                sendTracked(buildFindNodeRequest(target, contact.id), contact)
                requests++
            }

            // Da qui la ricerca prosegue: ogni 0x29 porta al salto successivo.
            registerLookup(target, contacts, LookupKind.NODES)

            bucketRefreshedAt[index] = now
            bucketsTouched++
        }

        if (requests > 0) {
            onLog("Kad: refresh di $bucketsTouched bucket, $requests richieste 0x21 inviate")
        }
    }

    /**
     * Lookup su un ID completamente casuale (CRoutingZone::RandomLookup di eMule):
     * e' il modo in cui la tabella scopre nodi nuovi, non il refresh dei bucket,
     * che interroga solo chi conosciamo gia'.
     */
    private fun randomLookup(routing: KadRoutingTable) {
        if (routing.size() == 0) return
        val target = ByteArray(16).also { refreshRandom.nextBytes(it) }
        val contacts = routing.closestTo(target, REQUESTS_PER_BUCKET)
        if (contacts.isEmpty()) return
        contacts.forEach { sendTracked(buildFindNodeRequest(target, it.id), contact = it) }
        registerLookup(target, contacts, LookupKind.NODES)
        onLog("Kad: lookup su ID casuale, ${contacts.size} richieste 0x21")
    }

    /** Rilegge i seed da nodes.dat quando la tabella si e' svuotata. */
    private fun reloadSeeds(routing: KadRoutingTable) {
        val file = File(configDir, "nodes.dat")
        if (!file.exists()) return
        val seeds = try {
            KadNodesDat.parse(file.readBytes())
        } catch (_: Exception) {
            emptyList()
        }
        if (seeds.isEmpty()) return

        val added = seeds.take(300).count { routing.add(it) }
        if (added == 0) return

        onLog("Kad: tabella vuota, $added seed rialetti da nodes.dat (totale ${routing.size()})")
        val bootstrap = buildPacket(OP_BOOTSTRAP_REQ, ByteArray(0))
        routing.randomContacts(20).forEach { sendTracked(bootstrap, it) }
    }

    /** Riepilogo di cosa e' arrivato: senza sapere quali opcode rispondono non si diagnostica la rete. */
    private fun logRxCounts() {
        if (rxCounts.isEmpty()) {
            onLog("Kad: nessun pacchetto ricevuto negli ultimi 30 s")
            return
        }
        val text = rxCounts.entries.sortedByDescending { it.value }
            .joinToString(", ") { "0x%02X x%d".format(it.key, it.value) }
        rxCounts.clear()
        onLog("Kad: pacchetti ricevuti (30 s): $text")
    }

    /** Contatto in rete: ID 16, IP 4, porta UDP 2, porta TCP 2, versione 1. */
    private fun writeContact(out: ByteBuffer, contact: KadContact) {
        out.put(contact.id)
        out.put(ipBytes(contact.ip))
        out.putShort(contact.udpPort.toShort())
        out.putShort(contact.tcpPort.toShort())
        out.put(contact.version.toByte())
    }

    private fun ipBytes(ip: String): ByteArray {
        val parts = ip.split(".")
        if (parts.size != 4) return ByteArray(4)
        return ByteArray(4) { i -> (parts[i].toIntOrNull() ?: 0).toByte() }
    }

    private fun handleHelloAnswer(payload: ByteArray, ip: String, sourcePort: Int) {
        if (payload.size < 19) return
        val id = payload.copyOfRange(0, 16)
        val tcpPort = readU16(payload, 16)
        val version = payload[18].toInt() and 0xFF
        table?.add(KadContact(id, ip, sourcePort, tcpPort, version))
        markNodeAlive(ip, sourcePort) // FIX KAD-3: una risposta e' una prova di vita
    }

    private fun handleNodesRes(payload: ByteArray) {
        val routing = table ?: return

        // <target 16><count 1><contatti 25>*, come KADEMLIA_RES_DEPRECATED in opcodes.h.
        if (payload.size < 17) return
        val target = payload.copyOfRange(0, 16)
        val count = payload[16].toInt() and 0xFF
        var offset = 17
        val fresh = ArrayList<KadContact>(count)

        for (i in 0 until count) {
            if (offset + CONTACT_SIZE > payload.size) break
            val contact = readContact(payload, offset) ?: break
            offset += CONTACT_SIZE
            if (routing.add(contact)) fresh.add(contact)
        }

        if (fresh.isNotEmpty()) {
            onLog("Kad: +${fresh.size} contatti dalla risposta 0x29 (totale ${routing.size()})")

            // I nuovi nodi vanno salutati, altrimenti non ci mettono nella loro tabella.
            val hello = buildHello(OP_HELLO_REQ)
            fresh.take(3).forEach { sendTracked(hello, it) }
        }

        // La ricerca non finisce qui: si prosegue verso i nodi piu' vicini al target.
        continueLookup(target, routing)
    }

    private fun handleSearchRes(payload: ByteArray, ip: String, sourcePort: Int, senderIdPresent: Boolean) {
        // FIX KAD-1: il formato reale del 0x3B (Kad2) e'
        // <ID mittente 16><chiave cercata 16><count 2><risposte>: la chiave va
        // letta a +16, non a 0 (prima si leggeva l'ID del mittente e OGNI
        // risposta di ricerca veniva scartata). Il vecchio 0x38 non ha l'ID.
        val base = if (senderIdPresent) 16 else 0
        if (payload.size < base + 18) return
        val key = payload.copyOfRange(base, base + 16)
        markNodeAlive(ip, sourcePort) // ha risposto: e' vivo, conta come verificato
        val collector = collectors[key.toHex()] ?: return
        val count = readU16(payload, base + 16)

        var position = base + 18
        for (i in 0 until count) {
            if (position + 18 > payload.size) break
            val answerHash = payload.copyOfRange(position, position + 16)
            position += 16
            val tagCount = readU16(payload, position)
            position += 2

            val tags = readTags(payload, position, tagCount) ?: break
            position = tags.first

            val values = tags.second
            if (values.sourceIp != 0L && values.sourcePort != 0) {
                val sourceIp = ipFromLong(values.sourceIp)
                collector.sources["$sourceIp:${values.sourcePort}"] = KadSourceHit(sourceIp, values.sourcePort)
            }

            val size = if (values.sizeHigh > 0) (values.sizeHigh shl 32) or values.sizeLow else values.sizeLow
            if (values.fileName.isNotBlank() && size > 0) {
                val hashHex = answerHash.toHex()
                collector.files[hashHex] = KadFileHit(
                    hashHex = hashHex,
                    fileName = values.fileName,
                    sizeBytes = size,
                    sources = if (values.sources > 0) values.sources else 1,
                    completeSources = values.completeSources
                )
            }
        }

        collector.answeredBy.add(ip)
    }

    private class TagValues {
        var fileName: String = ""
        var sizeLow: Long = 0
        var sizeHigh: Long = 0
        var sources: Int = 0
        var completeSources: Int = 0
        var sourceIp: Long = 0
        var sourcePort: Int = 0
        var sourceUdpPort: Int = 0
    }

    /** Ritorna (nuova posizione, valori) oppure null se il tag set e' illeggibile. */
    private fun readTags(payload: ByteArray, start: Int, tagCount: Int): Pair<Int, TagValues>? {
        var position = start
        val values = TagValues()

        for (t in 0 until tagCount) {
            if (position >= payload.size) return null

            var type = payload[position].toInt() and 0xFF
            position++
            val shortName = (type and 0x80) != 0
            type = type and 0x7F

            val tagId: Int
            if (shortName) {
                if (position >= payload.size) return null
                tagId = payload[position].toInt() and 0xFF
				position++
            } else {
                if (position + 2 > payload.size) return null
                val nameLength = readU16(payload, position)
                position += 2
                if (nameLength == 1) {
                    if (position >= payload.size) return null
                    tagId = payload[position].toInt() and 0xFF
                    position++
                } else {
                    if (position + nameLength > payload.size) return null
                    position += nameLength
                    continue // tag con nome esteso: non ci serve
                }
            }

            when (type) {
                0x01 -> { // hash
                    if (position + 16 > payload.size) return null
                    position += 16
                }
                0x02 -> { // stringa
                    if (position + 2 > payload.size) return null
                    val length = readU16(payload, position)
                    position += 2
                    if (position + length > payload.size) return null
                    if (tagId == TAG_FILENAME) {
                        values.fileName = String(payload, position, length, Charsets.UTF_8)
                    }
                    position += length
                }
                0x03 -> { // uint32
                    if (position + 4 > payload.size) return null
                    val value = readU32(payload, position)
                    position += 4
                    when (tagId) {
                        TAG_FILESIZE -> values.sizeLow = value
                        TAG_FILESIZE_HI -> values.sizeHigh = value
                        TAG_SOURCES -> values.sources = value.toInt()
                        TAG_COMPLETE_SOURCES -> values.completeSources = value.toInt()
                        TAG_SOURCE_IP -> values.sourceIp = value
                    }
                }
                0x04 -> { // float
                    if (position + 4 > payload.size) return null
                    position += 4
                }
                0x05 -> { // bool
                    if (position + 1 > payload.size) return null
                    position += 1
                }
                0x06 -> { // bool array
                    if (position + 2 > payload.size) return null
                    val length = readU16(payload, position)
                    position += 2 + length
                }
                0x07 -> { // blob
                    if (position + 2 > payload.size) return null
                    val length = readU16(payload, position)
                    position += 2 + length
                }
                0x08 -> { // uint16
                    if (position + 2 > payload.size) return null
                    val value = readU16(payload, position)
                    position += 2
                    when (tagId) {
                        TAG_SOURCE_PORT -> values.sourcePort = value
                        TAG_SOURCE_UPORT -> values.sourceUdpPort = value
                        TAG_FILESIZE -> values.sizeLow = value.toLong()
                        TAG_SOURCES -> values.sources = value
                    }
                }
                0x09 -> { // uint8
                    if (position + 1 > payload.size) return null
                    if (tagId == TAG_SOURCES) values.sources = payload[position].toInt() and 0xFF
                    position += 1
                }
                0x0B -> { // uint64
                    if (position + 8 > payload.size) return null
                    val low = readU32(payload, position)
                    val high = readU32(payload, position + 4)
                    position += 8
                    if (tagId == TAG_FILESIZE) {
                        values.sizeLow = low
                        values.sizeHigh = high
                    }
                }
                in 0x11..0x20 -> { // stringa corta 1..16
                    val length = type - 0x10
                    if (position + length > payload.size) return null
                    if (tagId == TAG_FILENAME) {
                        values.fileName = String(payload, position, length, Charsets.UTF_8)
                    }
                    position += length
                }
                else -> return null
            }
        }

        return position to values
    }

    // ------------------------------------------------------------------ manutenzione

    private suspend fun maintenanceLoop(myGeneration: Int) {
        var tick = 0
        while (running && generation == myGeneration) {
            delay(30_000)
            tick++

            val routing = table ?: continue

            // 0. tabella svuotata: i seed di nodes.dat sono l'unica via di ripartenza
            if (routing.size() == 0) reloadSeeds(routing)

            // 1. chi non ha risposto entro il timeout e' un fallimento; a 3 esce
            sweepTimeouts(routing)

            // 2. keep-alive: HELLO ai contatti che non si sentiscono da troppo tempo
            pingIdleContacts(routing)

            // 3. refresh dei bucket che hanno gia' contatti
            refreshBuckets(routing)

            // 4. lookup su un ID casuale: e' cosi' che la tabella trova nodi nuovi
            if (tick % 5 == 0) randomLookup(routing)

            // 5. ricerche di nodi rimaste appese
            expireLookups()

            // 6. ogni 5 minuti: nuovo bootstrap
            if (routing.size() > 0 && tick % 10 == 0) {
                val request = buildPacket(OP_BOOTSTRAP_REQ, ByteArray(0))
                routing.randomContacts(10).forEach { sendTracked(request, it) }
            }

            // 7. cosa e' arrivato dalla rete negli ultimi 30 s
            if (rxCounts.isNotEmpty() || tick % 10 == 0) logRxCounts()
        }
    }

    // ------------------------------------------------------------------ pacchetti

    private fun buildPacket(opcode: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(2 + payload.size)
        out[0] = PROTOCOL.toByte()
        out[1] = opcode.toByte()
        payload.copyInto(out, 2)
        return out
    }

    private fun buildHello(opcode: Int): ByteArray {
        val payload = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(localId)
            putShort(LOCAL_TCP_PORT.toShort())
            put(KAD_VERSION.toByte())
            put(0.toByte()) // nessun tag
        }.array()
        return buildPacket(opcode, payload)
    }

    private fun readContact(payload: ByteArray, offset: Int): KadContact? {
        if (offset + CONTACT_SIZE > payload.size) return null
        val id = payload.copyOfRange(offset, offset + 16)
        val ip = ipString(payload, offset + 16)
        val udpPort = readU16(payload, offset + 20)
        val tcpPort = readU16(payload, offset + 22)
        val version = payload[offset + 24].toInt() and 0xFF
        if (udpPort <= 0 || ip == "0.0.0.0") return null
        return KadContact(id, ip, udpPort, tcpPort, version)
    }

    private fun send(packet: ByteArray, contact: KadContact) {
        sendTo(packet, contact.ip, contact.udpPort)
    }

    /**
     * Invia una richiesta che si aspetta una risposta: se non arriva entro il
     * timeout, il contatto accumula un fallimento (e dopo MAX_FAILURES esce).
     */
    private data class PendingReq(
	    val ip: String,
	    val udpPort: Int,
	    val deadline: Long
	)
	
	private val pending = ConcurrentHashMap<String, PendingReq>()
	
    private fun sendTracked(packet: ByteArray, contact: KadContact) {
    val key = "${contact.ip}:${contact.udpPort}:${System.nanoTime()}"
	    pending[key] = PendingReq(
	        ip = contact.ip,
	        udpPort = contact.udpPort,
	        deadline = System.currentTimeMillis() + ACK_TIMEOUT_MS
	    )
	    send(packet, contact)
	}

    /** Controlla le richieste scadute, marca i fallimenti e rimuove i nodi morti. */
    private fun sweepTimeouts(routing: KadRoutingTable) {
        // FIX KAD-2 (burn): se negli ultimi 30 s non e' arrivato NESSUN pacchetto
        // (UDP filtrato dal carrier, o Doze ha congelato l'app), le scadenze si
        // rimandano: non si brucia l'intera tabella per un problema nostro.
        if (rxCounts.isEmpty()) {
            val now = System.currentTimeMillis()
            val iterator = pending.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value.deadline <= now) {
                    entry.setValue(entry.value.copy(deadline = now + ACK_TIMEOUT_MS))
                }
            }
            return
        }
	    val now = System.currentTimeMillis()
	    var failed = 0
	
	    val iterator = pending.entries.iterator()
	    while (iterator.hasNext()) {
	        val entry = iterator.next()
	        if (entry.value.deadline > now) continue
	        iterator.remove()
	
	        routing.markFailure(entry.value.ip, entry.value.udpPort)
	        failed++
	    }
	
	    if (failed == 0) return
	
	    val dead = routing.contactsToPurge(MAX_FAILURES)
	    dead.forEach { routing.remove(it.id) }
	
	    onLog(
	        "Kad: $failed richieste senza risposta" +
	            if (dead.isNotEmpty()) ", ${dead.size} nodi rimossi (totale ${routing.size()})" else ""
	    )
	}

    /** HELLO ai contatti che non si fanno sentire da troppo tempo. */
    private fun pingIdleContacts(routing: KadRoutingTable) {
        val now = System.currentTimeMillis()
        val idle = routing.allContacts()
            .filter { now - it.lastSeen > IDLE_PING_MS }
            .sortedBy { it.lastSeen }
            .take(MAX_PINGS_PER_CYCLE)

        if (idle.isEmpty()) return

        val hello = buildHello(OP_HELLO_REQ)
        idle.forEach { sendTracked(hello, it) }
    }

    private fun registerLookup(target: ByteArray, firstHop: List<KadContact>, kind: LookupKind) {
        val lookup = Lookup(target, kind, System.currentTimeMillis())
        firstHop.forEach { lookup.queried.add(it.id.toHex()) }
        lookup.requests = firstHop.size
        lookups[target.toHex()] = lookup
    }

    /**
     * Dopo una 0x29 si prosegue la ricerca: i contatti piu' vicini al target che non
     * sono ancora stati interrogati ricevono una nuova 0x21. Si ferma a
     * MAX_LOOKUP_REQUESTS richieste o quando non ci sono piu' nodi piu' vicini.
     */
    private fun continueLookup(target: ByteArray, routing: KadRoutingTable) {
        val key = target.toHex()
        val lookup = lookups[key] ?: return

        val expired = System.currentTimeMillis() - lookup.startedAt > LOOKUP_TTL_MS
		if (expired || lookup.hops >= MAX_LOOKUP_HOPS || lookup.requests >= MAX_LOOKUP_REQUESTS) {
            lookups.remove(key)
            return
        }

        val next = routing.closestTo(target, LOOKUP_NEXT_HOP * 4)
            .filter { lookup.queried.add(it.id.toHex()) }
            .take(LOOKUP_NEXT_HOP)

        if (next.isEmpty()) {
            lookups.remove(key)
            return
        }

        next.forEach { contact ->
            sendTracked(buildFindNodeRequest(target, contact.id), contact)
            // Per una ricerca il salto non basta: i nodi nuovi devono sapere cosa
            // cercare, altrimenti la camminata non produce risultati.
            // FIX KAD-2: anche qui la richiesta di ricerca NON si traccia.
            when (lookup.kind) {
                LookupKind.KEYWORD -> send(buildSearchKeyRequest(target), contact)
                LookupKind.SOURCE -> send(buildSearchSourceRequest(target), contact)
                LookupKind.NODES -> {}
            }
            lookup.requests++
        }

        lookup.activityAt = System.currentTimeMillis()
        lookup.hops++
        val what = when (lookup.kind) {
            LookupKind.KEYWORD -> "keyword"
            LookupKind.SOURCE -> "fonti"
            LookupKind.NODES -> "nodi"
        }
        onLog("Kad: ricerca $what ${key.take(8)}..., salto a ${next.size} contatti (${lookup.requests} richieste)")
    }

    private fun expireLookups() {
        val now = System.currentTimeMillis()
        val iterator = lookups.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value.startedAt > LOOKUP_TTL_MS) iterator.remove()
        }
    }

    private fun sendTo(packet: ByteArray, ip: String, port: Int) {
        val sock = socket ?: return
        try {
            val address = InetAddress.getByName(ip)
            sock.send(DatagramPacket(packet, packet.size, address, port))
        } catch (_: Exception) {
        }
    }

    private fun inflate(data: ByteArray, offset: Int, length: Int): ByteArray? {
        return try {
            InflaterInputStream(ByteArrayInputStream(data, offset, length)).use { it.readBytes() }
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ util

    private fun loadOrCreateId(): ByteArray {
        val file = File(configDir, "kad_id.bin")
        try {
            if (file.exists() && file.length() == 16L) {
                val existing = file.readBytes()
                if (existing.size == 16) return existing
            }
        } catch (_: Exception) {
        }

        val fresh = ByteArray(16)
        SecureRandom().nextBytes(fresh)
        try {
            configDir.mkdirs()
            file.writeBytes(fresh)
        } catch (_: Exception) {
        }
        return fresh
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int {
        if (offset + 2 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long {
        if (offset + 4 > bytes.size) return 0L
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int = readU32(bytes, offset).toInt()

    private fun ipString(bytes: ByteArray, offset: Int): String {
        if (offset + 4 > bytes.size) return "0.0.0.0"
        return "${bytes[offset].toInt() and 0xFF}." +
            "${bytes[offset + 1].toInt() and 0xFF}." +
            "${bytes[offset + 2].toInt() and 0xFF}." +
            "${bytes[offset + 3].toInt() and 0xFF}"
    }

    /**
     * TAG_SOURCE_IP e' un uint32 eD2K: serializzato little-endian come ogni altro
     * intero del protocollo, quindi letto con readU32 il primo ottetto e' il byte
     * meno significativo del valore. La stessa convenzione vale per gli IP dei
     * contatti in nodes.dat e nelle risposte 0x29, che leggiamo gia' cosi'.
     */
    private fun ipFromLong(value: Long): String =
        "${value and 0xFF}.${(value ushr 8) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 24) and 0xFF}"
}

internal fun ByteArray.toHex(): String {
    val out = StringBuilder(size * 2)
    for (byte in this) {
        val value = byte.toInt() and 0xFF
        if (value < 0x10) out.append('0')
        out.append(value.toString(16))
    }
    return out.toString().uppercase()
}
