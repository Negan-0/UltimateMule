package com.ultimatemule.app.ui

import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.ultimatemule.app.MainActivity
import com.ultimatemule.app.ed2k.Ed2kKadManager
import com.ultimatemule.app.ed2k.Ed2kTransfer
import com.ultimatemule.app.irc.IrcXdccEngine
import com.ultimatemule.app.search.GlobalSearchEngine
import com.ultimatemule.app.streaming.TorrentStreamState
import java.io.File

/**
 * Scheda DOWNLOAD: tutti i trasferimenti di TUTTI i motori, con le stesse
 * caratteristiche per ognuno (come ha chiesto l'utente):
 *   - eMule (eD2K/KAD): riga per file con PAUSA -> RIPRENDI + ANTEPRIMA VLC;
 *   - mIRC XDCC: i download DCC arrivano QUI (non piu' solo nella scheda mIRC)
 *     con PAUSA -> RIPRENDI + ANTEPRIMA sul .part durante il download;
 *   - BitTorrent: PAUSA -> RIPRENDI (pezzi conservati) + ANTEPRIMA sul file
 *     che cresce nella cartella di salvataggio.
 *
 * FIX DCC-SCHEDA-1: i download DCC di mIRC finiscono in questa scheda e si
 * osservano da IrcXdccEngine.dccTransfers (StateFlow pubblica dell'engine).
 * FIX TORRENT-RIGA-1: anche il torrent ha la sua riga con pausa/ripresa:
 * prima c'era solo il pulsante globale "FERMA (MANTIENI)" che toglieva tutto.
 * FIX ANTEPRIMA-3MOTORI: ANTEPRIMA VLC per tutti: eMule (.part), mIRC (.part)
 * e Torrent (file che cresce): stesso pulsante, stesso dialog a tutto schermo.
 */
object FilesVlcScreenBuilder {

    var activeEd2kBoxInFiles: LinearLayout? = null
    lateinit var activeEd2kTitleInFiles: TextView
    lateinit var activeEd2kPreviewHolder: LinearLayout

    /** Firma dell'ultimo elenco disegnato: evita di ricostruire le righe a ogni tick. */
    private var lastEd2kSignature = ""
    private var lastCompletedCount = -1

    var activeDownloadBoxInFiles: LinearLayout? = null
    lateinit var activeDownloadTitleInFiles: TextView
    lateinit var activeDownloadProgressInFiles: ProgressBar

    // FIX DCC-SCHEDA-1: sezione dedicata ai download mIRC XDCC
    var activeDccBoxInFiles: LinearLayout? = null
    lateinit var activeDccTitleInFiles: TextView
    lateinit var activeDccPreviewHolder: LinearLayout
    private var lastDccSignature = ""

    // FIX TORRENT-RIGA-1: contenitore riga torrent (pausa/riprendi/anteprima)
    lateinit var activeTorrentPreviewHolder: LinearLayout
    private var lastTorrentSignature = ""

    fun build(activity: MainActivity): LinearLayout {
        lastEd2kSignature = ""
        lastCompletedCount = -1
        lastDccSignature = ""
        lastTorrentSignature = ""
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL

            // --- BOX 1: MOTORE EMULE ---
            activeEd2kBoxInFiles = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(android.graphics.Color.parseColor("#1D283A"))
                setPadding(20, 16, 20, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 14)
                layoutParams = lp
            }

            activeEd2kBoxInFiles?.addView(android.widget.TextView(activity).apply {
                text = "MOTORE EMULE (eD2K / KAD)"
                textSize = 12f
                setTextColor(android.graphics.Color.parseColor("#4ADE80"))
                setTypeface(null, android.graphics.Typeface.BOLD)
            })

            activeEd2kTitleInFiles = UiComponents.infoLabel(activity, "Nessun trasferimento eMule attivo.")
            activeEd2kPreviewHolder = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            val ed2kCtrlRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            ed2kCtrlRow.addView(UiComponents.compactRowButton(activity, "PAUSA TUTTI (.PART OK)", "#374151", 1f) {
                Ed2kKadManager.pauseAllDownloads()
                refreshFiles(activity)
            })
            ed2kCtrlRow.addView(UiComponents.compactRowButton(activity, "RIPRENDI TUTTI", "#16A34A", 1f) {
                val base = File(UiComponents.getBaseMulePath(activity))
                val tempDir = File(base, "Temp").apply { mkdirs() }
                val incomingDir = File(base, "Incoming").apply { mkdirs() }
                Ed2kKadManager.transfers.value
                    .filter { it.paused && !it.completed }
                    .forEach { activity.ed2kManager.resumeTransfer(it.md4Hash, tempDir, incomingDir) }
                refreshFiles(activity)
            })
            ed2kCtrlRow.addView(UiComponents.compactRowButton(activity, "ELIMINA TUTTI", "#991B1B", 1f) {
                Ed2kKadManager.removeAllTransfers(deletePart = true)
                lastEd2kSignature = ""
                activeEd2kPreviewHolder.removeAllViews()
                refreshFiles(activity)
            })

