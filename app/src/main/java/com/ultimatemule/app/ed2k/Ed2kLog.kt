package com.ultimatemule.app.ed2k

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log di debug eD2K/KAD su file di testo normale, leggibile con un
 * file manager qualsiasi (niente Android Studio).
 * Tutto finisce in UNICO file nella RADICE di UltimateMule:
 *   /storage/emulated/0/UltimateMule/ed2k_debug.log
 * (se hai cambiato la cartella base nelle impostazioni, e' li').
 * Si azzera da solo se supera 2 MB.
 */
object Ed2kLog {

    private const val MAX_LOG_BYTES = 2_000_000L

    @Volatile
    private var logFile: File? = null
    private val lock = Any()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** Chiamato da Ed2kPeerClient: da Temp/<nome>.part risale alla radice. */
    fun init(partFile: File) {
        val base = partFile.parentFile?.parentFile ?: partFile.parentFile ?: return
        initDir(base)
    }

    /** Chiamato da Ed2kKadManager/KadClient: da Config risale alla radice. */
    fun initDir(dir: File) {
        if (logFile != null) return
        synchronized(lock) {
            if (logFile != null) return
            try {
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
