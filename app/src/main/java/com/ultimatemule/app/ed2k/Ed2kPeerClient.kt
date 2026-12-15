package com.ultimatemule.app.ed2k

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.zip.Inflater

/**
 * FIX D17: stato di avanzamento CONDIVISO fra tutti i peer che scaricano lo
 * stesso file. Prima ogni Ed2kPeerClient aveva il suo array "done" privato e
 * scaricava l'INTERO file per conto suo (10 fonti = 10 volte gli stessi
 * byte), e il vecchio fix D11 riduceva tutto a UNA sola fonte. Ora ogni peer
 * reclama i blocchi ancora liberi: la velocita' e' la somma delle fonti.
 */
object Ed2kSharedBlocks {

    private class FileState(val blockCount: Int) {
        val done = BooleanArray(blockCount)
        /** indice del blocco -> set di peerId che lo stanno scaricando */
        val inflight = HashMap<Int, HashSet<String>>()
    }

    private val files = java.util.concurrent.ConcurrentHashMap<String, FileState>()

    /**
     * Reclama fino a [want] blocchi ancora da scaricare, non completati e non
     * gia' in scarico su un ALTRO peer, e che il chiamante puo' scaricare.
     * I blocchi tornano disponibili con [release] quando il peer esce.
     */
    fun acquire(fileKey: String, blockCount: Int, peerId: String, want: Int,
                allowed: (Int) -> Boolean): List<Int> {
        synchronized(files) {
            val st = files.getOrPut(fileKey) { FileState(blockCount) }
            val picked = ArrayList<Int>(want)
            for (i in 0 until st.done.size) {
                if (picked.size >= want) break
                if (st.done[i] || !allowed(i)) continue
                val owners = st.inflight[i]
                if (owners != null && !owners.contains(peerId)) continue
                if (owners == null) st.inflight[i] = hashSetOf(peerId)
                else owners.add(peerId)
                picked.add(i)
            }
            return picked
        }
    }

    /** Il blocco e' arrivato fino all'ultimo byte: completato, non piu' in scarico. */
    fun complete(fileKey: String, block: Int) {
        synchronized(files) {
            val st = files[fileKey] ?: return
            if (block in 0 until st.done.size) {
                st.done[block] = true
                st.inflight.remove(block)
            }
        }
    }

