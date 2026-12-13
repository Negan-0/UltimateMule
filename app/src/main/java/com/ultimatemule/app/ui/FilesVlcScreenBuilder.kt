package com.ultimatemule.app.ui

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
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
    lateinit var filesListContainer: LinearLayout

    fun build(activity: MainActivity): LinearLayout {
        lastEd2kSignature = ""
        lastCompletedCount = -1
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL

            // --- BOX 1: MOTORE EMULE ---
            activeEd2kBoxInFiles = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#1D283A"))
                setPadding(20, 16, 20, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 14)
                layoutParams = lp
            }

            activeEd2kBoxInFiles?.addView(TextView(activity).apply {
                text = "MOTORE EMULE (eD2K / KAD)"
                textSize = 12f
                setTextColor(Color.parseColor("#4ADE80"))
                setTypeface(null, Typeface.BOLD)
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

            addView(
                UiComponents.sectionTitle(
                    activity,
                    "Archivio File Completati"
                )
            )

            addView(UiComponents.compactButton(activity, "AGGIORNA ELENCO FILE", "#2563EB") {
                refreshFiles(activity)
            })

            filesListContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 10, 0, 0)
            }
            addView(filesListContainer)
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
                Toast.makeText(activity, "Avviato nel motore eMule (eD2K/KAD): ${res.title}", Toast.LENGTH_LONG).show()
            }
            GlobalSearchEngine.NetworkType.TORRENT -> {
                activeDownloadBoxInFiles?.visibility = View.VISIBLE
                activity.torrentEngine.startStream(res.actionPayload)
                Toast.makeText(activity, "Avviato nel motore BitTorrent: ${res.title}", Toast.LENGTH_LONG).show()
            }
            GlobalSearchEngine.NetworkType.IRC_XDCC -> {
                IrcScreenBuilder.startIrcAutomatedDownloadInBackground(activity, res.ircServer, res.ircChannel, res.ircBot, res.ircPack)
                Toast.makeText(activity, "Avviato nel motore mIRC XDCC: Pacchetto #${res.ircPack} da ${res.ircBot}", Toast.LENGTH_LONG).show()
            }
            else -> {}
        }
    }

    /**
     * Mostra solo i trasferimenti eMule non ancora completati;
     * quando un file finisce, passa automaticamente nell'Archivio File Completati.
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
            "${it.md4Hash}:${it.progressPercent}:${it.completed}:${it.error}:${it.statusText}:${it.speedKbps}"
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
    }

    fun refreshFiles(activity: MainActivity) {
        filesListContainer.removeAllViews()
        val base = File(UiComponents.getBaseMulePath(activity))
        val incomingFiles = File(base, "Incoming")
            .walkTopDown()
            .filter { it.isFile }
            .toList()

        val allFiles = incomingFiles
            .sortedByDescending { it.lastModified() }

        if (allFiles.isEmpty()) {
            filesListContainer.addView(UiComponents.infoLabel(activity, "Nessun file presente in Incoming."))
            return
        }

        allFiles.forEach { file ->
            val ext = file.extension.uppercase().ifBlank { "FILE" }

            val rowCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#1C212B"))
                setPadding(20, 16, 20, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 12)
                layoutParams = lp
            }

            rowCard.addView(TextView(activity).apply {
                text = "[$ext]  ${file.name}"
                textSize = 13f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            })

            rowCard.addView(TextView(activity).apply {
                text = "INCOMING  |  ${file.length() / 1024} KB"
                textSize = 11f
                setTextColor(Color.parseColor("#9CA3AF"))
                setPadding(0, 4, 0, 8)
            })

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            btnRow.addView(UiComponents.compactRowButton(activity, "APRI", "#16A34A", 1f) {
                UiComponents.openFileDirectly(activity, activity.vlcManager, file)
            })
            btnRow.addView(UiComponents.compactRowButton(activity, "ELIMINA", "#991B1B", 1f) {
                confirmAndDeleteFile(activity, file)
            })

            rowCard.addView(btnRow)
            filesListContainer.addView(rowCard)
        }
    }

    private fun confirmAndDeleteFile(activity: MainActivity, file: File) {
        AlertDialog.Builder(activity)
            .setTitle("Elimina File")
            .setMessage("Eliminare definitivamente:\n${file.name}?")
            .setPositiveButton("ELIMINA") { _, _ ->
                activity.vlcManager.stopAndDetach()
                if (file.delete()) Toast.makeText(activity, "Eliminato", Toast.LENGTH_SHORT).show()
                refreshFiles(activity)
            }
            .setNegativeButton("Annulla", null)
            .show()
    }
}
