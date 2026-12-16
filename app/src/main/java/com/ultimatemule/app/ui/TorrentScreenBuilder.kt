package com.ultimatemule.app.ui

import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.ultimatemule.app.MainActivity
import com.ultimatemule.app.streaming.TorrentStreamState

/**
 * Scheda Torrent con PAUSA / RIPRENDI / ANTEPRIMA per il download in corso
 * (come eMule e mIRC): i tre motori hanno ora le stesse caratteristiche.
 */
object TorrentScreenBuilder {

    lateinit var torrentStatusText: TextView
    lateinit var torrentProgressBar: ProgressBar
    lateinit var torrentPreviewContainer: LinearLayout

    fun build(activity: MainActivity): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL

            addView(UiComponents.sectionTitle(activity, "Aggiungi Link Magnet / URL .torrent / InfoHash"))
            val directInput = UiComponents.styledEditText(activity, "").apply {
                hint = "magnet:?xt=urn:btih:... oppure URL .torrent"
                minLines = 2
            }
            addView(directInput)

            addView(UiComponents.compactButton(activity, "AVVIA SCARICAMENTO TORRENT", "#0284C7") {
                val input = directInput.text.toString().trim()
                if (input.isNotEmpty()) {
                    FilesVlcScreenBuilder.activeDownloadBoxInFiles?.visibility = View.VISIBLE
                    activity.torrentEngine.startStream(input)
                    Toast.makeText(activity, "Scaricamento BitTorrent avviato!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(activity, "Inserisci un link Magnet o Torrent", Toast.LENGTH_SHORT).show()
                }
            })

            addView(UiComponents.sectionTitle(activity, "Stato Motore BitTorrent"))

            val statusCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#182232"))
                setPadding(20, 16, 20, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 14)
                layoutParams = lp
            }

            statusCard.addView(TextView(activity).apply {
                text = "MOTORE BITTORRENT (DHT / MAGNET)"
                textSize = 12f
                setTextColor(Color.parseColor("#38BDF8"))
                setTypeface(null, Typeface.BOLD)
            })

            torrentStatusText = UiComponents.infoLabel(activity, "Nessun download BitTorrent attivo.")
            torrentProgressBar = ProgressBar(
                activity,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                progress = 0
            }
            torrentPreviewContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            // FIX TORRENT-PAUSA-1: pulsanti PAUSA <-> RIPRENDI per il download
            // corrente (i pezzi scaricati restano: si prosegue dal punto esatto)
            val pauseResumeRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            pauseResumeRow.addView(UiComponents.compactRowButton(activity, "PAUSA DOWNLOAD", "#374151", 1f) {
                activity.torrentEngine.pauseCurrentTorrent()
                Toast.makeText(activity, "Download in pausa: i pezzi restano sul disco", Toast.LENGTH_SHORT).show()
                // il ridisegno avviene al prossimo stato del motore
            })
            pauseResumeRow.addView(UiComponents.compactRowButton(activity, "RIPRENDI", "#16A34A", 1f) {
                activity.torrentEngine.resumeCurrentTorrent()
                Toast.makeText(activity, "Download ripreso dal punto esatto", Toast.LENGTH_SHORT).show()
            })
            // FIX ANTEPRIMA-3MOTORI: anteprima del file che cresce
            pauseResumeRow.addView(UiComponents.compactRowButton(activity, "ANTEPRIMA VLC", "#0284C7", 1f) {
                val previewFile = activity.torrentEngine.getCurrentVideoFileForPreview()
                if (previewFile != null) {
                    UiComponents.openFullscreenVlcDialog(activity, activity.vlcManager, previewFile)
                } else {
                    Toast.makeText(activity, "File ancora a 0 byte, attendi qualche secondo.", Toast.LENGTH_SHORT).show()
                }
            })
            statusCard.addView(pauseResumeRow)

            val ctrlRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            ctrlRow.addView(UiComponents.compactRowButton(activity, "FERMA (MANTIENI)", "#374151", 1f) {
                activity.torrentEngine.stopKeepFiles()
            })
            ctrlRow.addView(UiComponents.compactRowButton(activity, "ELIMINA CACHE", "#991B1B", 1f) {
                activity.torrentEngine.stopAndClearCache()
                torrentPreviewContainer.removeAllViews()
            })

            statusCard.addView(torrentStatusText)
            statusCard.addView(torrentProgressBar)
            statusCard.addView(torrentPreviewContainer)
            statusCard.addView(ctrlRow)
            addView(statusCard)
        }
    }

    fun updateTorrentUi(
        activity: MainActivity,
        state: TorrentStreamState
    ) {
        when (state) {
            is TorrentStreamState.Idle -> {
                torrentStatusText.text = "Nessun download BitTorrent attivo."
                torrentProgressBar.progress = 0
                torrentPreviewContainer.removeAllViews()
            }

            is TorrentStreamState.Buffering -> {
                val title = state.torrentTitle.ifBlank { "Torrent in corso" }
                torrentProgressBar.progress = state.progressPercent
                val pausedLabel = if (activity.torrentEngine.isTorrentPausedByUser()) {
                    "IN PAUSA (premi RIPRENDI: nessun pezzo si riscarica)"
                } else {
                    "${state.statusText} | ${state.downloadSpeedKbps} KB/s | Peer: ${state.peers}"
                }
                torrentStatusText.text = "$title\n$pausedLabel"
            }

            is TorrentStreamState.Ready -> {
                val title = state.torrentTitle.ifBlank { state.videoFile.name }
                torrentProgressBar.progress = 100
                torrentStatusText.text = "Completato: $title"
                torrentPreviewContainer.removeAllViews()
                torrentPreviewContainer.addView(
                    UiComponents.compactButton(
                        activity,
                        "APRI FILE",
                        "#16A34A"
                    ) {
                        UiComponents.openFileDirectly(
                            activity,
                            activity.vlcManager,
                            state.videoFile
                        )
                    }
                )
            }

            is TorrentStreamState.Error -> {
                torrentStatusText.text = "Errore: ${state.message}"
                torrentPreviewContainer.removeAllViews()
            }
        }
    }
}