    /** Rilascia tutti i blocchi ancora in scarico per questo peer (peer uscito). */
    fun release(fileKey: String, peerId: String) {
        synchronized(files) {
            val st = files[fileKey] ?: return
            val iter = st.inflight.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                entry.value.remove(peerId)
                if (entry.value.isEmpty()) iter.remove()
            }
        }
    }

    fun isComplete(fileKey: String): Boolean {
        synchronized(files) {
            return files[fileKey]?.done?.all { it } == true
        }
    }

    fun remaining(fileKey: String): Int {
        synchronized(files) {
            val st = files[fileKey] ?: return 0
            return st.done.count { !it }
        }
    }

    /** Byte complessivi del file gia' completati da tutti i peer (avanzamento). */
    fun completedBytes(fileKey: String, blockSize: Long, fileSize: Long): Long {
        synchronized(files) {
            val st = files[fileKey] ?: return 0
            var bytes = 0L
            for (i in 0 until st.done.size) {
                if (st.done[i]) {
                    bytes += minOf((i + 1).toLong() * blockSize, fileSize) - i * blockSize
                }
            }
            return bytes
        }
    }

    /** Azzera lo stato del file: chiamato quando il download e' completato. */
    fun forget(fileKey: String) {
        files.remove(fileKey)
    }

    // ------------------------------------------------------------------
    // FIX EMULE-1: persistenza dei blocchi completati (ripresa dal .part).
    // La bitmap dei blocchi viene salvata in <file>.ctrl accanto al .part:
    // interrompere e riavviare il download ricomincia SOLO dai blocchi mancanti.
    // Formato (semplice e verificabile): "BLOCKS <n>\n" + un byte per blocco,
    // '1' = completo, '0' = mancante. Ogni blocco chiuso aggiorna il file.
    // ------------------------------------------------------------------

    /** Salva la bitmap corrente su disco (chiamato a ogni blocco completato). */
    fun persist(fileKey: String, partFile: File) {
        synchronized(files) {
            val st = files[fileKey] ?: return
            try {
                val ctrl = File(partFile.parentFile, partFile.name + ".ctrl")
                val sb = StringBuilder("BLOCKS ").append(st.done.size).append('\n')
                st.done.forEach { sb.append(if (it) '1' else '0') }
                ctrl.writeText(sb.toString())
            } catch (_: Exception) {
                // il .part resta valido anche se il .ctrl non si puo' scrivere
            }
        }
    }

    /**
     * Ricarica la bitmap salvata: ritorna i blocchi completi letti dal .ctrl,
     * o null se non c'e' niente da riprendere. Chiamato all'avvio del trasferimento
     * PRIMA che i peer comincino a scaricare.
     */
    fun restore(fileKey: String, partFile: File, blockCount: Int): BooleanArray? {
        try {
            val ctrl = File(partFile.parentFile, partFile.name + ".ctrl")
            if (!ctrl.exists()) return null
            val lines = ctrl.readText().split('\n')
            if (lines.isEmpty() || !lines[0].startsWith("BLOCKS ")) return null
            val savedCount = lines[0].removePrefix("BLOCKS ").trim().toIntOrNull() ?: return null
            if (savedCount <= 0 || lines.size < 2) return null
            val bitmap = lines[1]
            if (bitmap.length != savedCount) return null

            // La dimensione del file non cambia tra due sessioni dello stesso hash:
            // il numero di blocchi salvato e quello attuale devono combaciare.
            if (savedCount != blockCount) return null
            val done = BooleanArray(blockCount) { i -> bitmap[i] == '1' }
            if (done.none { it }) return null
            return done
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * FIX EMULE-1: reinserisce nella mappa condivisa i blocchi gia' completi di una
     * sessione precedente (solo quelli con full-timestamp), senza toccare il resto.
     * Ritorna quanti byte risultano gia' completi.
     */
    fun restoreInto(fileKey: String, partFile: File, blockSize: Long, fileSize: Long): Long {
        val blockCount = ((fileSize + blockSize - 1) / blockSize).toInt()
        val done = restore(fileKey, partFile, blockCount) ?: return 0L
        synchronized(files) {
            val st = files.getOrPut(fileKey) { FileState(blockCount) }
            var bytes = 0L
            for (i in 0 until blockCount) {
                if (done[i] && !st.done[i]) {
                    st.done[i] = true
                    bytes += minOf((i + 1).toLong() * blockSize, fileSize) - i * blockSize
                }
            }
            return bytes
        }
    }
}

class Ed2kPeerClient(
    private val peerIp: String,
    private val peerPort: Int,
    private val fileHash: ByteArray,
    private val fileSize: Long,
    private val partFile: File,
    private val clientHash: ByteArray,
    private val clientTcpPort: Int,
    private val onStatus: (downloadedBytes: Long, speedKbps: Int, message: String) -> Unit,
    private val isCancelled: () -> Boolean
) {

    private class Ed2kPacket(val opcode: Int, val payload: ByteArray)

    /** FIX D17: chi sono io nella mappa blocchi condivisa (ip:porta/istanza). */
    private val peerId = "$peerIp:$peerPort/" + Integer.toHexString(System.identityHashCode(this))

    companion object {
        const val PART_SIZE = 9_728_000L
        /** FIX EMULE-1: pubblica: Ed2kKadManager la usa per ricaricare i blocchi dal .ctrl. */
        const val BLOCK_SIZE = 184_320L
        private const val BLOCKS_PER_REQUEST = 3

        private const val OP_HELLO = 0x01
        private const val OP_COMPRESSEDPART = 0x40
        private const val OP_SENDINGPART = 0x46
        private const val OP_REQUESTPARTS = 0x47
        private const val OP_FILEREQANSNOFIL = 0x48
        private const val OP_HELLOANSWER = 0x4C
        private const val OP_SETREQFILEID = 0x4F
        private const val OP_FILESTATUS = 0x50
        private const val OP_STARTUPLOADREQ = 0x54
        private const val OP_ACCEPTUPLOADREQ = 0x55
        private const val OP_CANCELTRANSFER = 0x56
        private const val OP_QUEUERANK = 0x5C
        private const val OP_QUEUEFULL = 0x5B

        // FIX D15: OP_QUEUERANKING (0x60, protocollo eMule esteso): rank a 16 bit,
        // diverso dal vecchio OP_QUEUERANK (0x5C) a 32 bit.
        private const val OP_QUEUERANKING = 0x60
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val QUEUE_WAIT_MS = 300_000
        private const val BATCH_TIMEOUT_MS = 60_000
        private const val MAX_PACKET_SIZE = 16 * 1024 * 1024
    }

    fun download(): Boolean {
        if (fileHash.size != 16) return false
        if (fileSize <= 0L) return false

        Ed2kLog.init(partFile)
        Ed2kLog.log("=== Avvio download da $peerIp:$peerPort | size=$fileSize | hash=${Ed2kLog.hex(fileHash)}")

        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(peerIp, peerPort), CONNECT_TIMEOUT_MS)
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            Ed2kLog.log("TCP connesso a $peerIp:$peerPort")
        } catch (e: ConnectException) {
            closeQuietly(socket)
            Ed2kLog.log("Connessione rifiutata da $peerIp:$peerPort")
            onStatus(0L, 0, "Connessione rifiutata da $peerIp:$peerPort")
            return false
        } catch (_: SocketTimeoutException) {
            closeQuietly(socket)
            Ed2kLog.log("Timeout connessione verso $peerIp:$peerPort")
            onStatus(0L, 0, "Timeout connessione verso $peerIp:$peerPort")
            return false
        } catch (e: Exception) {
            closeQuietly(socket)
            Ed2kLog.log("Connessione fallita ($peerIp:$peerPort): ${e.javaClass.simpleName}")
            onStatus(0L, 0, "Connessione fallita ($peerIp:$peerPort): ${e.javaClass.simpleName}")
            return false
        }

        try {
            val output = socket.getOutputStream()
            val input = socket.getInputStream()

            onStatus(0L, 0, "Handshake con $peerIp:$peerPort...")
            output.write(buildHello())
            output.flush()
            Ed2kLog.log("OP_HELLO inviato, attendo risposta...")

            if (!waitForHello(input, output)) {
                Ed2kLog.log("Handshake fallito con $peerIp:$peerPort")
                onStatus(0L, 0, "$peerIp:$peerPort non ha completato l'handshake")
                return false
            }

            output.write(buildPacket(OP_SETREQFILEID, fileHash))
            output.write(buildPacket(OP_STARTUPLOADREQ, fileHash))
            output.flush()
            Ed2kLog.log("OP_SETREQFILEID + OP_STARTUPLOADREQ inviati")

            var availableParts: BooleanArray? = null
            val gotSlot = waitForUploadSlot(input) { parts -> availableParts = parts }
            if (!gotSlot) return false

            return transfer(output, input, availableParts)
        } catch (e: Exception) {
            Ed2kLog.log("Errore con $peerIp:$peerPort: ${e.javaClass.simpleName}: ${e.message}")
            onStatus(0L, 0, "Errore con $peerIp:$peerPort: ${e.message ?: e.javaClass.simpleName}")
            return false
        } finally {
            closeQuietly(socket)
        }
    }

    private fun waitForHello(input: InputStream, output: OutputStream): Boolean {
        val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && !isCancelled()) {
            val packet = try {
                readPacket(input)
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (packet == null) return false

            when (packet.opcode) {
                OP_HELLOANSWER -> {
                    Ed2kLog.log("OP_HELLOANSWER ricevuto")
                    return true
                }
                OP_HELLO -> {
                    Ed2kLog.log("OP_HELLO ricevuto dal peer, rispondo con HELLOANSWER")
                    output.write(buildHelloAnswer())
                    output.flush()
                }
                OP_FILEREQANSNOFIL -> return false
                else -> Ed2kLog.log("Handshake: ignorato opcode=0x" + Integer.toHexString(packet.opcode))
            }
        }
        return false
    }

    private fun waitForUploadSlot(input: InputStream, onFileStatus: (BooleanArray?) -> Unit): Boolean {
        val deadline = System.currentTimeMillis() + QUEUE_WAIT_MS
        while (System.currentTimeMillis() < deadline && !isCancelled()) {
            val packet = try {
                readPacket(input)
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (packet == null) return false

            when (packet.opcode) {
                OP_ACCEPTUPLOADREQ -> {
                    Ed2kLog.log("Slot di upload ottenuto da $peerIp:$peerPort")
                    return true
                }
                OP_QUEUERANK -> {
                    val rank = readUInt32(packet.payload, 0)
                    onStatus(0L, 0, "In coda su $peerIp:$peerPort (posizione $rank)")
                    Ed2kLog.log("In coda su $peerIp:$peerPort (posizione $rank)")
                }
                OP_QUEUERANKING -> {
                    // FIX D15: eMule esteso (0xC5 0x60), rank a 16 bit. Prima questi
                    // pacchetti finivano in "Attesa slot: ignorato opcode=0x60" e la
                    // posizione reale in coda restava invisibile.
                    val rank = readUInt16(packet.payload, 0)
                    onStatus(0L, 0, "In coda su $peerIp:$peerPort (posizione $rank)")
                    Ed2kLog.log("In coda su $peerIp:$peerPort (posizione $rank, eMule esteso)")
                }
                OP_FILESTATUS -> {
                    val parts = parseFileStatus(packet.payload)
                    onFileStatus(parts)
                    // FIX D16: un peer col file COMPLETO manda count=0 SENZA bitmap
                    // (aMule, ClientTCPSocket.cpp:1092): non e' un errore, significa
                    // "ho tutte le parti". Il null resta corretto: non si salta nulla.
                    val count = if (packet.payload.size >= 18) readUInt16(packet.payload, 16) else 0
                    Ed2kLog.log("FileStatus ricevuto: " + when {
                        parts != null -> "parti=" + parts.joinToString("") { if (it) "1" else "0" }
                        count == 0 -> "file completo sul peer (count=0, nessuna bitmap)"
                        else -> "bitmap non valida"
                    })
                }
                OP_FILEREQANSNOFIL -> {
                    onStatus(0L, 0, "$peerIp:$peerPort non ha piu' il file")
                    Ed2kLog.log("Il peer non ha il file")
                    return false
                }
                OP_QUEUEFULL -> {
                    onStatus(0L, 0, "$peerIp:$peerPort: coda piena")
                    Ed2kLog.log("Coda piena su $peerIp:$peerPort")
                    return false
                }
                OP_CANCELTRANSFER -> {
                    Ed2kLog.log("CANCELTRANSFER durante l'attesa dello slot")
                    return false
                }
                else -> Ed2kLog.log("Attesa slot: ignorato opcode=0x" + Integer.toHexString(packet.opcode))
            }
        }
        Ed2kLog.log("Tempo di attesa slot scaduto (${QUEUE_WAIT_MS / 1000}s)")
        return false
    }

    private fun transfer(output: OutputStream, input: InputStream, availableParts: BooleanArray?): Boolean {
        val blockCount = ((fileSize + BLOCK_SIZE - 1) / BLOCK_SIZE).toInt()
        if (blockCount <= 0) return false

        // FIX D17: lo stato dei blocchi e' CONDIVISO fra tutti i peer del file
        // (Ed2kSharedBlocks): ognuno reclama blocchi liberi, nessuno scarica due
        // volte gli stessi byte. Prima ogni peer aveva il suo array "done"
        // privato e scaricava l'INTERO file per conto suo.
        val fileKey = Ed2kLog.hex(fileHash)
        var downloaded = 0L
        var speedWindowStart = System.currentTimeMillis()
        var speedWindowBytes = 0L

        RandomAccessFile(partFile, "rw").use { raf ->
            if (raf.length() < fileSize) raf.setLength(fileSize)

            try {
                while (!isCancelled()) {
                    // Fino a 3 blocchi liberi reclamo dalla mappa condivisa: quelli
                    // gia' completati da altri peer, o in scarico su un altro peer,
                    // non si richiedono. ATTENZIONE: eMule/aMule spezzano ogni blocco
                    // in molti pacchetti piccoli (~10 KB), quindi il batch e'
                    // completo quando sono arrivati tutti i BYTE richiesti.
                    val blocks = Ed2kSharedBlocks.acquire(
                        fileKey, blockCount, peerId, BLOCKS_PER_REQUEST
                    ) { blockIdx ->
                        val partIndex = ((blockIdx * BLOCK_SIZE) / PART_SIZE).toInt()
                        availableParts == null || partIndex >= availableParts.size || availableParts[partIndex]
                    }
                    if (blocks.isEmpty()) {
                        if (Ed2kSharedBlocks.isComplete(fileKey)) return true
                        // Tutti i blocchi rimanenti sono in scarico su altri peer:
                        // aspetta (la mappa si sblocca appena ne finisce uno).
                        Thread.sleep(1000)
                        continue
                    }
                    val batch = blocks.map { block ->
                        val start = block * BLOCK_SIZE
                        longArrayOf(start, minOf(start + BLOCK_SIZE, fileSize))
                    }

                    val expected = batch.sumOf { it[1] - it[0] }
                    var received = 0L
                    Ed2kLog.log("Richiedo ${batch.size} blocchi ($expected B) a $peerIp:$peerPort: " +
                        batch.joinToString(", ") { "${it[0]}-${it[1]}" })

                    output.write(buildRequestParts(batch))
                    output.flush()

                    val batchDeadline = System.currentTimeMillis() + BATCH_TIMEOUT_MS
                    while (received < expected && System.currentTimeMillis() < batchDeadline && !isCancelled()) {
                        val packet = try {
                            readPacket(input)
                        } catch (_: SocketTimeoutException) {
                            continue
                        }
                        if (packet == null) return false

                        when (packet.opcode) {
                            OP_SENDINGPART -> {
                                // Layout: <hash 16><start 4><end 4><dati>
                                val payload = packet.payload
                                if (payload.size > 24 && fileHash.contentEquals(payload.copyOfRange(0, 16))) {
                                    val start = readUInt32(payload, 16)
                                    val actualDataLen = payload.size - 24
                                    if (start < fileSize && actualDataLen > 0) {
                                        val writeLen = minOf(actualDataLen.toLong(), fileSize - start).toInt()
                                        raf.seek(start)
                                        raf.write(payload, 24, writeLen)
                                        downloaded += writeLen
                                        speedWindowBytes += writeLen
                                        received += writeLen
                                        markDone(fileKey, start, start + writeLen - 1)
                                    }
                                }
                            }
                            OP_COMPRESSEDPART -> {
                                // Layout: <hash 16><start 4><dim. originale 4><dati compressi>
                                val payload = packet.payload
                                if (payload.size > 24 && fileHash.contentEquals(payload.copyOfRange(0, 16))) {
                                    val start = readUInt32(payload, 16)
                                    val compressedSlice = payload.copyOfRange(24, payload.size)
                                    val decompressed = inflate(compressedSlice)
                                    if (decompressed != null && decompressed.isNotEmpty() && start < fileSize) {
                                        val writeLen = minOf(decompressed.size.toLong(), fileSize - start).toInt()
                                        raf.seek(start)
                                        raf.write(decompressed, 0, writeLen)
                                        downloaded += writeLen
                                        speedWindowBytes += writeLen
                                        received += writeLen
                                        markDone(fileKey, start, start + writeLen - 1)
                                    }
                                }
                            }
                            OP_QUEUERANK -> Ed2kLog.log(
                                "Rimesso in coda durante il transfer (rank=${readUInt32(packet.payload, 0)})")
                            OP_QUEUERANKING -> Ed2kLog.log(
                                // FIX D15: eMule esteso, rank a 16 bit
                                "Rimesso in coda durante il transfer (rank=${readUInt16(packet.payload, 0)}, eMule esteso)")
                            OP_FILEREQANSNOFIL -> {
                                Ed2kLog.log("FILEREQANSNOFIL durante il transfer")
                                return false
                            }
                            OP_CANCELTRANSFER -> {
                                Ed2kLog.log("CANCELTRANSFER durante il transfer")
                                return false
                            }
                            else -> Ed2kLog.log("Transfer: ignorato opcode=0x" + Integer.toHexString(packet.opcode))
                        }

                        val now = System.currentTimeMillis()
                        val elapsed = now - speedWindowStart
                        if (elapsed >= 1000) {
                            val speed = ((speedWindowBytes * 1000) / elapsed / 1024).toInt()
                            speedWindowStart = now
                            speedWindowBytes = 0L
                            // FIX D17: si riporta l'avanzamento GLOBALE del file (byte
                            // completati da TUTTI i peer), non solo di questo peer.
                            onStatus(
                                Ed2kSharedBlocks.completedBytes(fileKey, BLOCK_SIZE, fileSize),
                                speed, "Download da $peerIp:$peerPort")
                        }
                    }

                    if (received < expected) {
                        Ed2kLog.log("Timeout batch: ricevuti $received byte su $expected da $peerIp:$peerPort")
                        return false
                    }
                }

                try {
                    raf.fd.sync()
                } catch (_: Exception) {
                }
            } finally {
                // FIX D17: qualunque sia l'uscita, i blocchi che detenevo tornano
                // disponibili per gli altri peer.
                Ed2kSharedBlocks.release(fileKey, peerId)
            }
        }

        val remainingBlocks = Ed2kSharedBlocks.remaining(fileKey)
        Ed2kLog.log("Transfer terminato: ${blockCount - remainingBlocks}/$blockCount blocchi completi nel file " +
            "(contributo di questo peer: $downloaded B)")
        return remainingBlocks == 0
    }

    /** FIX D17: marca completati, nella mappa CONDIVISA, i blocchi interamente arrivati. */
    private fun markDone(fileKey: String, start: Long, endInclusive: Long) {
        val blockCount = ((fileSize + BLOCK_SIZE - 1) / BLOCK_SIZE).toInt()
        var index = (start / BLOCK_SIZE).toInt()
        while (index < blockCount) {
            val blockEnd = minOf((index + 1).toLong() * BLOCK_SIZE, fileSize) - 1
            if (blockEnd <= endInclusive) {
                Ed2kSharedBlocks.complete(fileKey, index)
                // FIX EMULE-1: ogni blocco completato finisce anche su disco (.ctrl):
                // interrompere ora e riprendere dopo ricomincia SOLO dai blocchi mancanti.
                Ed2kSharedBlocks.persist(fileKey, partFile)
            } else {
                break
            }
            index++
        }
    }

    private fun parseFileStatus(payload: ByteArray): BooleanArray? {
        if (payload.size < 18) return null
        val count = readUInt16(payload, 16)
        if (count <= 0) return null
        val bitmapSize = (count + 7) / 8
        if (payload.size < 18 + bitmapSize) return null

        val parts = BooleanArray(count)
        for (i in 0 until count) {
            val byteIndex = 18 + i / 8
            // eMule scrive la mappa dal bit PIU' BASSO: parte 0 = 0x01, parte 1 = 0x02...
            val mask = 1 shl (i % 8)
            parts[i] = (payload[byteIndex].toInt() and mask) != 0
        }
        return parts
    }

    private fun buildHello(): ByteArray {
        val body = ByteArrayOutputStream()
        body.w8(0x10)
        body.write(clientHash)
        body.w32(0L)
        body.w16(clientTcpPort)
        body.w32(4L)

        val name = "UltimateMule".toByteArray(Charsets.UTF_8)
        body.w8(0x82)
        body.w8(0x01)
        body.w16(name.size)
        body.write(name)

        body.w8(0x83)
        body.w8(0x11)
        body.w32(0x3CL)

        body.w8(0x88)
        body.w8(0x0F)
        body.w16(clientTcpPort)

        body.w8(0x83)
        body.w8(0xFB.toInt())
        body.w32(0x00640080L)

        body.w32(0L)
        body.w16(0)

        return buildPacket(OP_HELLO, body.toByteArray())
    }

    private fun buildHelloAnswer(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(clientHash)
        body.w32(0L)
        body.w16(clientTcpPort)
        body.w32(2L)

        val name = "UltimateMule".toByteArray(Charsets.UTF_8)
        body.w8(0x82)
        body.w8(0x01)
        body.w16(name.size)
        body.write(name)

        body.w8(0x83)
        body.w8(0x11)
        body.w32(0x3CL)

        body.w32(0L)
        body.w16(0)
        return buildPacket(OP_HELLOANSWER, body.toByteArray())
    }

    private fun buildRequestParts(batch: List<LongArray>): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(fileHash)
        for (i in 0 until BLOCKS_PER_REQUEST) {
            body.w32(batch.getOrNull(i)?.get(0) ?: 0L)
        }
        for (i in 0 until BLOCKS_PER_REQUEST) {
            body.w32(batch.getOrNull(i)?.get(1) ?: 0L)
        }
        return buildPacket(OP_REQUESTPARTS, body.toByteArray())
    }

    private fun buildPacket(opcode: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(6 + payload.size)
        out.w8(0xE3)
        out.w32((payload.size + 1).toLong())
        out.w8(opcode)
        out.write(payload)
        return out.toByteArray()
    }

    private fun readPacket(input: InputStream): Ed2kPacket? {
        val protocol = input.read()
        if (protocol < 0) return null

        val length = readIntLe(input) ?: return null
        if (length < 1 || length > MAX_PACKET_SIZE) {
            Ed2kLog.log("Pacchetto scartato: length=$length")
            return null
        }

        val body = readFully(input, length) ?: return null

        if (protocol == 0xD4) {
            val plain = inflate(body)
            if (plain == null || plain.isEmpty()) {
                Ed2kLog.log("Decompressione pacchetto compresso (0xD4) fallita")
                return null
            }
            return Ed2kPacket(plain[0].toInt() and 0xFF, plain.copyOfRange(1, plain.size))
        }
        if (protocol == 0xE3 || protocol == 0xC5 || protocol == 0x01) {
            return Ed2kPacket(body[0].toInt() and 0xFF, body.copyOfRange(1, body.size))
        }
        Ed2kLog.log("Byte protocollo sconosciuto: 0x" + Integer.toHexString(protocol))
        return null
    }

    private fun OutputStream.w8(value: Int) {
        write(value and 0xFF)
    }

    private fun OutputStream.w16(value: Int) {
        write(value and 0xFF)
        write((value shr 8) and 0xFF)
    }

    private fun OutputStream.w32(value: Long) {
        write((value and 0xFF).toInt())
        write(((value shr 8) and 0xFF).toInt())
        write(((value shr 16) and 0xFF).toInt())
        write(((value shr 24) and 0xFF).toInt())
    }

    private fun readFully(input: InputStream, size: Int): ByteArray? {
        val buffer = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buffer, read, size - read)
            if (n <= 0) return null
            read += n
        }
        return buffer
    }

    private fun readIntLe(input: InputStream): Int? {
        val bytes = readFully(input, 4) ?: return null
        return (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)
    }

    private fun readUInt16(bytes: ByteArray, offset: Int): Int {
        if (offset + 2 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readUInt32(bytes: ByteArray, offset: Int): Long {
        if (offset + 4 > bytes.size) return 0L
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun inflate(data: ByteArray): ByteArray? {
        val inflater = Inflater()
        try {
            inflater.setInput(data)
            val output = ByteArrayOutputStream(data.size * 4 + 64)
            val buffer = ByteArray(16 * 1024)
            var guard = 0
            while (!inflater.finished() && guard < 10_000) {
                val n = try {
                    inflater.inflate(buffer)
                } catch (_: Exception) {
                    -1
                }
                if (n <= 0) break
                output.write(buffer, 0, n)
                guard++
            }
            val result = output.toByteArray()
            return if (result.isEmpty()) null else result
        } catch (_: Exception) {
            return null
        } finally {
            inflater.end()
        }
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}
