package com.ultimatemule.app.ed2k

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.zip.Inflater

/**
 * Client eD2K minimo per scaricare un singolo file da un peer.
 *
 * Il protocollo eD2K non e' "prendi i byte che arrivano dal socket": un peer accetta
 * un trasferimento solo dopo questa sequenza:
 *
 *   OP_HELLO (0x01)          -> OP_HELLOANSWER (0x4C)
 *   OP_SETREQFILEID (0x4F)   -> OP_FILESTATUS (0x50)   parti disponibili
 *   OP_STARTUPLOADREQ (0x54) -> OP_QUEUERANK (0x5C) ... OP_ACCEPTUPLOADREQ (0x55)
 *   OP_REQUESTPARTS (0x47)   -> OP_SENDINGPART (0x46)   dati veri
 *
 * Offset: sia in REQUESTPARTS sia in SENDINGPART l'estremo finale e' INCLUSIVO,
 * quindi la lunghezza del blocco e' (end - start + 1). Layout REQUESTPARTS:
 * <hash 16> <start[3] 4*3> <end[3] 4*3>.
 *
 * Formato pacchetto TCP: 0xE3 | lunghezza (4, include l'opcode) | opcode | payload.
 * Sono accettati anche 0xC5 (protocollo eMule), 0x01 e 0xD4 (payload compresso zlib).
 */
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

    companion object {
        const val PART_SIZE = 9_728_000L       // PARTSIZE eMule
        private const val BLOCK_SIZE = 184_320L // 180 * 1024 standard EMBLOCKSIZE
        private const val BLOCKS_PER_REQUEST = 3

        private const val OP_HELLO = 0x01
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

        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val HANDSHAKE_TIMEOUT_MS = 20_000
        private const val QUEUE_WAIT_MS = 90_000
        private const val BATCH_TIMEOUT_MS = 60_000
        private const val MAX_PACKET_SIZE = 8 * 1024 * 1024
    }

    /**
     * Ritorna true solo se il file e' stato scaricato per intero da questo peer.
     * Su false i dati gia' ricevuti restano nel .part, pronti per un altro peer.
     */
    fun download(): Boolean {
        if (fileHash.size != 16) return false
        if (fileSize <= 0L) return false

        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(peerIp, peerPort), CONNECT_TIMEOUT_MS)
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
        } catch (e: Exception) {
            closeQuietly(socket)
            onStatus(0L, 0, "Connessione rifiutata da $peerIp:$peerPort")
            return false
        }

        try {
            val output = socket.getOutputStream()
            val input = socket.getInputStream()

            onStatus(0L, 0, "Handshake con $peerIp:$peerPort...")
            output.write(buildHello())
            output.flush()

            if (!waitForHello(input, output)) {
                onStatus(0L, 0, "$peerIp:$peerPort non ha completato l'handshake")
                return false
            }

            // Identifica il file sulla connessione e chiede lo slot di upload.
            output.write(buildPacket(OP_SETREQFILEID, fileHash))
            output.write(buildPacket(OP_STARTUPLOADREQ, ByteArray(0)))
            output.flush()

            var availableParts: BooleanArray? = null
            val gotSlot = waitForUploadSlot(input) { parts -> availableParts = parts }
            if (!gotSlot) return false

            return transfer(output, input, availableParts)
        } catch (e: Exception) {
            onStatus(0L, 0, "Errore con $peerIp:$peerPort: ${e.message ?: e.javaClass.simpleName}")
            return false
        } finally {
            closeQuietly(socket)
        }
    }

    // ------------------------------------------------------------------ setup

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
                OP_HELLOANSWER -> return true
                OP_HELLO -> {
                    // Anche il peer sta salutando: senza una HELLOANSWER 
                    // ci chiude la connessione prima di darci lo slot.
                    output.write(buildHelloAnswer())
                    output.flush()
                }
                OP_FILEREQANSNOFIL -> return false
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
                OP_ACCEPTUPLOADREQ -> return true
                OP_QUEUERANK -> {
                    val rank = readUInt32(packet.payload, 0)
                    onStatus(0L, 0, "In coda su $peerIp:$peerPort (posizione $rank)")
                }
                OP_FILESTATUS -> onFileStatus(parseFileStatus(packet.payload))
                OP_FILEREQANSNOFIL -> {
                    onStatus(0L, 0, "$peerIp:$peerPort non ha piu' il file")
                    return false
                }
                OP_CANCELTRANSFER -> return false
            }
        }
        return false
    }

    // --------------------------------------------------------------- trasferimento

    private fun transfer(output: OutputStream, input: InputStream, availableParts: BooleanArray?): Boolean {
        val blockCount = ((fileSize + BLOCK_SIZE - 1) / BLOCK_SIZE).toInt()
        if (blockCount <= 0) return false

        val done = BooleanArray(blockCount)
        var downloaded = 0L
        var speedWindowStart = System.currentTimeMillis()
        var speedWindowBytes = 0L

        RandomAccessFile(partFile, "rw").use { raf ->
            if (raf.length() < fileSize) raf.setLength(fileSize)

            while (!isCancelled()) {
                val batch = ArrayList<LongArray>(BLOCKS_PER_REQUEST)
                while (batch.size < BLOCKS_PER_REQUEST) {
                    val range = nextRange(done, availableParts) ?: break
                    batch.add(range)
                }
                if (batch.isEmpty()) break

                output.write(buildRequestParts(batch))
                output.flush()

                var pending = batch.size
                val batchDeadline = System.currentTimeMillis() + BATCH_TIMEOUT_MS

                while (pending > 0 && System.currentTimeMillis() < batchDeadline && !isCancelled()) {
                    val packet = try {
                        readPacket(input)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    if (packet == null) return false

                    when (packet.opcode) {
					    OP_SENDINGPART -> {
					        val payload = packet.payload
					        if (payload.size > 24) {
					            val start = readUInt32(payload, 16)
					            val actualDataLen = payload.size - 24
					            if (start < fileSize && actualDataLen > 0) {
					                val writeLen = minOf(actualDataLen.toLong(), fileSize - start).toInt()
					                raf.seek(start)
					                raf.write(payload, 24, writeLen)
					                downloaded += writeLen
					                speedWindowBytes += writeLen
					                markDone(done, start, start + writeLen - 1)
					                pending--
					            }
					        }
					    }
                        OP_FILEREQANSNOFIL -> return false
                        OP_CANCELTRANSFER -> return false
                    }

                    val now = System.currentTimeMillis()
                    val elapsed = now - speedWindowStart
                    if (elapsed >= 1000) {
                        val speed = ((speedWindowBytes * 1000) / elapsed / 1024).toInt()
                        speedWindowStart = now
                        speedWindowBytes = 0
                        onStatus(downloaded, speed, "Download da $peerIp:$peerPort")
                    }
                }

                if (pending > 0) return false
            }

            try {
                raf.fd.sync()
            } catch (_: Exception) {
            }
        }

        return done.all { it }
    }

    /** Prossimo blocco da chiedere: rispetta le parti che il peer dichiara di avere. */
    private fun nextRange(done: BooleanArray, availableParts: BooleanArray?): LongArray? {
        for (index in done.indices) {
            if (done[index]) continue
            val start = index.toLong() * BLOCK_SIZE
            if (start >= fileSize) continue

            val partIndex = (start / PART_SIZE).toInt()
            if (availableParts != null && partIndex < availableParts.size && !availableParts[partIndex]) continue

            val partEnd = (partIndex + 1).toLong() * PART_SIZE
            val end = minOf(start + BLOCK_SIZE, fileSize, partEnd) - 1 // inclusivo
            if (end < start) continue
            return longArrayOf(start, end)
        }
        return null
    }

    private fun markDone(done: BooleanArray, start: Long, endInclusive: Long) {
        var index = (start / BLOCK_SIZE).toInt()
        while (index < done.size) {
            val blockEnd = minOf((index + 1).toLong() * BLOCK_SIZE, fileSize) - 1
            if (blockEnd <= endInclusive) {
                done[index] = true
            } else {
                break
            }
            index++
        }
    }

    /**
     * OP_FILESTATUS: <hash 16><count 2><bitmap ((count+7)/8)>
     * Il bitmap e' MSB-first: la prima parte e' il bit 0x80 del primo byte.
     */
    private fun parseFileStatus(payload: ByteArray): BooleanArray? {
        if (payload.size < 18) return null
        val count = readUInt16(payload, 16)
        if (count <= 0) return null
        val bitmapSize = (count + 7) / 8
        if (payload.size < 18 + bitmapSize) return null

        val parts = BooleanArray(count)
        for (i in 0 until count) {
            val byteIndex = 18 + i / 8
            val mask = 0x80 shr (i % 8)
            parts[i] = (payload[byteIndex].toInt() and mask) != 0
        }
        return parts
    }

    // ------------------------------------------------------------------ pacchetti

    private fun buildHello(): ByteArray {
        val body = ByteArrayOutputStream()
        body.w8(0x10)                 // Hash length (16 byte)
        body.write(clientHash)        // Hash del client (16 byte)
        body.w32(0L)                  // Client ID (0 finché non autenticato)
        body.w16(clientTcpPort)       // Porta TCP locale dichiarata (4662)
        body.w32(4L)                  // 4 Tag obbligatori

        // Tag 1: CT_NAME (0x01)
        val name = "UltimateMule".toByteArray(Charsets.UTF_8)
        body.w8(0x82)                 // Stringa con short tag
        body.w8(0x01)                 // CT_NAME
        body.w16(name.size)
        body.write(name)

        // Tag 2: CT_VERSION (0x11)
        body.w8(0x83)                 // Uint32 con short tag
        body.w8(0x11)                 // CT_VERSION
        body.w32(0x3CL)               // eDonkey v60

        // Tag 3: CT_PORT (0x0F)
        body.w8(0x88)                 // Uint16 con short tag
        body.w8(0x0F)                 // CT_PORT
        body.w16(clientTcpPort)

        // Tag 4: CT_EMULE_VERSION (0xFB) - Identifica il client come eMule 0.50a moderno
        body.w8(0x83)                 // Uint32 con short tag
        body.w8(0xFB.toInt())         // CT_EMULE_VERSION
        body.w32(0x00640080L)         // Magic version eMule 0.50a

        // 6 BYTE OBBLIGATORI RFC eMule a fine pacchetto
        body.w32(0L)                  // Server IP (0 = sconosciuto)
        body.w16(0)                   // Server Port

        return buildPacket(OP_HELLO, body.toByteArray())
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
                OP_HELLOANSWER -> return true
                OP_HELLO -> {
                    output.write(buildHelloAnswer())
                    output.flush()
                    return true
                }
                OP_FILEREQANSNOFIL -> return false
            }
        }
        return false
	}
    /**
     * OP_HELLOANSWER: <hash 16><ID 4><porta 2><tag count 4><tag set><server IP 4><server porta 2>.
     * Serve quando e' il peer a salutare per primo: senza risposta la connessione muore.
     */
    private fun buildHelloAnswer(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(clientHash)
        body.w32(0L)                  // client ID
        body.w16(clientTcpPort)
        body.w32(2L)                  // numero di tag (uint32)

        val name = "UltimateMule-Android".toByteArray(Charsets.UTF_8)
        body.w8(0x82)                 // string | nome = ID numerico
        body.w8(0x01)                 // CT_NAME
        body.w16(name.size)
        body.write(name)

        body.w8(0x83)
        body.w8(0x11)                 // CT_VERSION
        body.w32(0x3DL)

        body.w32(0L)                  // server IP (sconosciuto)
        body.w16(0)                   // server porta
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
        out.w32((payload.size + 1).toLong()) // lunghezza = opcode + payload
        out.w8(opcode)
        out.write(payload)
        return out.toByteArray()
    }

    private fun readPacket(input: InputStream): Ed2kPacket? {
        val protocol = input.read()
        if (protocol < 0) return null

        val length = readIntLe(input) ?: return null
        if (length < 1 || length > MAX_PACKET_SIZE) return null

        val body = readFully(input, length) ?: return null

        if (protocol == 0xD4) { // payload compresso zlib
            val plain = inflate(body) ?: return null
            if (plain.isEmpty()) return null
            return Ed2kPacket(plain[0].toInt() and 0xFF, plain.copyOfRange(1, plain.size))
        }
        if (protocol == 0xE3 || protocol == 0xC5 || protocol == 0x01) {
            return Ed2kPacket(body[0].toInt() and 0xFF, body.copyOfRange(1, body.size))
        }
        return null // protocollo sconosciuto: lo stream non e' piu' sincronizzabile
    }

    // -------------------------------------------------------------------- util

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
