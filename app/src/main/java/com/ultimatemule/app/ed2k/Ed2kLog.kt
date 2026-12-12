package com.ultimatemule.app.ed2k

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log di debug del download eD2K, scritto in un file di testo normale
 * cosi' lo puoi aprire e copiare con un file manager qualsiasi,
 * senza Android Studio. Il file viene creato accanto ai .part,
 * dentro la cartella Temp di UltimateMule, e si chiama ed2k_debug.log.
 */
object Ed2kLog {

    private const val MAX_LOG_BYTES = 2_000_000L

    @Volatile
    private var logFile: File? = null
    private val lock = Any()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** Chiamato da Ed2kPeerClient: ricava la cartella dal file .part. */
    fun init(partFile: File) {
        if (logFile != null) return
        synchronized(lock) {
            if (logFile != null) return
            try {
                val dir = partFile.parentFile ?: return
                if (!dir.exists()) dir.mkdirs()
                logFile = File(dir, "ed2k_debug.log")
                logFile?.appendText("---- nuovo avvio UltimateMule ----\n")
            } catch (_: Exception) {
                logFile = null
            }
        }
    }

    fun log(message: String) {
        val file = logFile ?: return
        try {
            synchronized(lock) {
                if (file.length() > MAX_LOG_BYTES) file.writeText("")
                file.appendText(fmt.format(Date()) + " " + message + "\n")
            }
        } catch (_: Exception) {
        }
    }

    fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
}
