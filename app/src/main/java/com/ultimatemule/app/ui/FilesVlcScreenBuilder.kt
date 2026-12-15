package com.ultimatemule.app.ui

import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.ultimatemule.app.MainActivity
import com.ultimatemule.app.ed2k.Ed2kKadManager
import com.ultimatemule.app.ed2k.Ed2kTransfer
import com.ultimatemule.app.search.GlobalSearchEngine
import com.ultimatemule.app.streaming.TorrentStreamState
import java.io.File

object FilesVlcScreenBuilder {

    var activeEd2kBoxInFiles: LinearLayout? = null
    lateinit var activeEd2kTitleInFiles: TextView
    lateinit var activeEd2kProgressInFiles: ProgressBar
    lateinit var activeEd2kPreviewHolder: LinearLayout

    /** Firma dell'ultimo elenco disegnato: evita di ricostruire le righe a ogni tick. */
    private var lastEd2kSignature = ""
    private var lastCompletedCount = -1

    var activeDownloadBoxInFiles: LinearLayout? = null
    lateinit var activeDownloadTitleInFiles: TextView
    lateinit var activeDownloadProgressInFiles: ProgressBar
    lateinit var activeDownloadPreviewHolderInFiles: LinearLayout

    fun build(activity: MainActivity): LinearLayout {
        lastEd2kSignature = ""
        lastCompletedCount = -1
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

            // --- BOX 2: MOTORE BITTORRENT ---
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
            activeDownloadPreviewHolderInFiles = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            val torrentCtrlRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            torrentCtrlRow.addView(UiComponents.compactRowButton(activity, "FERMA (MANTIENI)", "#374151", 1f) {
                activity.torrentEngine.stopKeepFiles()
                refreshFiles(activity)
            })
            torrentCtrlRow.addView(UiComponents.compactRowButton(activity, "ELIMINA CACHE", "#991B1B", 1f) {
                activity.torrentEngine.stopAndClearCache()
                activeDownloadPreviewHolderInFiles.removeAllViews()
                refreshFiles(activity)
            })

            activeDownloadBoxInFiles?.addView(activeDownloadTitleInFiles)
            activeDownloadBoxInFiles?.addView(activeDownloadProgressInFiles)
            activeDownloadBoxInFiles?.addView(activeDownloadPreviewHolderInFiles)
            activeDownloadBoxInFiles?.addView(torrentCtrlRow)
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
            if (::activeEd2kProgressInFiles.isInitialized) {
                activeEd2kProgressInFiles.progress = 0
            }
            if (lastEd2kSignature.isNotEmpty()) {
                lastEd2kSignature = ""
                activeEd2kPreviewHolder.removeAllViews()
            }
            return
        }

        val countActive = pendingTransfers.count { it.error == null }
        val totalSpeed = pendingTransfers.sumOf { it.speedKbps }

        activeEd2kTitleInFiles.text = if (countActive > 0) {
            "Download attivi: $countActive | Velocità totale: $totalSpeed KB/s"
        } else {
            "${pendingTransfers.size} file in elenco: in pausa o in attesa"
        }

        if (::activeEd2kProgressInFiles.isInitialized) {
            val active = pendingTransfers.firstOrNull { it.error == null }
            activeEd2kProgressInFiles.progress = active?.progressPercent ?: 0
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
                if (transfer.error == null) {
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

            if (partFile.exists() && partFile.length() > 0L) {
                buttons.addView(UiComponents.compactRowButton(activity, "ANTEPRIMA VLC", "#0284C7", 1f) {
                    UiComponents.openFullscreenVlcDialog(activity, activity.vlcManager, partFile)
                })
            }

            // FIX EMULE-2: pulsante per-file: "PAUSA" appena parte; dopo il tap diventa
            // "RIPRENDI" e la ripresa parte dai blocchi gia' completati (FIX EMULE-1).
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
                activeDownloadPreviewHolderInFiles.removeAllViews()
            }

            is TorrentStreamState.Buffering -> {
                val title = state.torrentTitle.ifBlank { "Torrent in corso" }
                activeDownloadTitleInFiles.text =
                    "$title\n${state.statusText} | ${state.downloadSpeedKbps} KB/s | Peer: ${state.peers}"
                activeDownloadProgressInFiles.progress = state.progressPercent
                activeDownloadPreviewHolderInFiles.removeAllViews()
            }

            is TorrentStreamState.Ready -> {
                val title = state.torrentTitle.ifBlank { state.videoFile.name }
                activeDownloadTitleInFiles.text = "Pronto: $title"
                activeDownloadProgressInFiles.progress = 100
                activeDownloadPreviewHolderInFiles.removeAllViews()
                activeDownloadPreviewHolderInFiles.addView(
                    UiComponents.compactButton(activity, "APRI FILE", "#16A34A") {
                        UiComponents.openFullscreenVlcDialog(activity, activity.vlcManager, state.videoFile)
                    }
                )
                refreshFiles(activity)
            }

            is TorrentStreamState.Error -> {
                activeDownloadTitleInFiles.text = "Errore: ${state.message}"
                activeDownloadPreviewHolderInFiles.removeAllViews()
            }
        }
    }

    fun refreshFiles(activity: MainActivity) {
        ArchiveScreenBuilder.refreshFiles(activity)
    }
}
