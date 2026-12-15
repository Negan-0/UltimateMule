package com.ultimatemule.app.ed2k

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.media.AudioManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.ultimatemule.app.MainActivity

/**
 * FIX NOTIFY-1: notifica di fine download visiva + audio per TUTTI i motori
 * (eMule eD2K/KAD, mIRC XDCC, BitTorrent): "Superman completato" con suono.
 *
 * Due canali di notifica separati:
 *  - "download_completions" IMPORTANCE_HIGH con suono di sistema (audio+visiva);
 *  - il canale servizio P2PEngineService resta muto (non sveglia per ogni byte).
 *
 * Se il permesso POST_NOTIFICATIONS manca (Android 13+) la notifica non appare
 * ma il suono breve (ToneGenerator) parte comunque: l'utente sente che il file
 * e' finito anche a schermo spento. Fallisce silenzioso, mai crash.
 */
object DownloadNotifier {

    private const val CHANNEL_DONE = "download_completions"
    private const val NOTIF_DONE_BASE = 2000
    /** FIX IRC-8: canale separato per i messaggi privati IRC in arrivo. */
    private const val CHANNEL_IRC_PRIVATE = "irc_private_messages"
    private const val NOTIF_IRC_PRIVATE_BASE = 3000

    @Volatile
    private var appContext: Context? = null
    private var tone: ToneGenerator? = null
    private var notifySeq = 0

    /** Chiamato una volta in MainActivity.onCreate(). */
    fun init(context: Context) {
        appContext = context.applicationContext
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_DONE,
                    "Download completati",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifica con suono quando un file finisce di scaricare"
                    setSound(
                        android.provider.Settings.System.DEFAULT_NOTIFICATION_URI,
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    enableVibration(true)
                }
                manager.createNotificationChannel(channel)
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Da chiamare quando un file arriva davvero a destinazione (Incoming).
     * [engineLabel]: "eMule", "mIRC XDCC", "BitTorrent".
     */
    fun onCompleted(fileName: String, engineLabel: String) {
        val context = appContext ?: return
        // suono sempre (anche senza permesso notifiche)
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tone?.startTone(ToneGenerator.TONE_PROP_ACK, 300)
        } catch (_: Throwable) {
        }

        try {
            val intent = android.content.Intent(context, MainActivity::class.java)
            val pending = android.app.PendingIntent.getActivity(
                context, 0, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_DONE)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("$fileName completato")
                .setContentText("Download terminato ($engineLabel): tocca per aprire UltimateMule")
                .setAutoCancel(true)
                .setContentIntent(pending)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .build()
            val manager = context.getSystemService(NotificationManager::class.java)
            notifySeq = (notifySeq + 1) % 1000
            manager.notify(NOTIF_DONE_BASE + notifySeq, notification)
        } catch (_: Throwable) {
        }
    }

    /**
     * FIX IRC-8 (revisione mIRC): messaggio privato IRC in arrivo.
     * Canale separato da quello dei download (IMPORTANCE_DEFAULT: suona ma non
     * fa pop-up invadente), titolo col mittente: chi ti contatta si vede subito.
     * Toccando la notifica si apre l'app. Id stabile per nick: le notifiche dello
     * stesso mittente si aggiornano, non si accumulano (il contatore preciso sta
     * nel dialog /query).
     */
    fun onPrivateMessage(fromNick: String, text: String) {
        val context = appContext ?: return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_IRC_PRIVATE,
                    "Messaggi privati IRC",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Chi ti scrive in privato su IRC (query)"
                }
                manager.createNotificationChannel(channel)
            }

            val intent = android.content.Intent(context, MainActivity::class.java)
            val pending = android.app.PendingIntent.getActivity(
                context, 1, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_IRC_PRIVATE)
                .setSmallIcon(android.R.drawable.sym_def_app_icon)
                .setContentTitle("IRC: $fromNick ti ha scritto")
                .setContentText(text.take(120))
                .setAutoCancel(true)
                .setContentIntent(pending)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .build()
            val nickId = (fromNick.hashCode() and 0x7fffffff) % 500
            manager.notify(NOTIF_IRC_PRIVATE_BASE + nickId, notification)
        } catch (_: Throwable) {
        }
    }
}
