package com.ultimatemule.app.ed2k

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log di debug eD2K leggibile SENZA Android Studio.
 * I log finiscono in /storage/emulated/0/Download/UltimateMule/ed2k_*.log
 * (visibili da qualunque file manager, nessun permesso richiesto),
 * con fallback automatico in Android/data/com.ultimatemule.app/files/Logs/.
 */
object DownloadLogger {

    private val lock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val fileFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    @Volatile private var ready = false
    private var appContext: Context? = null
    private var mediaUri: Uri? = null
    private var fallbackFile: File? = null

    /** Chiamare una sola volta all'avvio, es. onCreate() del service. */
    fun init(context: Context) {
        synchronized(lock) {
            if (ready) return
            ready = true
            appContext = context.applicationContext
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "ed2k_${fileFmt.format(Date())}.log")
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/UltimateMule")
                }
                mediaUri = appContext?.contentResolver
                    ?.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            } catch (t: Throwable) {
                mediaUri = null
            }
            if (mediaUri == null) makeFallback()
            log("LOGGER AVVIATO - MediaStore=${mediaUri != null} - fallback=${fallbackFile?.absolutePath ?: "nessuno"}")
        }
    }

    /** Scrive una riga di log. */
    fun log(message: String) {
        if (!ready) return
        synchronized(lock) {
            val line = timeFmt.format(Date()) + "  " + message + "\n"
            val u = mediaUri
            val ctx = appContext
            if (u != null && ctx != null) {
                try {
                    ctx.contentResolver.openOutputStream(u, "wa")
                        ?.use { it.write(line.toByteArray(Charsets.UTF_8)) }
                    return
                } catch (t: Throwable) {
                    mediaUri = null   // MediaStore non utilizzabile: passa al fallback
                }
            }
            try {
                if (fallbackFile == null) makeFallback()
                fallbackFile?.appendText(line)
            } catch (t: Throwable) {
                // un log non deve mai mandare in crash l'app
            }
        }
    }

    /** Logga i primi [max] byte come esadecimale (per i pacchetti grezzi). */
    fun logHex(prefix: String, bytes: ByteArray, max: Int = 64) {
        if (!ready) return
        val sb = StringBuilder(prefix).append(" [").append(bytes.size).append(" byte] ")
        for (i in bytes.indices) {
            if (i >= max) { sb.append("..."); break }
            if (i > 0) sb.append(' ')
            sb.append(String.format("%02X", bytes[i]))
        }
        log(sb.toString())
    }

    private fun makeFallback() {
        try {
            val base = appContext?.getExternalFilesDir(null) ?: return
            val dir = File(base, "Logs")
            dir.mkdirs()
            fallbackFile = File(dir, "ed2k_download.log")
        } catch (t: Throwable) {
            fallbackFile = null
        }
    }
}
