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
    // quando risponde da una porta esterna diversa (NAT/CGNAT, come fa eMule).
    var udpPort: Int,
    val tcpPort: Int,
    val version: Int,
    var lastSeen: Long = System.currentTimeMillis(),
    var failures: Int = 0,
    /**
     * FIX KAD-8: un contatto e' "verificato" quando ci ha RISPOSTO almeno una
     * volta. Prima la verifica viveva solo nella mappa delle richieste pendenti
     * e nell'insieme aliveNodes: il conteggio restava attaccato a ip:porta anche
     * dopo che il contatto usciva dalla tabella, mentre i nodi vivi appresi dal
     * bootstrap non venivano mai contati. Ora e' una proprieta' del contatto:
     * chi esce dalla tabella porta via la sua verifica con se'.
     */
    var verified: Boolean = false,
    /** FIX KAD-11: quando e' stato pingato l'ultima volta dal probe dei non verificati. */
    var lastProbed: Long = 0L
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

    fun closestTo(target: ByteArray, count: Int, verifiedFirst: Boolean = false): List<KadContact> {
        val snapshot = synchronized(lock) { buckets.flatMap { it.toList() } }
        if (!verifiedFirst) {
            return snapshot.sortedWith { left, right -> compareXorDistance(left.id, right.id, target) }
                .take(count)
        }
        // FIX KAD-12: i nodi di nodes.dat pubblici sono quasi tutti morti: un
        // lookup "XOR-puro" finisce quasi sempre su di loro e non produce nulla.
        // Prima si interrogano i contatti VERIFICATI piu' vicini al target, poi
        // si completa con i non verificati. Con la tabella che si riempie di nodi
        // vivi il comportamento converge verso il lookup XOR corretto.
        val (verified, unknown) = snapshot.partition { it.verified }
        val byDistance = { list: List<KadContact> ->
            list.sortedWith { left, right -> compareXorDistance(left.id, right.id, target) }
        }
        val v = byDistance(verified)
        if (v.size >= count) return v.take(count)
        return (v + byDistance(unknown).take(count - v.size)).take(count)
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

    /** FIX KAD-8: quanti contatti hanno risposto almeno una volta. */
    fun verifiedCount(): Int = synchronized(lock) { buckets.sumOf { bucket -> bucket.count { it.verified } } }

    /**
     * FIX KAD-11: i contatti mai verificati che non vengono pingati da piu'
     * tempo, da usare nel probe HELLO del ciclo di manutenzione. Seleziona e
     * marca il ping nello stesso blocco sincronizzato.
     */
    fun probeCandidates(count: Int, retryAfterMs: Long, now: Long): List<KadContact> {
        val picked = ArrayList<KadContact>(count)
        synchronized(lock) {
            val candidates = buckets.flatMap { it.toList() }
                .filter { !it.verified && now - it.lastProbed >= retryAfterMs }
                .sortedBy { it.lastProbed }
            for (contact in candidates) {
                if (picked.size >= count) break
                contact.lastProbed = now
                picked.add(contact)
            }
        }
        return picked
    }

    /**
     * Il nodo ha risposto da questo indirizzo: e' vivo, i fallimenti si azzerano
     * e resta marcato verificato fino a quando non esce dalla tabella.
     * FIX KAD-2: prima si matchava ip E porta; dietro NAT/CGNAT la risposta
     * arriva da una porta esterna diversa, quindi il nodo vivo non veniva mai
     * riconosciuto e continuava ad accumulare fallimenti. Ora si matcha prima
     * ip+porta e poi, se serve, la sola IP, aggiornando la porta del contatto
     * (e' quello che fa eMule: la porta UDP puo' cambiare).
     */
    fun markAlive(ip: String, udpPort: Int) {
        synchronized(lock) {
            for (bucket in buckets) {
                val contact = bucket.firstOrNull { it.ip == ip && it.udpPort == udpPort }
                    ?: bucket.firstOrNull { it.ip == ip }
                    ?: continue
                contact.lastSeen = System.currentTimeMillis()
                contact.failures = 0
                contact.verified = true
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
 *
 * Tutti i formati qui sotto sono stati verificati sul sorgente ufficiale eMule
 * 0.50a (kademlia/net/KademliaUDPListener.cpp, opcodes.h):
 *  - 0x01 BOOTSTRAP_REQ: payload vuoto
 *  - 0x09 BOOTSTRAP_RES: <ID 16><TCP 2><ver 1><count 2>{contatto 25}
 *  - 0x11/0x19 HELLO REQ/RES: <ID 16><TCP 2><ver 1><tag 1><tag...>
 *    tag 0xFC (u16) = porta UDP interna, tag 0xF2 (u8) = opzioni varie
 *    (bit 0 = firewalled UDP: eMule NON mette quei nodi in tabella)
 *  - 0x21 REQ: <contatti richiesti (11)><target 16><ID destinatario 16>
 *  - 0x29 RES: <target 16><count 1>{contatto 25}
 *  - 0x33 SEARCH_KEY_REQ: <hash keyword 16><posizione 2>
 *  - 0x34 SEARCH_SOURCE_REQ: <hash file 16><posizione 2><dimensione 8>
 *  - 0x3B SEARCH_RES: <ID mittente 16><chiave 16><count 2>{risposte}
 *  - 0x50/0x53 FIREWALLED(2)_REQ: <TCP 2>[<userhash 16><opzioni 1>]
 *    -> si risponde 0x58 FIREWALLED_RES con l'IP DEL RICHIEDENTE (4 byte):
 *    e' il modo in cui un client scopre il proprio IP esterno
 *  - 0x60 PING: vuoto -> si risponde 0x61 PONG con la porta UDP di provenienza
 *    del PING (2 byte): e' il modo in cui un client scopre la propria porta esterna
 *
 * Nota sulle "UDP verify key": esistono SOLO nei pacchetti offuscati (RC4);
 * i pacchetti 0xE4 in chiaro sono accettati da tutti, l'unico filtro e'
 * anti-flood (bootstrap 2/min, HELLO 3/min, REQ 10/min per IP), che questo
 * client rispetta.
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
        private const val OP_HELLO_RES_OLD = 0x18
        private const val OP_HELLO_RES_ACK = 0x22
        private const val OP_REQ = 0x21
        private const val OP_RES = 0x29
        private const val OP_SEARCH_KEY_REQ = 0x33
        private const val OP_SEARCH_SOURCE_REQ = 0x34
        private const val OP_SEARCH_RES = 0x3B
        private const val OP_SEARCH_RES_OLD = 0x38
        private const val OP_FIREWALLED_REQ = 0x50
        private const val OP_FIREWALLED2_REQ = 0x53
        private const val OP_FIREWALLED_RES = 0x58
        private const val OP_PING = 0x60
        private const val OP_PONG = 0x61

        /** eMule 0.50a = Kad versione 9 (opcodes.h: KADEMLIA_VERSION 0x09). */
        private const val KAD_VERSION = 0x09
        private const val CONTACT_SIZE = 25
        private const val MIN_CONTACTS_CONNECTED = 5

        /**
         * Primo byte di una KADEMLIA2_REQ = quanti contatti si chiedono,
         * mascherato & 0x1F dal ricevente (max 31). eMule usa 11 (KADEMLIA_FIND_NODE,
         * "lookup completo") per i propri random lookup: e' il valore giusto.
         */
        private const val KADEMLIA_FIND_NODE = 11

        /** Un bucket non aggiornato da 10 minuti viene rinfrescato. */
        private const val BUCKET_REFRESH_INTERVAL_MS = 20 * 60 * 1000L

        /** Bucket rinfrescati per ciclo di manutenzione (30 s): limita il traffico. */
        private const val BUCKETS_PER_CYCLE = 4

        /** Nodi a cui si chiede il refresh di un singolo bucket. */
        private const val REQUESTS_PER_BUCKET = 3

        /** Nessuna risposta entro questo tempo = richiesta fallita. */
        private const val ACK_TIMEOUT_MS = 25_000L

        /**
         * FIX KAD-11: dopo 4 richieste senza risposta il contatto esce dalla
         * tabella. Era 10: a 30 s per ciclo significava tenere in tabella nodi
         * morti per mezz'ora, e i lookup continuavano a spenderci richieste.
         */
        private const val MAX_FAILURES = 4

        /** Un contatto verificato non risentito da 15 minuti va ri-salutato. */
        private const val IDLE_PING_MS = 15 * 60 * 1000L
        private const val MAX_PINGS_PER_CYCLE = 5

        /** FIX KAD-11: HELLO di prova ai contatti non verificati, per ciclo (30 s). */
        private const val PROBE_PER_CYCLE = 12

        /** FIX KAD-11: un contatto non verificato non viene ripingato prima di 3 minuti. */
        private const val PROBE_RETRY_MS = 3 * 60 * 1000L

        /** FIX KAD-7: riprova il ping seed alla stessa porta UDP al piu' ogni 10 minuti. */
        private const val PEER_SEED_RETRY_MS = 10 * 60 * 1000L

        /** FIX KAD-14: contatti verificati salvati/ripristinati fra le sessioni. */
        private const val LEARNED_FILE = "kad_contacts.dat"
        private const val LEARNED_CONTACTS_MAX = 200

        /** FIX KAD-16: un nodo vivo senza ID resta "vivo" per 10 minuti dall'ultima risposta. */
        private const val ANON_ALIVE_TTL_MS = 10 * 60 * 1000L

        /** FIX KAD-16: retry dell'HELLO di promozione verso un anonimo che continua a rispondere. */
        private const val ANON_HELLO_RETRY_MS = 2 * 60 * 1000L

        /** Se la tabella si svuota, i seed si ricaricano al piu' ogni 5 minuti. */
        private const val SEED_RELOAD_INTERVAL_MS = 5 * 60 * 1000L

        /** Nodi interrogati al primo salto di una ricerca. */
        private const val FIRST_HOP = 8

        /** Primo salto piu' due successivi: poi la ricerca a catena si chiude. */
        private const val MAX_LOOKUP_HOPS = 3

        /** Tetto di sicurezza sul numero totale di 0x21 per ricerca. */
        private const val MAX_LOOKUP_REQUESTS = 16
        private const val LOOKUP_TTL_MS = 20_000L
        private const val LOOKUP_NEXT_HOP = 3

        /**
         * FIX KAD-START (emulebb, ed2k_sources.rs): rilanci della 0x34 quando la
         * risposta e' ancora vuota (emulebb: retry 500ms, quiet 750ms, cap 64).
         */
        private const val KAD_SOURCE_RESENDS = 3

        private const val TAG_FILENAME = 0x01
        private const val TAG_FILESIZE = 0x02
        private const val TAG_SOURCES = 0x15
        private const val TAG_COMPLETE_SOURCES = 0x30
        private const val TAG_FILESIZE_HI = 0x3A
        private const val TAG_SOURCE_UPORT = 0xFC
        private const val TAG_SOURCE_PORT = 0xFD
        private const val TAG_SOURCE_IP = 0xFE
        private const val TAG_KADMISCOPTIONS = 0xF2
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

    /** FIX KAD-14: ultimo istante in cui si e' ricaricato nodes.dat a tabella vuota. */
    private var lastSeedReload = 0L

    /** L'ultimo IP esterno che la rete ci ha riferito (0x58): serve solo per il log. */
    private var lastExternalIpSeen: String? = null

    var localId: ByteArray = ByteArray(16)
        private set

    /**
     * Richieste in attesa di risposta. FIX KAD-8: una sola voce PER IP: quando
     * arriva QUALUNQUE pacchetto valido da quell'IP la voce si chiude e il
     * contatto viene marcato verificato (prima il match richiedeva ip+porta e
     * solo i pacchetti "aspettati", quindi un nodo vivo che rispondeva da una
     * porta leggermente diversa restava "non verificato" per sempre).
     */
    private class PendingReq(val udpPort: Int, val deadline: Long)

    private val pending = ConcurrentHashMap<String, PendingReq>()

    /** Ricerche di nodi in corso, per chiave (target in esadecimale). */
    private val lookups = ConcurrentHashMap<String, Lookup>()

    /** Pacchetti ricevuti per opcode: dice cosa risponde davvero la rete. */
    private val rxCounts = ConcurrentHashMap<Int, Int>()

    /** Cosa chiedere ai nodi di un salto: solo nodi, oppure anche una ricerca. */
    private enum class LookupKind { NODES, KEYWORD, SOURCE }

    /** Stato di una ricerca a catena: chi ho gia' interrogato, quante richieste. */
    private class Lookup(
        val target: ByteArray,
        val kind: LookupKind,
        val startedAt: Long,
        /** Per le ricerche fonti: la dimensione del file (serve nella 0x34). */
        val fileSize: Long = 0L
    ) {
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

    /** FIX KAD-16: i vivi senza ID contano come verificati (un nodo che risponde > dieci seed muti). */
    fun verifiedCount(): Int = (table?.verifiedCount() ?: 0) + aliveAnon.size

    fun isConnected(): Boolean = verifiedCount() >= MIN_CONTACTS_CONNECTED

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
     * Avvia il nodo: socket UDP (FIX KAD-15: sulla porta configurata), ID
     * persistente, contatti imparati dalla sessione precedente (FIX KAD-14),
     * seed da nodes.dat e ondata iniziale di HELLO + bootstrap.
     * Ritorna il numero di nodi seed caricati da nodes.dat.
     */
    fun start(nodesDat: File?): Int {
        stop()

        localId = loadOrCreateId()
        val routing = KadRoutingTable(localId)
        table = routing

        // FIX KAD-14: prima i contatti imparati (vivi quando l'app e' stata
        // chiusa), poi nodes.dat a integrare. Ripartire solo dai seed pubblici
        // significava ricominciare ogni volta da 170 nodi quasi tutti morti.
        val learned = loadLearnedContacts(routing)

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
        if (learned > 0) {
            onLog("Kad: $learned contatti ripristinati dalla sessione precedente")
        }

        val sock = try {
            DatagramSocket(Ed2kNetConfig.udpPort)
        } catch (_: Exception) {
            onLog("Kad: porta UDP ${Ed2kNetConfig.udpPort} non disponibile, uso una porta casuale")
            DatagramSocket()
        }
        sock.soTimeout = 500
        socket = sock
        running = true
        val myGeneration = ++generation

        receiveJob = scope.launch { receiveLoop(sock, myGeneration) }

        // Ondata iniziale: HELLO ai contatti piu' recenti (imparati), BOOTSTRAP
        //_REQ agli altri. Entrambe tracciate: la risposta verificara' il contatto,
        // il silenzio accumulera' il fallimento che prima o poi lo purga.
        val ordered = routing.allContacts().sortedByDescending { it.lastSeen }
        val helloWave = ordered.take(15)
        val bootWave = ordered.drop(15).take(25)
        val hello = buildHello(OP_HELLO_REQ)
        helloWave.forEach { sendTracked(hello, it) }
        val bootstrap = buildPacket(OP_BOOTSTRAP_REQ, ByteArray(0))
        bootWave.forEach { sendTracked(bootstrap, it) }

        maintenanceJob = scope.launch { maintenanceLoop(myGeneration) }

        onLog(
            "Kad: avvio su porta UDP ${sock.localPort} — HELLO a ${helloWave.size} contatti, " +
                "bootstrap a ${bootWave.size} nodi (ID ${localId.toHex().take(8)}...)"
        )
        return seedCount
    }

    /**
     * FIX KAD-15: riavvia il nodo (stesso ID, stessi contatti imparati) dopo un
     * cambio di porta UDP: il socket va ribindato sulla nuova porta.
     */
    fun restart(): Int {
        val nodesFile = File(configDir, "nodes.dat").takeIf { it.exists() && it.length() > 0L }
        return start(nodesFile)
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
        // FIX KAD-14/16: contatti verificati E vivi senza ID si ritrovano al
        // prossimo avvio (saveLearnedContacts li scrive entrambi).
        saveLearnedContacts()
        table = null
        collectors.clear()
        pending.clear()
        lookups.clear()
        peerSeedTried.clear()
        rxCounts.clear()
        aliveAnon.clear()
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
            // FIX KAD-12: primo salto sui contatti VERIFICATI piu' vicini:
            // interrogare i nodi morti di nodes.dat non ha mai prodotto nulla.
            // FIX KAD-16: anche i nodi vivi SENZA ID partecipano al primo salto:
            // sono gli unici che hanno dimostrato di rispondere.
            val nodes = (table?.closestTo(key, FIRST_HOP, verifiedFirst = true) ?: return emptyList()) +
                anonAliveContacts().take(2)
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

    /**
     * Ricerca delle fonti di un file (hash MD4 a 16 byte).
     * FIX: la 0x34 richiede anche la dimensione del file (eMule la legge SEMPRE,
     * quindi un pacchetto senza quel campo veniva scartato in silenzio).
     *
     * FIX KAD-START (emulebb, ed2k_sources.rs::collect_kad_ed2k_sources): la 0x34
     * viene RILANCIATA mentre si aspetta (retry 500ms, quiet 750ms): una fonte
     * pubblicata su KAD col delay NON compare nella prima risposta, e senza
     * rilanci la prima ondata vuota veniva letta come "file senza fonti" per
     * poi dormire 90 secondi. Qui: fino a 3 rilanci mentre la risposta e'
     * ancora vuota, poi si torna al chiamante.
     */
    suspend fun searchSources(fileHash: ByteArray, fileSize: Long, timeoutMs: Long = 8_000): List<KadSourceHit> {
        if (fileHash.size != 16) return emptyList()
        val collector = SearchCollector(fileHash)
        val mapKey = fileHash.toHex()
        collectors[mapKey] = collector

        try {
            val nodes = (table?.closestTo(fileHash, FIRST_HOP, verifiedFirst = true) ?: return emptyList()) +
                anonAliveContacts().take(2)
            if (nodes.isEmpty()) return emptyList()

            registerLookup(fileHash, nodes, LookupKind.SOURCE, fileSize)

            val request = buildSearchSourceRequest(fileHash, fileSize)
            for (node in nodes) {
                sendTracked(buildFindNodeRequest(fileHash, node.id), node)
                // FIX KAD-2: silenzio = nessuna fonte indicizzata, non un nodo morto
                send(request, node)
            }

            // FIX KAD-START: ondate interne. waitForAnswers esce gia' in anticipo
            // quando tutti hanno risposto e non arriva nulla per 2s: quel caso
            // qui si traduce in un nuovo invio della 0x34 (non in "file senza fonti").
            val deadline = System.currentTimeMillis() + timeoutMs
            var resends = 0
            while (System.currentTimeMillis() < deadline) {
                waitForAnswers(collector, nodes.size, 2_000L, mapKey)
                if (collector.sources.isNotEmpty()) break
                if (++resends >= KAD_SOURCE_RESENDS) break
                for (node in nodes) send(request, node)
            }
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

    /**
     * FIX KAD-16: i nodi vivi senza ID (peer seed del download, risponditori
     * layout A) partecipano alle ricerche finche' non rispondono a un HELLO
     * con il loro ID (promozione a contatto pieno). Un nodo VIVO e' interroga-
     * bile per keyword/fonti anche senza essere nel nostro spazio XOR: gli si
     * spara una 0x21/0x33/0x34 e la risposta (se hanno i dati) e' identica.
     */
    private fun anonAliveContacts(): List<KadContact> {
        val now = System.currentTimeMillis()
        return aliveAnon.entries
            .filter { now - it.value < ANON_ALIVE_TTL_MS }
            .mapNotNull { entry ->
                val (ip, port) = entry.key.split(":").let {
                    it.getOrNull(0) to it.getOrNull(1)?.toIntOrNull()
                }
                if (ip == null || port == null) return@mapNotNull null
                KadContact(ByteArray(16), ip, port, 0, 9)
            }
    }

    // ------------------------------------------------------------------ ricezione

    private suspend fun receiveLoop(sock: DatagramSocket, myGeneration: Int) {
        val buffer = ByteArray(16384)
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

        // FIX KAD-8: qualsiasi pacchetto valido chiude le richieste pendenti
        // verso quell'IP (una risposta e' una risposta, qualunque opcode sia).
        pending.remove(ip)

        when (opcode) {
            OP_BOOTSTRAP_RES -> handleBootstrapRes(payload, ip, sourcePort)
            OP_HELLO_RES -> handleHelloRes(payload, ip, sourcePort, kad1 = false)
            OP_HELLO_RES_OLD -> handleHelloRes(payload, ip, sourcePort, kad1 = true)
            OP_HELLO_REQ -> handleHelloReq(payload, ip, sourcePort)
            OP_HELLO_RES_ACK -> {
                // 0x22: conferma dell'handshake a tre (arriva solo da peer
                // offuscati): il mittente e' raggiungibile, e' comunque gia'
                // marcato vivo qui sotto.
            }
            OP_REQ -> handleFindNodeRequest(payload, ip, sourcePort)
            OP_RES -> handleNodesRes(payload, ip, sourcePort)
            OP_SEARCH_RES -> handleSearchRes(payload, ip, sourcePort, true)
            OP_SEARCH_RES_OLD -> handleSearchRes(payload, ip, sourcePort, false)
            OP_FIREWALLED_REQ -> handleFirewalledReq(ip, sourcePort)
            OP_FIREWALLED2_REQ -> handleFirewalledReq(ip, sourcePort)
            OP_FIREWALLED_RES -> handleFirewalledRes(payload, ip)
            OP_PING -> handlePing(ip, sourcePort)
            OP_PONG -> {
                // 0x61: risposta al nostro PING (o al loro controllo porta):
                // il mittente e' vivo, marcato qui sotto.
            }
            else -> {
                // opcodes non gestiti (publish, findbuddy, callback, 0x62...):
                // il mittente e' comunque un nodo vivo.
            }
        }

        // FIX KAD-8: QUALUNQUE pacchetto valido prova che il mittente e' vivo.
        // Se e' un contatto noto viene marcato verificato (failures = 0);
        // se NON lo e' (peer seed del download, risponditore layout A) viene
        // comunque catturato: FIX KAD-16.
        markNodeAlive(ip, sourcePort)
        markAnonAlive(ip, sourcePort)
    }

    /** Una risposta da questo nodo prova che e' vivo: lo marca nella tabella. */
    private fun markNodeAlive(ip: String, udpPort: Int) {
        table?.markAlive(ip, udpPort)
    }

    /**
     * FIX KAD-16: un nodo HA risposto ma non e' un contatto della tabella (il
     * caso tipico: il peer seed del download che risponde 0x09, o il risponditore
     * layout A senza ID). Prima qui finiva nel nulla: markAlive non trovava nulla
     * e il "nodo vivo" piu' importante della sessione non veniva contato MAI
     * (0/82 verificati per sempre). Ora:
     *  - lo si conta subito tra i vivi (aliveAnon);
     *  - lo si saluta subito (HELLO_REQ): la risposta 0x19 porta il suo ID e lo
     *    promuove a contatto pieno della tabella;
     *  - viene interrogato dai lookup finche' resta anonimo (un nodo che risponde
     *    vale piu' di dieci seed mai sentiti);
     *  - a fine sessione entra in kad_contacts.dat (ip/porta, ID zero) e si
     *    ritrova vivo al prossimo avvio.
     */
    private fun markAnonAlive(ip: String, udpPort: Int) {
        val routing = table ?: return
        if (udpPort !in 1..65535) return
        val key = "$ip:$udpPort"
        val known = routing.allContacts().any { it.ip == ip }
        if (known) return // in tabella: se ne occupa markAlive
        val now = System.currentTimeMillis()
        val previous = aliveAnon.put(key, now)
        if (previous == null) {
            onLog("Kad: nodo vivo senza ID: $key (HELLO per scoprirne l'ID)")
            sendTo(buildHello(OP_HELLO_REQ), ip, udpPort)
        } else if (now - previous > ANON_HELLO_RETRY_MS) {
            // risponde da un po' ma non si e' ancora promosso (l'HELLO si e'
            // perso o e' rimasto senza risposta): ritenta ogni 2 minuti.
            sendTo(buildHello(OP_HELLO_REQ), ip, udpPort)
        }
    }

    /** FIX KAD-16: "ip:porta" -> ultimo istante di risposta di un nodo vivo senza ID. */
    private val aliveAnon = java.util.concurrent.ConcurrentHashMap<String, Long>()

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

        val responder = if (responderId != null) {
            KadContact(responderId, ip, sourcePort, responderTcp, responderVersion)
        } else {
            // layout senza ID del risponditore: glielo chiediamo con un HELLO
            null
        }

        var added = 0
        val fresh = ArrayList<KadContact>()
        var offset = headerSize
        for (i in 0 until count) {
            if (offset + CONTACT_SIZE > payload.size) break
            val contact = readContact(payload, offset) ?: break
            offset += CONTACT_SIZE
            if (routing.add(contact)) {
                added++
                fresh.add(contact)
            }
        }

        if (added > 0) {
            onLog("Kad: +$added contatti dal bootstrap (totale ${routing.size()})")
        } else {
            onLog("Kad: bootstrap da $ip:$sourcePort senza nuovi contatti (totale ${routing.size()})")
        }

        // FIX KAD-10 (snowball): si salutano subito il RISPONDITORE (cosi' ci
        // mette nella sua tabella) e i contatti FRESCI che ci ha appena dato —
        // sono i vicini di un nodo vivo, molto piu' probabili vivi dei seed di
        // nodes.dat. Prima si salutavano 5 contatti A CASO, quasi tutti morti,
        // e la tabella non si "congelava" mai sui nodi vivi.
        val hello = buildHello(OP_HELLO_REQ)
        if (responder != null) {
            routing.add(responder)
            sendTracked(hello, responder)
        } else {
            sendTo(hello, ip, sourcePort)
        }
        fresh.take(5).forEach { sendTracked(hello, it) }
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

    private fun buildSearchKeyRequest(keywordHash: ByteArray): ByteArray {
        val payload = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(keywordHash)
            putShort(0.toShort()) // start position, bit alto = espressione di ricerca assente
        }.array()
        return buildPacket(OP_SEARCH_KEY_REQ, payload)
    }

    /**
     * <hash 16><start position 2><dimensione 8>: la dimensione serve, eMule la
     * legge sempre (Search.cpp riga 566) e senza quel campo la richiesta viene
     * scartata dal parser.
     */
    private fun buildSearchSourceRequest(fileHash: ByteArray, fileSize: Long): ByteArray {
        val payload = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(fileHash)
            putShort(0.toShort())
            putLong(fileSize)
        }.array()
        return buildPacket(OP_SEARCH_SOURCE_REQ, payload)
    }

    private fun buildFindNodeRequest(target: ByteArray, receiverId: ByteArray): ByteArray {
        val payload = ByteBuffer.allocate(33).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(KADEMLIA_FIND_NODE.toByte()) // 11 = lookup completo (KADEMLIA_FIND_NODE)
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
            // cade in quel prefisso. La tabella cresce con randomLookup(), che
            // interroga l'intero spazio degli ID.
            val inside = routing.bucketContacts(index)
            if (inside.isEmpty()) {
                bucketRefreshedAt[index] = now
                continue
            }

            val target = routing.randomIdInBucket(index, refreshRandom) ?: continue
            // FIX KAD-12: se il bucket ha contatti verificati si chiede a quelli
            val contacts = inside.filter { it.verified }.ifEmpty { inside }.take(REQUESTS_PER_BUCKET)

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
        // FIX KAD-16: anche i vivi anonimi vengono interrogati: sono nodi che
        // rispondono, e ogni loro 0x29 puo' contenere contatti veri.
        val contacts = (routing.closestTo(target, REQUESTS_PER_BUCKET, verifiedFirst = true) +
            anonAliveContacts().take(1)).take(REQUESTS_PER_BUCKET)
        if (contacts.isEmpty()) return
        contacts.forEach { sendTracked(buildFindNodeRequest(target, it.id), contact = it) }
        registerLookup(target, contacts.filter { it.id.any { b -> b != 0.toByte() } }, LookupKind.NODES)
        onLog("Kad: lookup su ID casuale, ${contacts.size} richieste 0x21")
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

    /**
     * KADEMLIA2_HELLO_RES (0x19, o 0x18 del vecchio Kad1):
     * <ID 16><TCP 2><versione 1><tagcount 1><tag...>.
     * I tag che contano: 0xFC = porta UDP interna, 0xF2 = opzioni (bit 0 =
     * firewalled UDP: eMule non mette quei nodi in tabella, e cosi' facciamo).
     */
    private fun handleHelloRes(payload: ByteArray, ip: String, sourcePort: Int, kad1: Boolean) {
        if (payload.size < 18) return
        val id = payload.copyOfRange(0, 16)
        val tcpPort = readU16(payload, 16)

        if (kad1) {
            // 0x18 (pre-0.47a): ID + porta TCP + vecchi tag, niente campo versione
            table?.add(KadContact(id, ip, sourcePort, tcpPort, 2))
            promoteAnon(ip, sourcePort)
            return
        }
        if (payload.size < 20) return
        val version = payload[18].toInt() and 0xFF
        val tagCount = payload[19].toInt() and 0xFF
        val tags = if (tagCount > 0) readTags(payload, 20, tagCount)?.second else null

        // firewalled-UDP: non raggiungibile, non va in tabella (come eMule)
        if (tags != null && (tags.miscOptions and 0x01) != 0) return

        val udpPort = tags?.sourceUdpPort?.takeIf { it in 1..65535 } ?: sourcePort
        // FIX KAD-16: il nodo era nella mappa dei vivi senza ID (peer seed,
        // risponditore layout A): la sua risposta HELLO lo promuove a contatto
        // pieno e lo toglie dagli anonimi.
        promoteAnon(ip, sourcePort)
        table?.add(KadContact(id, ip, udpPort, tcpPort, version))
    }

    /** FIX KAD-16: l'anonimo ha risposto all'HELLO: entra in tabella con l'ID appena appreso. */
    private fun promoteAnon(ip: String, udpPort: Int) {
        aliveAnon.remove("$ip:$udpPort")
    }

    /**
     * KADEMLIA2_HELLO_REQ (0x11) ricevuto: si aggiunge il mittente (e' vivo e
     * ci sta parlando) e si risponde con i nostri dati (0x19), cosi' lui mette
     * noi nella SUA tabella. Prima si rispondeva buttando via l'ID del mittente.
     */
    private fun handleHelloReq(payload: ByteArray, ip: String, sourcePort: Int) {
        if (payload.size < 20) return
        val id = payload.copyOfRange(0, 16)
        val tcpPort = readU16(payload, 16)
        val version = payload[18].toInt() and 0xFF
        val tagCount = payload[19].toInt() and 0xFF
        val tags = if (tagCount > 0) readTags(payload, 20, tagCount)?.second else null

        if (tags == null || (tags.miscOptions and 0x01) == 0) {
            val udpPort = tags?.sourceUdpPort?.takeIf { it in 1..65535 } ?: sourcePort
            table?.add(KadContact(id, ip, udpPort, tcpPort, version))
        }
        sendTo(buildHello(OP_HELLO_RES), ip, sourcePort)
    }

    /**
     * 0x50/0x53 FIREWALLED(2)_REQ: un nodo ci chiede il controllo firewall.
     * eMule risponde 0x58 FIREWALLED_RES con l'IP DEL RICHIEDENTE (4 byte):
     * e' cosi' che un client scopre il proprio IP esterno. Non rispondere fa
     * si' che ci consideri morti e ci tolga dalla tabella.
     */
    private fun handleFirewalledReq(ip: String, sourcePort: Int) {
        sendTo(buildPacket(OP_FIREWALLED_RES, ipBytes(ip)), ip, sourcePort)
    }

    /** 0x58 ricevuto: contiene il NOSTRO IP esterno visto dal nodo. Utile nei log. */
    private fun handleFirewalledRes(payload: ByteArray, fromIp: String) {
        if (payload.size < 4) return
        val external = ipString(payload, 0)
        if (external != lastExternalIpSeen) {
            lastExternalIpSeen = external
            onLog("Kad: il nodo $fromIp ci vede dall'IP esterno $external")
        }
    }

    /**
     * 0x60 PING: eMule lo usa per scoprire la propria porta UDP esterna, e la
     * risposta (0x61) contiene la porta DA CUI il PING e' partito (2 byte LE).
     * Rispondere con payload vuoto era sbagliato: nessuno ci avrebbe capito nulla.
     */
    private fun handlePing(ip: String, sourcePort: Int) {
        val payload = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(sourcePort.toShort()).array()
        sendTo(buildPacket(OP_PONG, payload), ip, sourcePort)
    }

    private fun handleNodesRes(payload: ByteArray, ip: String, sourcePort: Int) {
        val routing = table ?: return

        // <target 16><count 1><contatti 25>*, come KADEMLIA2_RES in opcodes.h.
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

            // FIX KAD-10: i nuovi nodi vanno salutati SUBITO (sono i vicini di un
            // nodo vivo, non seed a caso): cosi' ci mettono nella loro tabella e
            // la loro eventuale risposta li verifica.
            val hello = buildHello(OP_HELLO_REQ)
            fresh.take(5).forEach { sendTracked(hello, it) }
        }
        
        // La ricerca non finisce qui: si prosegue la verso i nodi piu' vicini al target.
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
        /** FIX KAD-13: tag 0xF2 degli HELLO (bit 0 = firewalled UDP). */
        var miscOptions: Int = 0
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
                    val value = payload[position].toInt() and 0xFF
                    position += 1
                    if (tagId == TAG_SOURCES) values.sources = value
                    if (tagId == TAG_KADMISCOPTIONS) values.miscOptions = value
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

            // 0. tabella svuotata: i seed sono l'unica via di ripartenza
            if (routing.size() == 0) maybeReloadSeeds(routing)

            // 1. chi non ha risposto entro il timeout e' un fallimento
            sweepTimeouts(routing)

            // 2. FIX KAD-11: probe HELLO dei contatti NON verificati. E' il cuore
            //    del ripopolamento: i seed di nodes.dat sono quasi tutti morti e
            //    solo un HELLO diretto scopre chi e' vivo (la risposta 0x19 lo
            //    verifica e ci fa entrare nella tabella dell'altro nodo).
            probeUnknownContacts(routing)

            // 3. keep-alive: HELLO ai contatti VERIFICATI che non si fanno sentire
            //    da troppo (altrimenti ci dimenticano e ci tolgono dalla tabella)
            pingIdleVerifiedContacts(routing)

            // 4. refresh dei bucket che hanno gia' contatti (solo se c'e' vita)
            if (routing.verifiedCount() > 0) refreshBuckets(routing)

            // 5. lookup su un ID casuale: e' cosi' che la tabella trova nodi nuovi
            if (tick % 5 == 0 && routing.verifiedCount() >= 3) randomLookup(routing)

            // 5b. FIX KAD-17: i vivi anonimi vanno tenuti caldi e maturati:
            //     bootstrap di keep-alive (risposta = ancora vivo) e i loro ID
            //     si scoprono con l'HELLO già mandato alla prima risposta.
            keepAliveAnon()

            // 6. ricerche di nodi rimaste appese
            expireLookups()

            // 7. ogni 5 minuti: nuovo bootstrap SOLO se i verificati scarseggiano
            if (routing.verifiedCount() < MIN_CONTACTS_CONNECTED * 3 && tick % 10 == 0) {
                val request = buildPacket(OP_BOOTSTRAP_REQ, ByteArray(0))
                routing.randomContacts(10).forEach { sendTracked(request, it) }
            }

            // 8. FIX KAD-14: salva i contatti imparati
            if (tick % 10 == 0) saveLearnedContacts()

            // 9. cosa e' arrivato dalla rete negli ultimi 30 s
            if (rxCounts.isNotEmpty() || tick % 10 == 0) logRxCounts()
        }
    }

    /**
     * FIX KAD-11: HELLO di prova ai contatti mai verificati, i piu' "rancidi"
     * prima (round-robin per data di ping). 12 per ciclo = la tabella da 170
     * seed viene passata tutta in circa 7 minuti.
     * FIX KAD-17: insieme all'HELLO si manda anche un BOOTSTRAP_REQ: nel log
     * utente del 13-12 il peer vivo ha risposto SOLO al bootstrap (E4 01),
     * non all'HELLO. Molti nodi (e i "peer" kad di eMule in modalita'
     * bootstrap-only) ignorano l'HELLO di chi non conoscono ma rispondono
     * sempre al bootstrap: doppia canna, stessa risposta valida.
     */
    private fun probeUnknownContacts(routing: KadRoutingTable) {
        val targets = routing.probeCandidates(PROBE_PER_CYCLE, PROBE_RETRY_MS, System.currentTimeMillis())
        if (targets.isEmpty()) return

        // FIX KAD-18: HELLO a chi non conosce la nostra chiave riceve dal nodo
        // eMule un trattamento anti-spoofing (handshake a 3 vie con chiave
        // ricevitore) che non portera' mai a una 0x19 diretta: il sorgente
        // ufficiale 0.50a mostra che il BOOTSTRAP_REQ invece e' keyless e
        // viene risposto sempre. Quindi: BOOTSTRAP come probe principale e
        // HELLO come tentativo secondario (puo' comunque servire con i nodi
        // che non implementano il controllo chiave, es. versioni < 8).
        val hello = buildHello(OP_HELLO_REQ)
        val bootstrap = buildPacket(OP_BOOTSTRAP_REQ, ByteArray(0))
        targets.forEach {
            sendTracked(bootstrap, it)
            send(hello, it)
        }

        // FIX KAD-18: il conteggio qui dentro era fuorviante: contava solo i
        // verificati in TABElLA, non i vivi catturati senza ID (aliveAnon), e
        // nei log sembrava che "niente funziona" mentre i bootstrap +1/+2/+3
        // mostravano nodi VIVI che rispondevano. Ora il numero riflette tutta
        // la rete viva attorno a noi.
        onLog(
            "Kad: ping BOOTSTRAP+HELLO a ${targets.size} contatti non verificati " +
                "(vivi: ${verifiedCount()} su ${routing.size()} in tabella)"
        )
    }

    /**
     * FIX KAD-17: keep-alive dei vivi anonimi: un BOOTSTRAP_REQ ogni tanto
     * (la risposta 0x09 rinnova il TTL e puo' portare contatti nuovi), e
     * purga di chi e' scaduto (10 minuti senza rispondere).
     */
    private fun keepAliveAnon() {
        if (aliveAnon.isEmpty()) return
        val now = System.currentTimeMillis()
        aliveAnon.entries.removeAll { now - it.value > ANON_ALIVE_TTL_MS }
        val bootstrap = buildPacket(OP_BOOTSTRAP_REQ, ByteArray(0))
        aliveAnon.keys.take(5).forEach { key ->
            val parts = key.split(":")
            val ip = parts.getOrNull(0) ?: return@forEach
            val port = parts.getOrNull(1)?.toIntOrNull() ?: return@forEach
            sendTo(bootstrap, ip, port)
        }
    }

    /** HELLO ai contatti verificati che non si fanno sentire da troppo tempo. */
    private fun pingIdleVerifiedContacts(routing: KadRoutingTable) {
        val now = System.currentTimeMillis()
        val idle = routing.allContacts()
            .filter { it.verified && now - it.lastSeen > IDLE_PING_MS }
            .sortedBy { it.lastSeen }
            .take(MAX_PINGS_PER_CYCLE)

        if (idle.isEmpty()) return

        val hello = buildHello(OP_HELLO_REQ)
        idle.forEach { sendTracked(hello, it) }
        onLog("Kad: HELLO di keep-alive a ${idle.size} contatti verificati inattivi")
    }

    private fun registerLookup(
        target: ByteArray,
        firstHop: List<KadContact>,
        kind: LookupKind,
        fileSize: Long = 0L
    ) {
        val lookup = Lookup(target, kind, System.currentTimeMillis(), fileSize)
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

        val next = routing.closestTo(target, LOOKUP_NEXT_HOP * 4, verifiedFirst = true)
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
                LookupKind.SOURCE -> send(buildSearchSourceRequest(target, lookup.fileSize), contact)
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

    // ------------------------------------------------------------------ pacchetti

    private fun buildPacket(opcode: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(2 + payload.size)
        out[0] = PROTOCOL.toByte()
        out[1] = opcode.toByte()
        payload.copyInto(out, 2)
        return out
    }

    /**
     * HELLO_REQ/HELLO_RES (0x11/0x19):
     * <ID 16><porta TCP 2><versione 1><tagcount 1><tag...>.
     * FIX KAD-18: da SendMyDetails del sorgente eMule 0.50a si vede che i
     * client veri aggiungono il tag TAG_KADMISCOPTIONS (0x07, int). Senza
     * alcun tag il pacchetto e' legale, ma i nodi >= 0.49b trattano il tag
     * come segnale "parlo il dialetto completo". MISC bit0=UDP firewalled,
     * bit1=TCP firewalled, bit2=richiedo ACK: dichiariamo tutto aperto e
     * NON chiediamo l'ACK (cosi' non aspettiamo 0x22 che non riceveremmo).
     * FIX KAD-15: la porta TCP e' quella configurata nelle impostazioni.
     */
    private fun buildHello(opcode: Int): ByteArray {
        val misc = 0 // non firewalled, niente richiesta ACK
        val payload = ByteBuffer.allocate(20 + 8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(localId)
            putShort(Ed2kNetConfig.tcpPort.toShort())
            put(KAD_VERSION.toByte())
            put(1.toByte()) // 1 tag: KADMISCOPTIONS
            // tag: type 0x03 (int32) | 0x80 (nome corto) | id 0x07 | valore int32 LE
            put(0x83.toByte())
            put(0x07.toByte())
            putInt(misc)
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
     * FIX KAD-8: una sola voce pendente per IP (non per pacchetto): quando
     * arriva QUALSIASI pacchetto da quell'IP l'attesa si chiude.
     */
    private fun sendTracked(packet: ByteArray, contact: KadContact) {
        pending[contact.ip] = PendingReq(contact.udpPort, System.currentTimeMillis() + ACK_TIMEOUT_MS)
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
                    pending[entry.key] = PendingReq(entry.value.udpPort, now + ACK_TIMEOUT_MS)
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

            routing.markFailure(entry.key, entry.value.udpPort)
            failed++
        }

        if (failed == 0) return

        val dead = routing.contactsToPurge(MAX_FAILURES)
        dead.forEach { routing.remove(it.id) }

        onLog(
            "Kad: $failed richieste senza risposta" +
                if (dead.isNotEmpty()) ", ${dead.size} nodi rimossi (totale ${routing.size()})" else ""
        )

        // FIX KAD-18: nota di stato periodica che includes i vivi catturati
        // senza ID (prima mancava del tutto e la riga sopra sembrava l'unica
        // verita', facendo credere che KAD non funzionasse affatto).
        onLog("Kad: rete viva attorno a noi: ${verifiedCount()} nodi (tabella: ${routing.size()})")
    }

    // ------------------------------------------------------------------ persistenza

    /**
     * FIX KAD-14: salva i contatti VERIFICATI (max 200) in un file di testo
     * semplice, uno per riga: "ID ip udp tcp versione lastSeen". Al prossimo
     * avvio la tabella riparte da loro invece che da 170 nodi morti.
     * FIX KAD-16: anche i vivi SENZA ID (riga "0 ip porta") vengono salvati:
     * al prossimo avvio ripartono come anonimi e un HELLO ne recupera l'ID.
     */
    private fun saveLearnedContacts() {
        val routing = table ?: return
        val verified = routing.allContacts().filter { it.verified }.take(LEARNED_CONTACTS_MAX)
        val anonLines = aliveAnon.keys.take(LEARNED_CONTACTS_MAX).map { key ->
            val parts = key.split(":")
            val ip = parts.getOrNull(0) ?: return@map null
            val port = parts.getOrNull(1) ?: return@map null
            "00000000000000000000000000000000 $ip $port 0 0 0"
        }.filterNotNull()
        if (verified.isEmpty() && anonLines.isEmpty()) return
        try {
            configDir.mkdirs()
            File(configDir, LEARNED_FILE).writeText(
                (verified.map { "${it.id.toHex()} ${it.ip} ${it.udpPort} ${it.tcpPort} ${it.version} ${it.lastSeen}" } +
                    anonLines).joinToString("\n")
            )
        } catch (_: Exception) {
        }
    }

    private fun loadLearnedContacts(routing: KadRoutingTable): Int {
        val file = File(configDir, LEARNED_FILE)
        if (!file.exists()) return 0
        var loaded = 0
        try {
            file.readLines().forEach { line ->
                val parts = line.trim().split(' ')
                if (parts.size < 5) return@forEach
                val id = hexToBytes16(parts[0]) ?: return@forEach
                val udpPort = parts[2].toIntOrNull() ?: return@forEach
                val tcpPort = parts[3].toIntOrNull() ?: 0
                val version = parts[4].toIntOrNull() ?: 0
                // FIX KAD-16: riga "ID zero" = vivo senza ID: riparte come
                // anonimo (visto di fresco, il TTL non lo butta via subito).
                if (id.all { it == 0.toByte() }) {
                    aliveAnon["${parts[1]}:$udpPort"] = System.currentTimeMillis()
                    loaded++
                    return@forEach
                }
                val contact = KadContact(id, parts[1], udpPort, tcpPort, version)
                contact.lastSeen = parts.getOrNull(5)?.toLongOrNull() ?: 0L
                if (routing.add(contact)) loaded++
            }
        } catch (_: Exception) {
        }
        return loaded
    }

    /**
     * Ricarica i seed quando la tabella si e' svuotata: prima i contatti
     * imparati, poi nodes.dat. Al piu' ogni 5 minuti, per non finire in un
     * ciclo infinito ricarica-svuota-ricarica con seed tutti morti.
     */
    private fun maybeReloadSeeds(routing: KadRoutingTable) {
        val now = System.currentTimeMillis()
        if (now - lastSeedReload < SEED_RELOAD_INTERVAL_MS) return
        lastSeedReload = now

        var added = loadLearnedContacts(routing)
        val file = File(configDir, "nodes.dat")
        if (file.exists()) {
            try {
                added += KadNodesDat.parse(file.readBytes()).take(300).count { routing.add(it) }
            } catch (_: Exception) {
            }
        }
        if (added > 0) {
            onLog("Kad: tabella vuota, ricaricati $added contatti (totale ${routing.size()})")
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

    private fun hexToBytes16(hex: String): ByteArray? {
        if (hex.length != 32) return null
        return try {
            ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: Exception) {
            null
        }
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
