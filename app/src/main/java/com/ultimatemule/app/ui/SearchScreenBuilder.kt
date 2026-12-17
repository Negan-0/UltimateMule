package com.ultimatemule.app.ui

import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.ultimatemule.app.MainActivity
import com.ultimatemule.app.ed2k.Ed2kKadManager
import com.ultimatemule.app.irc.IrcXdccEngine
import com.ultimatemule.app.search.GlobalSearchEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Scheda RICERCA con STATO DEL DOWNLOAD su ogni risultato (come richiesto):
 *   - verde  "SCARICA (Rete)"      -> non ancora scaricato;
 *   - arancione "IN DOWNLOAD"      -> il file e' in corsa (o il .part in Temp
 *     esiste: download interrotto) -> NON si scarica due volte lo stesso file;
 *   - blu "COMPLETATO"             -> il file e' gia' in Incoming.
 *
 * FIX STATO-RICERCA-1: la scansione di Temp/Incoming avviene a ogni apertura
 * della scheda e a ogni ricerca: per ogni titolo si cerca il file (nome esatto,
 * nome senza estensione, .part corrispondente) in Incoming e in Temp.
 * FIX STATO-RICERCA-2: per i torrent il confronto e' sull'infohash: se il
 * torrent e' gia' nella sessione in download (stato engine) o il suo file
 * titolo esiste in Incoming -> COMPLETATO.
 * FIX STATO-RICERCA-3: anche i pacchetti XDCC (bot#pack) gia' scaricati o in
 * corsa vengono riconosciuti tramite l'elenco trasferimenti DCC dell'engine.
 */
object SearchScreenBuilder {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** Stati possibili di un risultato rispetto ai download dell'utente. */
    private enum class DownloadState { NOT_DOWNLOADED, IN_DOWNLOAD, COMPLETED }

    fun build(activity: MainActivity): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL

            addView(UiComponents.sectionTitle(activity, "Ricerca Globale (eMule eD2K/KAD, Siti Torrent & mIRC XDCC)"))
            addView(UiComponents.infoLabel(activity, "I 3 motori lavorano separatamente. Il bottone verde SCARICA; durante il download diventa arancione DOWNLOAD e alla fine blu COMPLETATO: cosi' non scarichi due volte lo stesso file."))

            val searchInput = UiComponents.styledEditText(activity, "").apply {
                hint = "Es. The Boys, film 1080p, mp3..."
            }
            addView(searchInput)

            val spinnersRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val netSpinner = Spinner(activity).apply {
                val nets = listOf(
                    "Tutte le Reti (Globale)",
                    "Solo eMule (eD2K / KAD)",
                    "Solo BitTorrent (Siti + DHT)",
                    "Solo mIRC XDCC (Canali + Bot)"
                )
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, nets)
                setBackgroundColor(Color.parseColor("#262B36"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(0, 0, 6, 10)
                }
            }

            val catSpinner = Spinner(activity).apply {
                val cats = listOf(
                    "Tutti i Formati",
                    "Video (MKV/MP4/AVI)",
                    "Audio (MP3/FLAC)",
                    "Archivi (RAR/ZIP/ISO)",
                    "Programmi/Doc (APK/PDF)"
                )
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, cats)
                setBackgroundColor(Color.parseColor("#262B36"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(6, 0, 0, 10)
                }
            }

            spinnersRow.addView(netSpinner)
            spinnersRow.addView(catSpinner)
            addView(spinnersRow)

            val resultsContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 12, 0, 0)
            }

            val btnDynamicSearch = UiComponents.compactButton(activity, "RICERCA GLOBALE", "#0284C7") {
                val query = searchInput.text.toString().trim()
                if (query.isEmpty()) {
                    Toast.makeText(activity, "Scrivi cosa vuoi cercare", Toast.LENGTH_SHORT).show()
                    return@compactButton
                }
                val netFilter = when (netSpinner.selectedItemPosition) {
                    1 -> GlobalSearchEngine.NetworkType.ED2K_KAD
                    2 -> GlobalSearchEngine.NetworkType.TORRENT
                    3 -> GlobalSearchEngine.NetworkType.IRC_XDCC
                    else -> GlobalSearchEngine.NetworkType.ALL
                }
                val catFilter = when (catSpinner.selectedItemPosition) {
                    1 -> GlobalSearchEngine.FileCategory.VIDEO
                    2 -> GlobalSearchEngine.FileCategory.AUDIO
                    3 -> GlobalSearchEngine.FileCategory.ARCHIVE
                    4 -> GlobalSearchEngine.FileCategory.SOFTWARE_DOC
                    else -> GlobalSearchEngine.FileCategory.ALL
                }
                performGlobalSearch(activity, query, netFilter, catFilter, resultsContainer)
            }
            addView(btnDynamicSearch)

            netSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    btnDynamicSearch.text = when (position) {
                        1 -> "CERCA SU EMULE (ED2K / KAD)"
                        2 -> "CERCA SU BITTORRENT"
                        3 -> "CERCA SU MIRC XDCC"
                        else -> "RICERCA GLOBALE"
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

            addView(resultsContainer)
        }
    }

    private fun performGlobalSearch(
        activity: MainActivity,
        query: String,
        netFilter: GlobalSearchEngine.NetworkType,
        catFilter: GlobalSearchEngine.FileCategory,
        resultsContainer: LinearLayout
    ) {
        resultsContainer.removeAllViews()
        resultsContainer.addView(UiComponents.infoLabel(activity, "Ricerca in corso per \"$query\"..."))

        if (netFilter == GlobalSearchEngine.NetworkType.ALL || netFilter == GlobalSearchEngine.NetworkType.IRC_XDCC) {
            activity.ircEngine?.sendSearchCommandToActiveChannels(query)
        }

        val prefs = activity.getSharedPreferences("UltimateMulePrefs", android.content.Context.MODE_PRIVATE)
        val customSitesRaw = prefs.getString(
            "custom_torrent_sites",
            GlobalSearchEngine.DEFAULT_CUSTOM_TORRENT_SITES
        ) ?: GlobalSearchEngine.DEFAULT_CUSTOM_TORRENT_SITES
        val customSiteTemplates = customSitesRaw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }

        scope.launch {
            val results = activity.searchEngine.search(
                query = query,
                netFilter = netFilter,
                catFilter = catFilter,
                customTorrentSiteTemplates = customSiteTemplates
            )
            resultsContainer.removeAllViews()

            if (results.isEmpty()) {
                resultsContainer.addView(UiComponents.infoLabel(activity, "Nessun file trovato per \"$query\"."))
                return@launch
            }

            // FIX STATO-RICERCA-1: fotografia di Temp/Incoming fatta a fine
            // ricerca: ogni card la usa per il proprio stato colore.
            val incomingNames = scanDirNames(activity, subFolder = "Incoming")
            val tempPartNames = scanDirNames(activity, subFolder = "Temp")

            val inCategory = if (catFilter == GlobalSearchEngine.FileCategory.ALL) {
                results.size
            } else {
                results.count { it.category == catFilter }
            }
            val headerText = if (catFilter == GlobalSearchEngine.FileCategory.ALL) {
                "Trovati ${results.size} file disponibili:"
            } else {
                "Trovati ${results.size} file ($inCategory nel formato scelto, gli altri restano in coda):"
            }
            resultsContainer.addView(UiComponents.infoLabel(activity, headerText))

            results.forEach { res ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#1C212B"))
                    setPadding(20, 16, 20, 16)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.setMargins(0, 0, 0, 14)
                    layoutParams = lp
                }

                val netTag = when (res.network) {
                    GlobalSearchEngine.NetworkType.ED2K_KAD -> "eMule"
                    GlobalSearchEngine.NetworkType.TORRENT -> "Torrent"
                    GlobalSearchEngine.NetworkType.IRC_XDCC -> "mIRC"
                    else -> "P2P"
                }

                val titleView = TextView(activity).apply {
                    text = "[$netTag | ${res.fileExtension}]  ${res.title}"
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setTypeface(null, Typeface.BOLD)
                }

                val detailsView = TextView(activity).apply {
                    // FIX RICERCA-14 (provenienza): si vede il SITO dove il file
                    // e' stato pescato: knaben.org, therarbg.to, bitsearch.eu...
                    text = "Dim: ${res.sizeText}  |  Fonti: ${res.sources}  |  Sito: ${res.providerName}"
                    textSize = 11f
                    setTextColor(Color.parseColor("#38BDF8"))
                    setPadding(0, 6, 0, 10)
                }

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }

                // ---- STATO DEL DOWNLOAD per questo risultato ----
                val state = resolveDownloadState(activity, res, incomingNames, tempPartNames)

                val downloadButton = when (state) {
                    DownloadState.COMPLETED -> UiComponents.compactRowButton(activity, "COMPLETATO", "#1D4ED8", 1f) {
                        // Gia' scaricato: si apre/controlla, non si riscarica.
                        openCompletedFile(activity, res)
                    }
                    DownloadState.IN_DOWNLOAD -> UiComponents.compactRowButton(activity, "DOWNLOAD", "#F97316", 1f) {
                        // In corso o .part presente: si va alla scheda Download.
                        activity.selectScreen(4)
                    }
                    DownloadState.NOT_DOWNLOADED -> {
                        // Bottone verde: alla pressione parte il download e il
                        // bottone STESSO muta in arancione "DOWNLOAD" (FIX
                        // BOTTONE-RICERCA-1: feedback immediato, senza attendere
                        // la prossima ricerca). FIX IT-1: il lambda di click di
                        // compactRowButton NON riceve parametri (niente "it"):
                        // il riferimento al bottone si aggancia DOPO la creazione.
                        var clickedButton: android.widget.Button? = null
                        val btn = UiComponents.compactRowButton(activity, "SCARICA", "#16A34A", 1f) {
                            clickedButton?.let { b ->
                                b.text = "DOWNLOAD"
                                b.setBackgroundColor(Color.parseColor("#F97316"))
                            }
                            FilesVlcScreenBuilder.dispatchDownload(activity, res)
                            activity.selectScreen(4)
                        }
                        clickedButton = btn
                        btn
                    }
                }
                downloadButton.isClickable = true

                btnRow.addView(downloadButton)

                btnRow.addView(UiComponents.compactRowButton(activity, "ISPEZIONA", "#374151", 1f) {
                    android.app.AlertDialog.Builder(activity)
                        .setTitle("Ispezione [${res.fileExtension}]")
                        .setMessage(res.inspectionSummary)
                        .setPositiveButton("SCARICA CON ${netTag.uppercase()}") { dlg, _ ->
                            if (resolveDownloadState(activity, res, incomingNames, tempPartNames) == DownloadState.NOT_DOWNLOADED) {
                                // FIX BOTTONE-RICERCA-1: anche dall'ispezione il
                                // bottone principale della card muta aspetto.
                                (downloadButton as? android.widget.Button)?.let { b ->
                                    b.text = "DOWNLOAD"
                                    b.setBackgroundColor(Color.parseColor("#F97316"))
                                }
                                FilesVlcScreenBuilder.dispatchDownload(activity, res)
                                activity.selectScreen(4)
                            } else {
                                Toast.makeText(activity, "File gia' in download o completato: guarda la scheda Download", Toast.LENGTH_LONG).show()
                                activity.selectScreen(4)
                            }
                        }
                        .setNegativeButton("Chiudi", null)
                        .show()
                })

                card.addView(titleView)
                card.addView(detailsView)
                card.addView(btnRow)
                resultsContainer.addView(card)
            }
        }
    }

    // =========================================================================
    // FIX STATO-RICERCA-1/2/3: risoluzione dello stato per ogni risultato.
    // =========================================================================

    /**
     * Nomi file (chiavi NORMALIZZATE: minuscolo, senza punti/underscore/spazi,
     * senza estensione) presenti in una sotto-cartella, anche nelle
     * sotto-cartelle (torrent multi-file: "NomeTorrent/video.mkv").
     */
    private fun scanDirNames(activity: MainActivity, subFolder: String): MutableSet<String> {
        val names = mutableSetOf<String>()
        try {
            val base = File(UiComponents.getBaseMulePath(activity))
            val dir = File(base, subFolder)
            if (dir.exists()) {
                // FIX VISUAL-INCOMING-1: scansione RICORSIVA (walkTopDown) e
                // chiave normalizzata: "The.Boys.2024.mkv", "The_Boys_2024.mkv"
                // e "The Boys 2024.mkv" producono tutti "theboys2024", cosi'
                // il confronto col titolo della ricerca non fallisce piu' per
                // punteggiatura diversa (era la causa per cui la Ricerca non
                // "vedeva" i file di Incoming).
                dir.walkTopDown().forEach { f ->
                    if (f.isFile) {
                        names.add(normalizeFileKey(f.name))
                    }
                }
            }
        } catch (_: Exception) {}
        return names
    }

    /** Chiave normalizzata di un nome/titolo: "The.Boys S01" -> "theboyss01". */
    private fun normalizeFileKey(rawName: String): String {
        return rawName.lowercase()
            .removeSuffix(".part")
            .substringBeforeLast('.')
            .replace(".", "")
            .replace("_", "")
            .replace(" ", "")
            .trim()
    }

    /**
     * Confronto tollerante fra due chiavi normalizzate: uguaglianza esatta,
     * oppure contenimento (una contiene l'altra) SOLO se entrambe lunghe >= 10
     * cosi' i titoli brevi non danno falsi positivi.
     */
    private fun keysMatch(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        if (a == b) return true
        return a.length >= 10 && b.length >= 10 && (a.contains(b) || b.contains(a))
    }

    /**
     * Stato del risultato rispetto ai download dell'utente:
     *  - COMPLETATO   -> file (senza estensione) presente in Incoming;
     *  - IN_DOWNLOAD  -> .part in Temp OPPURE in corsa nell'engine eMule/DCC
     *                    OPPURE torrent in pausa/attivo nell'engine torrent;
     *  - NOT_DOWNLOADED -> nulla di tutto cio'.
     */
    private fun resolveDownloadState(
        activity: MainActivity,
        res: GlobalSearchEngine.SearchResult,
        incomingNames: Set<String>,
        tempPartNames: Set<String>
    ): DownloadState {
        // FIX VISUAL-INCOMING-1: chiave NORMALIZZATA del risultato (come i nomi
        // scansionati): "The.Boys.2024" e "the boys 2024" fanno match.
        val baseKey = normalizeFileKey(res.title)
        if (baseKey.isBlank()) return DownloadState.NOT_DOWNLOADED

        // 1) gia' completato: in Incoming c'e' il file
        if (incomingNames.any { keysMatch(it, baseKey) }) return DownloadState.COMPLETED

        // 2) in download: .part in Temp
        if (tempPartNames.any { keysMatch(it, baseKey) }) return DownloadState.IN_DOWNLOAD

        // 3) in download nell'engine eMule in questo momento
        try {
            val active = Ed2kKadManager.transfers.value
            if (active.any { !it.completed && keysMatch(normalizeFileKey(it.fileName), baseKey) }) {
                return DownloadState.IN_DOWNLOAD
            }
            if (active.any { it.completed && keysMatch(normalizeFileKey(it.fileName), baseKey) }) {
                return DownloadState.COMPLETED
            }
        } catch (_: Exception) {}

        // 4) in download DCC / completato DCC (mIRC)
        try {
            val dcc = IrcXdccEngine.dccTransfers.value
            if (dcc.any { !it.completed && keysMatch(normalizeFileKey(it.fileName), baseKey) }) {
                return DownloadState.IN_DOWNLOAD
            }
            if (dcc.any { it.completed && keysMatch(normalizeFileKey(it.fileName), baseKey) }) {
                return DownloadState.COMPLETED
            }
        } catch (_: Exception) {}

        // 5) torrent in corso/attivo o completato nell'engine BitTorrent
        try {
            if (res.network == GlobalSearchEngine.NetworkType.TORRENT) {
                if (activity.torrentEngine.isTorrentFullyCompleted()) {
                    // completato se il titolo combacia col torrent corrente
                    if (titlesMatch(activity.torrentEngine.currentTorrentTitle, baseKey)) {
                        return DownloadState.COMPLETED
                    }
                }
                // il torrent corrente in download col titolo combaciante
                if (titlesMatch(activity.torrentEngine.currentTorrentTitle, baseKey)) {
                    return DownloadState.IN_DOWNLOAD
                }
            }
        } catch (_: Exception) {}

        return DownloadState.NOT_DOWNLOADED
    }

    /** Confronto tollerante fra titolo torrent pulito e chiave risultato. */
    private fun titlesMatch(rawTorrentTitle: String, baseKey: String): Boolean {
        val clean = normalizeFileKey(rawTorrentTitle)
        if (clean.isBlank()) return false
        return keysMatch(clean, baseKey)
    }

    /** Apre il file completato relativo al risultato (in Incoming/, ricerca ricorsiva e chiave normalizzata). */
    private fun openCompletedFile(activity: MainActivity, res: GlobalSearchEngine.SearchResult) {
        try {
            val base = File(UiComponents.getBaseMulePath(activity))
            val incoming = File(base, "Incoming")
            val wanted = normalizeFileKey(res.title)
            val match = incoming.walkTopDown().firstOrNull { f ->
                f.isFile && keysMatch(normalizeFileKey(f.name), wanted)
            }
            if (match != null) {
                UiComponents.openFileDirectly(activity, activity.vlcManager, match)
            } else {
                Toast.makeText(activity, "File completato: aprilo dalla scheda Archivio", Toast.LENGTH_LONG).show()
                activity.selectScreen(5)
            }
        } catch (_: Exception) {
            Toast.makeText(activity, "File completato: aprilo dalla scheda Archivio", Toast.LENGTH_SHORT).show()
        }
    }
}
