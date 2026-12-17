package com.ultimatemule.app.ui

import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import com.ultimatemule.app.MainActivity
import java.io.File

/**
 * FIX BOTTONE-3-2-1: riga di azioni del torrent IN CORSO, usata sia dalla
 * scheda Torrent sia dalla scheda Download (stessa gestione, come richiesto).
 *
 * Download ATTIVO -> 3 bottoni:
 *   [PAUSA arancione <-> RIPRENDI] + [ANTEPRIMA blu] + [ELIMINA rosso]
 * Download COMPLETATO -> NESSUN bottone (richiesta utente): i pulsanti
 *   appaiono SOLO quando un file e' in download; il completato sta in
 *   Incoming/ e si apre dalla scheda File/Archivio.
 * I bottoni si ridisegnano solo quando cambia la FIRMA dello stato (pausa,
 * completamento): non a ogni tick di progresso, per non far lampeggiare la UI.
 */
object TorrentRowUi {

    // FIX FIRMA-PER-SCHEDA: la firma e' PER CONTENITORE (la scheda Torrent e
    // la scheda Download hanno contenitori DIVERSI: entrambi devono ridisegnare
    // quando lo stato cambia, senza ridisegnare a ogni tick di progresso).
    private val lastDrawnSignature = java.util.concurrent.ConcurrentHashMap<LinearLayout, String>()

    private fun signatureOf(container: LinearLayout): String =
        lastDrawnSignature[container] ?: ""

    /** Colore arancione PAUSA/DOWNLOAD, blu ANTEPRIMA, rosso ELIMINA, verde APRI/RIPRENDI. */
    private const val ORANGE = "#F97316"
    private const val BLUE = "#0284C7"
    private const val RED = "#991B1B"
    private const val GREEN = "#16A34A"

    /**
     * Riga del download ATTIVO (in pausa o in corso): 3 bottoni.
     * Il bottone mutabile e' PAUSA arancione quando scarica e RIPRENDI quando
     * e' in pausa (lo stato arriva dall'engine, non dal click).
     * FIX SPARISCE-COMPLETO-1: se il torrent e' gia' completato NON si disegna
     * alcun bottone (richiesta utente: i pulsanti appaiono SOLO quando un
     * file e' in download; il completato sta in Incoming/, scheda File).
     */
    fun renderActiveRow(activity: MainActivity, container: LinearLayout, title: String) {
        val isPaused = activity.torrentEngine.isTorrentPausedByUser()
        val isCompleted = activity.torrentEngine.isTorrentFullyCompleted()

        if (isCompleted) {
            // completato: NESSUNA riga, NESSUN bottone, la scheda torna pulita
            container.removeAllViews()
            lastDrawnSignature[container] = "completed-hidden"
            return
        }

        val signature = "active:$title:$isPaused"
        if (signature == signatureOf(container) && container.childCount > 0) return
        lastDrawnSignature[container] = signature

        container.removeAllViews()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
        }
        row.addView(
            UiComponents.infoLabel(
                activity,
                if (isPaused) "In pausa: i pezzi scaricati restano sul disco"
                else "In download: il file cresce in Temp/"
            )
        )

        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        // ---- bottone mutabile: PAUSA arancione <-> RIPRENDI verde/arancione ----
        if (isPaused) {
            // in pausa: RIPRENDI (arancione, torna a scaricare)
            buttons.addView(UiComponents.compactRowButton(activity, "RIPRENDI", ORANGE, 1f) {
                activity.torrentEngine.resumeCurrentTorrent()
            })
        } else {
            // scarica: PAUSA arancione
            buttons.addView(UiComponents.compactRowButton(activity, "PAUSA", ORANGE, 1f) {
                activity.torrentEngine.pauseCurrentTorrent()
            })
        }

        // ---- ANTEPRIMA blu: parte se il file ha pezzi, altrimenti toast ----
        buttons.addView(UiComponents.compactRowButton(activity, "ANTEPRIMA", BLUE, 1f) {
            val previewFile = activity.torrentEngine.getCurrentVideoFileForPreview()
            if (previewFile != null && previewFile.length() > 0L) {
                UiComponents.openFullscreenVlcDialog(activity, activity.vlcManager, previewFile)
            } else {
                android.widget.Toast.makeText(
                    activity,
                    "Il file non e' ancora pronto per l'anteprima: attendi qualche secondo (0 byte scaricati).",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        })

        // ---- ELIMINA rosso: conferma col NOME del file, poi pulizia totale ----
        buttons.addView(UiComponents.compactRowButton(activity, "ELIMINA", RED, 1f) {
            showDeleteConfirmation(activity)
        })

        row.addView(buttons)
        container.addView(row)
    }

    /**
     * FIX ELIMINA-CONFERMA-1: dialog "sei sicuro di cancellare" con il NOME
     * DEL FILE (estensione inclusa, es. "spiderman.mkv"). OK elimina il file
     * e pulisce la cache/interrompe il download; ANNULLA riporta i bottoni.
     */
    private fun showDeleteConfirmation(activity: MainActivity) {
        val fileName = activity.torrentEngine.getCurrentFileNameForDelete()
        android.app.AlertDialog.Builder(activity)
            .setTitle("Elimina il download?")
            .setMessage("Sei sicuro di voler cancellare il file\n\n\"$fileName\"\n\nVerra' interrotto il download, eliminato il file e pulita la cache.")
            .setPositiveButton("ELIMINA") { _, _ ->
                deleteTorrentFileCompletely(activity, fileName)
                activity.torrentEngine.deleteCurrentTorrent()
                lastDrawnSignature.clear()
            }
            .setNegativeButton("Annulla") { _, _ ->
                // FIX BOTTONE-3-2-1 (richiesto): annulla -> i 3 bottoni restano
                android.widget.Toast.makeText(
                    activity,
                    "Operazione annullata: il download continua indisturbato.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    /**
     * Elimina TOTALE del file: cercandolo sia in Temp/ (in download) sia in
     * Incoming/ (completato), con l'estensione e senza: nessuna traccia resta.
     */
    private fun deleteTorrentFileCompletely(activity: MainActivity, fileName: String) {
        try {
            val base = File(UiComponents.getBaseMulePath(activity))
            val lower = fileName.lowercase()
            val noExt = lower.substringBeforeLast('.')
            listOf(File(base, "Temp"), File(base, "Incoming")).forEach { dir ->
                dir.listFiles()?.forEach { f ->
                    val fn = f.name.lowercase()
                    if (fn == lower || fn.removeSuffix(".part") == lower || fn == "$noExt.mkv" ||
                        fn.substringBeforeLast('.') == noExt
                    ) {
                        f.delete()
                    }
                }
            }
        } catch (_: Exception) {}
    }

    /** Reset delle firme (chiamato quando la scheda viene ricostruita). */
    fun reset() {
        lastDrawnSignature.clear()
    }
}
