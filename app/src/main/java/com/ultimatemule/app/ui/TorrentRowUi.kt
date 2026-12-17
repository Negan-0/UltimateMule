package com.ultimatemule.app.ui

import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import com.ultimatemule.app.MainActivity
import java.io.File

/**
 * FIX BOTTONE-3-2-1 / 3-2-2: riga di azioni del torrent IN CORSO e COMPLETATO,
 * usata sia dalla scheda Torrent sia dalla scheda Download (stessa gestione,
 * come richiesto).
 *
 * Download ATTIVO -> 3 bottoni:
 *   [PAUSA arancione <-> RIPRENDI] + [ANTEPRIMA blu] + [ELIMINA rosso]
 * Download COMPLETATO -> 2 bottoni:
 *   [APRI verde] + [ELIMINA rosso]   (l'ANTEPRIMA sparisce)
 *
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
     */
    fun renderActiveRow(activity: MainActivity, container: LinearLayout, title: String) {
        val isPaused = activity.torrentEngine.isTorrentPausedByUser()
        val isCompleted = activity.torrentEngine.isTorrentFullyCompleted()

        if (isCompleted) {
            // completato davvero: riga a 2 bottoni col file in Incoming/
            val videoFile = activity.torrentEngine.getCompletedVideoFile()
            if (videoFile != null) {
                renderCompletedRow(activity, container, title, videoFile)
                return
            }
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
     * Riga del download COMPLETATO: 2 bottoni (APRI verde + ELIMINA rosso).
     * Il file e' gia' in Incoming/: APRI lo apre con VLC.
     */
    fun renderCompletedRow(activity: MainActivity, container: LinearLayout, title: String, videoFile: File) {
        val signature = "done:$title:${videoFile.absolutePath}"
        if (signature == signatureOf(container) && container.childCount > 0) return
        lastDrawnSignature[container] = signature

        container.removeAllViews()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val sizeMb = if (videoFile.exists()) videoFile.length() / (1024 * 1024) else 0L
        row.addView(
            UiComponents.infoLabel(
                activity,
                "Completato: file pronto in Incoming/ ($sizeMb MB)"
            )
        )

        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        // APRI verde: il file completato in Incoming/
        buttons.addView(UiComponents.compactRowButton(activity, "APRI", GREEN, 1f) {
            if (videoFile.exists() && videoFile.length() > 0L) {
                UiComponents.openFileDirectly(activity, activity.vlcManager, videoFile)
            } else {
                // fallback: cerca per titolo in Incoming/
                openCompletedByName(activity, title)
            }
        })

        // ELIMINA rosso: anche sul completato (cancella il file da Incoming/)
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

    /** Fallback APRI: cerca in Incoming/ un file col titolo del torrent. */
    private fun openCompletedByName(activity: MainActivity, title: String) {
        try {
            val base = File(UiComponents.getBaseMulePath(activity))
            val incoming = File(base, "Incoming")
            val key = title.lowercase().substringBeforeLast('.').trim()
            val match = incoming.listFiles()?.firstOrNull { f ->
                f.isFile && f.name.lowercase().substringBeforeLast('.').trim() == key
            }
            if (match != null && match.length() > 0L) {
                UiComponents.openFileDirectly(activity, activity.vlcManager, match)
            } else {
                android.widget.Toast.makeText(
                    activity, "File completato: aprilo dalla scheda Archivio",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                activity.selectScreen(5)
            }
        } catch (_: Exception) {}
    }

    /** Reset delle firme (chiamato quando la scheda viene ricostruita). */
    fun reset() {
        lastDrawnSignature.clear()
    }
}