            activeEd2kBoxInFiles?.addView(activeEd2kTitleInFiles)
            activeEd2kBoxInFiles?.addView(activeEd2kPreviewHolder)
            activeEd2kBoxInFiles?.addView(ed2kCtrlRow)
            addView(activeEd2kBoxInFiles)

            // --- BOX 2: MOTORE mIRC XDCC (FIX DCC-SCHEDA-1) ---
            activeDccBoxInFiles = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(android.graphics.Color.parseColor("#2A1F32"))
                setPadding(20, 16, 20, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 14)
                layoutParams = lp
            }

            activeDccBoxInFiles?.addView(android.widget.TextView(activity).apply {
                text = "MOTORE mIRC XDCC (Download DCC)"
                textSize = 12f
                setTextColor(android.graphics.Color.parseColor("#E879F9"))
                setTypeface(null, android.graphics.Typeface.BOLD)
            })

            activeDccTitleInFiles = UiComponents.infoLabel(activity, "Nessun download mIRC XDCC attivo.")
            activeDccPreviewHolder = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            activeDccBoxInFiles?.addView(activeDccTitleInFiles)
            activeDccBoxInFiles?.addView(activeDccPreviewHolder)
            addView(activeDccBoxInFiles)

            // --- BOX 3: MOTORE BITTORRENT ---
            activeDownloadBoxInFiles = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(android.graphics.Color.parseColor("#182232"))
                setPadding(20, 16, 20, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 14)
                layoutParams = lp
            }

            activeDownloadBoxInFiles?.addView(android.widget.TextView(activity).apply {
                text = "MOTORE BITTORRENT (DHT / MAGNET)"
                textSize = 12f
                setTextColor(android.graphics.Color.parseColor("#38BDF8"))
                setTypeface(null, android.graphics.Typeface.BOLD)
            })

            activeDownloadTitleInFiles = UiComponents.infoLabel(activity, "Nessun download BitTorrent attivo.")
            activeDownloadProgressInFiles = ProgressBar(
                activity,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                progress = 0
            }
            // FIX TORRENT-RIGA-1: righe del torrent con pausa/riprendi/anteprima
            activeTorrentPreviewHolder = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            activeDownloadBoxInFiles?.addView(activeDownloadTitleInFiles)
            activeDownloadBoxInFiles?.addView(activeDownloadProgressInFiles)
            activeDownloadBoxInFiles?.addView(activeTorrentPreviewHolder)
            addView(activeDownloadBoxInFiles)
        }
    }

    fun dispatchDownload(activity: MainActivity, res: GlobalSearchEngine.SearchResult) {
        val baseDir = File(UiComponents.getBaseMulePath(activity))
        val tempDir = File(baseDir, "Temp").apply { mkdirs() }
        val incomingDir = File(baseDir, "Incoming").apply { mkdirs() }

        when (res.network) {
            GlobalSearchEngine.NetworkType.ED2K_KAD -> {
                activeEd2kBoxInFiles?.visibility = View.VISIBLE
                activity.ed2kManager.startEd2kDownload(
                    ed2kLink = res.actionPayload,
                    tempDir = tempDir,
                    incomingDir = incomingDir
                )
                android.widget.Toast.makeText(activity, "Avviato nel motore eMule (eD2K/KAD): ${res.title}", android.widget.Toast.LENGTH_LONG).show()
            }
            GlobalSearchEngine.NetworkType.TORRENT -> {
                activeDownloadBoxInFiles?.visibility = View.VISIBLE
                activity.torrentEngine.startStream(res.actionPayload)
                android.widget.Toast.makeText(activity, "Avviato nel motore BitTorrent: ${res.title}", android.widget.Toast.LENGTH_LONG).show()
            }
            GlobalSearchEngine.NetworkType.IRC_XDCC -> {
                // FIX DCC-SCHEDA-1: il download mIRC finisce qui in questa scheda
                activeDccBoxInFiles?.visibility = View.VISIBLE
                IrcScreenBuilder.startIrcAutomatedDownloadInBackground(activity, res.ircServer, res.ircChannel, res.ircBot, res.ircPack)
                android.widget.Toast.makeText(activity, "Avviato nel motore mIRC XDCC: Pacchetto #${res.ircPack} da ${res.ircBot}", android.widget.Toast.LENGTH_LONG).show()
            }
            else -> {}
        }
    }

    /**
     * Mostra solo i trasferimenti eMule non ancora completati;
     * quando un file finisce, sparisce da qui e aggiorna la scheda Archivio.
     */
    fun updateEd2kTransfers(activity: MainActivity, list: List<Ed2kTransfer>) {
        val completedCount = list.count { it.completed }
        if (completedCount != lastCompletedCount) {
            lastCompletedCount = completedCount
            refreshFiles(activity)
        }

        val pendingTransfers = list.filter { !it.completed }

        if (pendingTransfers.isEmpty()) {
            activeEd2kTitleInFiles.text = "Nessun trasferimento eMule attivo."
            if (lastEd2kSignature.isNotEmpty()) {
                lastEd2kSignature = ""
                activeEd2kPreviewHolder.removeAllViews()
            }
            return
        }

        val countActive = pendingTransfers.count { it.error == null && !it.paused }
        val totalSpeed = pendingTransfers.sumOf { it.speedKbps }

        activeEd2kTitleInFiles.text = if (countActive > 0) {
            "Download attivi: $countActive | Velocità totale: $totalSpeed KB/s"
        } else {
            "${pendingTransfers.size} file in elenco: in pausa o in attesa"
        }

        val signature = pendingTransfers.joinToString("|") {
            "${it.md4Hash}:${it.progressPercent}:${it.completed}:${it.paused}:${it.error}:${it.statusText}:${it.speedKbps}"
        }
        if (signature == lastEd2kSignature) return
        lastEd2kSignature = signature

        activeEd2kPreviewHolder.removeAllViews()
        pendingTransfers.forEach { transfer ->
            val partFile = transfer.partFile

            val label = buildString {
                append(transfer.fileName)
                append("\nStato: ")
                append(transfer.statusText)
                if (transfer.error == null && !transfer.paused) {
                    append(" | ${transfer.speedKbps} KB/s | Fonti: ${transfer.activeSources}")
                }
            }

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 8, 0, 8)
            }
            row.addView(UiComponents.infoLabel(activity, label))

            val downloadProgress = ProgressBar(
                activity,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                progress = transfer.progressPercent
            }
            row.addView(downloadProgress)

            val buttons = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            // FIX ANTEPRIMA-3MOTORI: eMule col .part che cresce
            if (partFile.exists() && partFile.length() > 0L) {
                buttons.addView(UiComponents.compactRowButton(activity, "ANTEPRIMA VLC", "#0284C7", 1f) {
                    UiComponents.openFullscreenVlcDialog(activity, activity.vlcManager, partFile)
                })
            }

            // PAUSA appena parte; dopo il tap diventa RIPRENDI e la ripresa
            // parte dai blocchi gia' completati (FIX EMULE-1/2).
            if (transfer.paused) {
                buttons.addView(UiComponents.compactRowButton(activity, "RIPRENDI", "#16A34A", 1f) {
                    val base = File(UiComponents.getBaseMulePath(activity))
                    activity.ed2kManager.resumeTransfer(
                        transfer.md4Hash,
                        File(base, "Temp").apply { mkdirs() },
                        File(base, "Incoming").apply { mkdirs() }
                    )
                })
            } else if (!transfer.completed && transfer.error == null) {
                buttons.addView(UiComponents.compactRowButton(activity, "PAUSA", "#374151", 1f) {
                    Ed2kKadManager.pauseTransfer(transfer.md4Hash)
                    refreshFiles(activity)
                })
            }

            buttons.addView(UiComponents.compactRowButton(activity, "RIMUOVI", "#991B1B", 1f) {
                Ed2kKadManager.removeTransfer(transfer.md4Hash, deletePart = false)
                refreshFiles(activity)
            })

            row.addView(buttons)
            activeEd2kPreviewHolder.addView(row)
        }
    }

    // =========================================================================
    // FIX DCC-SCHEDA-1: download mIRC XDCC nella scheda Download, con la
    // stessa struttura delle righe eMule: PAUSA -> RIPRENDI + ANTEPRIMA.
    // =========================================================================
    fun updateDccTransfers(activity: MainActivity) {
        val engine = activity.ircEngine
        if (!::activeDccTitleInFiles.isInitialized) return

        val transfers = engine?.let { IrcXdccEngine.dccTransfers.value } ?: emptyList()

        if (transfers.isEmpty()) {
            activeDccTitleInFiles.text = "Nessun download mIRC XDCC attivo."
            if (lastDccSignature.isNotEmpty()) {
                lastDccSignature = ""
                activeDccPreviewHolder.removeAllViews()
            }
            return
        }

        val activeCount = transfers.count { !it.paused && !it.completed && it.error == null }
        activeDccTitleInFiles.text = if (activeCount > 0) {
            "Download mIRC attivi: $activeCount | totale righe: ${transfers.size}"
        } else {
            "${transfers.size} pacchetti in elenco (in pausa/completati)"
        }

        val signature = transfers.joinToString("|") {
            "${it.id}:${it.receivedBytes}:${it.totalBytes}:${it.speedKbps}:${it.paused}:${it.completed}:${it.error}:${it.statusText}"
        }
        if (signature == lastDccSignature) return
        lastDccSignature = signature

        activeDccPreviewHolder.removeAllViews()
        transfers.forEach { transfer ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 8, 0, 8)
            }

            val pct = if (transfer.totalBytes > 0) {
                ((transfer.receivedBytes * 100) / transfer.totalBytes).toInt()
            } else 0

            row.addView(UiComponents.infoLabel(activity, buildString {
                append(transfer.fileName)
                append("\nBot: ")
                append(transfer.botNick)
                append(" | ")
                append(transfer.statusText)
                if (!transfer.paused && !transfer.completed && transfer.error == null) {
                    append(" | ${transfer.speedKbps} KB/s")
                }
            }))

            val downloadProgress = ProgressBar(
                activity,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                progress = pct
            }
            row.addView(downloadProgress)

            val buttons = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            // FIX ANTEPRIMA-3MOTORI: anteprima sul .part del download DCC
            val partForPreview = transfer.partFile
            if (!transfer.completed && partForPreview != null && partForPreview.exists() && partForPreview.length() > 0L) {
                buttons.addView(UiComponents.compactRowButton(activity, "ANTEPRIMA VLC", "#0284C7", 1f) {
                    UiComponents.openFullscreenVlcDialog(activity, activity.vlcManager, partForPreview)
                })
            }

            if (transfer.completed) {
                transfer.finalFile?.let { final ->
                    if (final.exists()) {
                        buttons.addView(UiComponents.compactRowButton(activity, "APRI COMPLETO", "#2563EB", 1f) {
                            UiComponents.openFileDirectly(activity, activity.vlcManager, final)
                        })
                    }
                }
            } else if (transfer.paused || transfer.error != null) {
                // FIX IRC-DCC2/3: RIPRENDI visibile quando in pausa o in errore
                buttons.addView(UiComponents.compactRowButton(activity, "RIPRENDI", "#16A34A", 1f) {
                    activity.ircEngine?.resumeDccDownload(transfer.id)
                })
            } else {
                buttons.addView(UiComponents.compactRowButton(activity, "PAUSA", "#374151", 1f) {
                    activity.ircEngine?.pauseDccDownload(transfer.id)
                })
            }

            buttons.addView(UiComponents.compactRowButton(activity, "RIMUOVI", "#991B1B", 1f) {
                activity.ircEngine?.removeDccDownload(transfer.id, deletePart = false)
            })

            row.addView(buttons)
            activeDccPreviewHolder.addView(row)
        }
    }

    fun updateTorrentState(
        activity: MainActivity,
        state: TorrentStreamState
    ) {
        TorrentScreenBuilder.updateTorrentUi(
            activity,
            state
        )

        if (!::activeDownloadTitleInFiles.isInitialized || !::activeDownloadProgressInFiles.isInitialized) {
            return
        }

        when (state) {
            is TorrentStreamState.Idle -> {
                activeDownloadTitleInFiles.text = "Nessun download BitTorrent attivo."
                activeDownloadProgressInFiles.progress = 0
                if (lastTorrentSignature.isNotEmpty()) {
                    lastTorrentSignature = ""
                    activeTorrentPreviewHolder.removeAllViews()
                }
            }

            is TorrentStreamState.Buffering -> {
                val title = state.torrentTitle.ifBlank { "Torrent in corso" }
                activeDownloadTitleInFiles.text =
                    "$title\n${state.statusText} | ${state.downloadSpeedKbps} KB/s | Peer: ${state.peers}"
                activeDownloadProgressInFiles.progress = state.progressPercent
                updateTorrentRow(activity, title, state.progressPercent, state.downloadSpeedKbps, state.peers)
            }

            is TorrentStreamState.Ready -> {
                val title = state.torrentTitle.ifBlank { state.videoFile.name }
                activeDownloadTitleInFiles.text = "Pronto: $title"
                activeDownloadProgressInFiles.progress = 100
                updateTorrentRowCompleted(activity, title, state.videoFile)
                refreshFiles(activity)
            }

            is TorrentStreamState.Error -> {
                activeDownloadTitleInFiles.text = "Errore: ${state.message}"
                if (lastTorrentSignature.isNotEmpty()) {
                    lastTorrentSignature = ""
                    activeTorrentPreviewHolder.removeAllViews()
                }
            }
        }
    }

    /**
     * FIX TORRENT-RIGA-1: riga del torrent con PAUSA -> RIPRENDI + ANTEPRIMA,
     * come le righe eMule e mIRC. Il pulsante cambia testo e colore in base
     * allo stato: verde RIPRENDI quando e' in pausa, grigio PAUSA quando scarica.
     */
    private fun updateTorrentRow(
        activity: MainActivity,
        title: String,
        progressPercent: Int,
        speedKbps: Int,
        peers: Int
    ) {
        if (!::activeTorrentPreviewHolder.isInitialized) return
        val isPaused = activity.torrentEngine.isTorrentPausedByUser()

        val signature = "row:$title:$progressPercent:$speedKbps:$peers:$isPaused"
        if (signature == lastTorrentSignature) return
        lastTorrentSignature = signature

        activeTorrentPreviewHolder.removeAllViews()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
        }
        row.addView(
            UiComponents.infoLabel(
                activity,
                "$title\n${if (isPaused) "In pausa: i pezzi scaricati restano sul disco" else "In download: $speedKbps KB/s | Peer: $peers"}"
            )
        )

        val downloadProgress = ProgressBar(
            activity,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = progressPercent
        }
        row.addView(downloadProgress)

        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        // FIX ANTEPRIMA-3MOTORI: anteprima sul file che cresce (pezzi iniziali
        // sequenziali gia' presenti: si guarda come con eMule).
        val previewFile = activity.torrentEngine.getCurrentVideoFileForPreview()
        if (previewFile != null) {
            buttons.addView(UiComponents.compactRowButton(activity, "ANTEPRIMA VLC", "#0284C7", 1f) {
                UiComponents.openFullscreenVlcDialog(activity, activity.vlcManager, previewFile)
            })
        }

        if (isPaused) {
            buttons.addView(UiComponents.compactRowButton(activity, "RIPRENDI", "#16A34A", 1f) {
                activity.torrentEngine.resumeCurrentTorrent()
            })
        } else {
            buttons.addView(UiComponents.compactRowButton(activity, "PAUSA", "#374151", 1f) {
                activity.torrentEngine.pauseCurrentTorrent()
            })
        }

        row.addView(buttons)
        activeTorrentPreviewHolder.addView(row)
    }

    /** Riga del torrent completato: file pronto in Incoming, pulsante APRI. */
    private fun updateTorrentRowCompleted(activity: MainActivity, title: String, videoFile: File) {
        if (!::activeTorrentPreviewHolder.isInitialized) return
        val signature = "done:$title:${videoFile.length()}"
        if (signature == lastTorrentSignature) return
        lastTorrentSignature = signature

        activeTorrentPreviewHolder.removeAllViews()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val sizeMb = videoFile.length() / (1024 * 1024)
        row.addView(
            UiComponents.infoLabel(
                activity,
                "$title\nCompletato: file pronto ($sizeMb MB)"
            )
        )
        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttons.addView(UiComponents.compactRowButton(activity, "APRI FILE", "#16A34A", 1f) {
            UiComponents.openFileDirectly(activity, activity.vlcManager, videoFile)
        })
        row.addView(buttons)
        activeTorrentPreviewHolder.addView(row)
    }

    fun refreshFiles(activity: MainActivity) {
        ArchiveScreenBuilder.refreshFiles(activity)
    }
}
