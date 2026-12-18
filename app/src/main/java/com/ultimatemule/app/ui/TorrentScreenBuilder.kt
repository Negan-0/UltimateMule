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
 * Scheda Torrent: i bottoni di controllo NON sono piu' fissi.
 * FIX BOTTONE-3-2-1: appaiono SOLO quando parte un download:
 *   - PAUSA (arancione) <-> RIPRENDI (bottone mutabile);
 *   - ANTEPRIMA (blu): apre la preview se il file ha pezzi, altrimenti toast;
 *   - ELIMINA (rosso): dialog di conferma col NOME DEL FILE (estensione inclusa);
 *     OK = cancella il file, pulisce la cache, interrompe il download.
 * FIX BOTTONE-3-2-2: a download COMPLETO restano 2 soli bottoni:
 *   APRI (verde) + ELIMINA (rosso): ANTEPRIMA sparisce (il file e' completo).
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
            // FIX BOTTONE-3-2-1: contenitore VUOTO all'avvio: nessun bottone
            // fisso. I bottoni appaiono solo a download partito (updateTorrentUi).
            torrentPreviewContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            statusCard.addView(torrentStatusText)
            statusCard.addView(torrentProgressBar)
            statusCard.addView(torrentPreviewContainer)
            addView(statusCard)
        }
    }

    fun updateTorrentUi(
        activity: MainActivity,
        state: TorrentStreamState
    ) {
        if (!::torrentStatusText.isInitialized) return
        when (state) {
            is TorrentStreamState.Idle -> {
                torrentStatusText.text = "Nessun download BitTorrent attivo."
                torrentProgressBar.progress = 0
                torrentPreviewContainer.removeAllViews()
            }

            is TorrentStreamState.Buffering -> {
                val title = state.torrentTitle.ifBlank { "Torrent in corso" }
                torrentProgressBar.progress = state.progressPercent
                // FIX INDICATORI-1 (richiesta utente): accanto allo stato la
                // VELOCITA' di download, poi l'AVANZAMENTO percentuale, infine
                // i PEER: "Scaricamento BitTorrent... | Velocità: X KB/s |
                // Avanzamento: Y% | Peer: N".
                val pausedLabel = if (activity.torrentEngine.isTorrentPausedByUser()) {
                    "IN PAUSA (premi RIPRENDI: nessun pezzo si riscarica) | Avanzamento: ${state.progressPercent}%"
                } else {
                    "${state.statusText} | Velocità: ${state.downloadSpeedKbps} KB/s | " +
                        "Avanzamento: ${state.progressPercent}% | Peer: ${state.peers}"
                }
                torrentStatusText.text = "$title\n$pausedLabel"
                // FIX BOTTONE-3-2-1: i 3 bottoni vivono qui e si ridisegnano
                // solo quando cambia lo stato (pausa/avvio), non a ogni tick.
                TorrentRowUi.renderActiveRow(activity, torrentPreviewContainer, title)
            }

            is TorrentStreamState.Ready -> {
                // FIX SPARISCE-COMPLETO-1 (richiesta utente): a download
                // completato la scheda Torrent NON mostra piu' nulla del file:
                // i pulsanti appaiono SOLO quando un file e' in download. Il
                // file completato sta in Incoming/ e si apre dalla scheda
                // File/Archivio. Qui si torna allo stato "nessun download".
                torrentStatusText.text = "Nessun download BitTorrent attivo."
                torrentProgressBar.progress = 0
                torrentPreviewContainer.removeAllViews()
            }

            is TorrentStreamState.Error -> {
                torrentStatusText.text = "Errore: ${state.message}"
                torrentPreviewContainer.removeAllViews()
            }
        }
    }
}
