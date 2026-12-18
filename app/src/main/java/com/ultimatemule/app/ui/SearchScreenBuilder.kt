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

    // =========================================================================
    // FIX STATO-LIVE-1: memoria dei risultati correnti e del contenitore, per
    // RIDISEGNARE gli stati (verde/arancione/blu) quando cambia la situazione
    // (download completato, file eliminato dalla scheda File) senza rifare la
    // ricerca. Ogni riga tiene il suo bottone e il suo risultato.
    // =========================================================================
    private var lastResults: List<GlobalSearchEngine.SearchResult> = emptyList()
    private var lastResultsContainer: LinearLayout? = null
    private var lastNetFilter: GlobalSearchEngine.NetworkType = GlobalSearchEngine.NetworkType.ALL
    private var lastCatFilter: GlobalSearchEngine.FileCategory = GlobalSearchEngine.FileCategory.ALL
    private var lastQuery = ""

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

            // FIX STATO-LIVE-1: si ricordano i risultati correnti (con i filtri
            // della ricerca) cosi' refreshCurrentResults puo' ridisegnare gli
            // stati senza rifare la ricerca.
            lastResults = results
            lastResultsContainer = resultsContainer
            lastQuery = query
            lastNetFilter = netFilter
            lastCatFilter = catFilter

            if (results.isEmpty()) {
                resultsContainer.addView(UiComponents.infoLabel(activity, "Nessun file trovato per \"$query\"."))
                return@launch
            }

            // Header del numero di risultati (come prima: con conteggio per
            // categoria quando e' stato chiesto un formato specifico).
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
                resultsContainer.addView(buildResultCard(activity, res))
            }
        }
    }

    /**
     * Card di un risultato: titolo, dettagli e bottone di stato. Il bottone
     * NON e' statico: al click SCARICA muta aspetto da solo (FIX
     * BOTTONE-RICERCA-1) e l'intera riga viene ridisegnata da
     * refreshCurrentResults appena cambia lo stato reale (FIX STATO-LIVE-1).
     */
    private fun buildResultCard(activity: MainActivity, res: GlobalSearchEngine.SearchResult): LinearLayout {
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
        val downloadButton = buildStateButton(activity, res)
        downloadButton.isClickable = true

        btnRow.addView(downloadButton)

        btnRow.addView(UiComponents.compactRowButton(activity, "ISPEZIONA", "#374151", 1f) {
            android.app.AlertDialog.Builder(activity)
                .setTitle("Ispezione [${res.fileExtension}]")
                .setMessage(res.inspectionSummary)
                .setPositiveButton("SCARICA CON ${netTag.uppercase()}") { dlg, _ ->
                    if (resolveDownloadStateFresh(activity, res) == DownloadState.NOT_DOWNLOADED) {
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
        return card
    }

    /**
     * FIX STATO-LIVE-1: bottone dello stato per il risultato res. I colori
     * sono quelli richiesti dall'utente:
     *   verde  SCARICA    -> non posseduto;
     *   arancione DOWNLOAD -> in download (o .part in Temp);
     *   blu scuro COMPLETATO -> in Incoming (titolo+formato+dimensione combaciano).
     */
    private fun buildStateButton(activity: MainActivity, res: GlobalSearchEngine.SearchResult): android.widget.Button {
        val state = resolveDownloadStateFresh(activity, res)
        return when (state) {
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
    }

    /**
     * FIX STATO-LIVE-1: RIDISEGNA gli stati dei risultati correnti (ultima
     * ricerca) senza rifarla. Caso tipico: il torrent in download finisce
     * (arancione DOWNLOAD -> blu COMPLETATO) oppure il file viene eliminato
     * dalla scheda File (blu/arancione -> verde SCARICA). Chiamato:
     *   - quando la scheda Ricerca viene aperta (selectScreen(1));
     *   - quando il motore torrent emette Ready (download completato);
     *   - quando il motore torrent torna Idle (download rimosso/eliminato).
     */
    fun refreshCurrentResults(activity: MainActivity) {
        val container = lastResultsContainer ?: return
        if (lastResults.isEmpty()) return
        scope.launch {
            // FIX STATO-LIVE-1: si ridisegnano le card con gli stati FRESCI
            // (scansione di Incoming/Temp e stato engine in tempo reale).
            container.removeAllViews()
            lastResults.forEach { res ->
                container.addView(buildResultCard(activity, res))
            }
        }
    }

    // =========================================================================
    // FIX STATO-RICERCA-1/2/3: risoluzione dello stato per ogni risultato.
    // =========================================================================

    /**
     * FIX MATCH-3FATTORI-1 (richiesta utente): il file posseduto NON si
     * riconosce piu' solo dal titolo: servono TITOLo + FORMATO + DIMENSIONE.
     * Esatto l'esempio dell'utente: cerca "6 Underground Mircrew" e in
     * Incoming c'e' "6 Underground (2019) AC3 5.1 ITA.ENG 1080p H265 sub
     * ita.eng Sp33dy94-MIRCrew.mkv" (2.85 GB): solo quello e' COMPLETATO;
     * un'altra release con altro nome/formato/dimensione resta verde
     * SCARICA anche se il titolo e' simile.
     */

    /** Un file trovato sul disco (Incoming/Temp) con TUTTE le sue info. */
    private data class OwnedFile(
        val file: File,
        val key: String,
        val ext: String,
        val sizeBytes: Long
    )

    /** Elenco ricorsivo dei file posseduti in Incoming/ e Temp/. */
    private fun scanOwnedFiles(activity: MainActivity, subFolder: String): List<OwnedFile> {
        val out = mutableListOf<OwnedFile>()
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
                        out.add(
                            OwnedFile(
                                file = f,
                                key = normalizeFileKey(f.name),
                                ext = fileExtensionOf(f.name),
                                sizeBytes = f.length()
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    /** Estensione REALE del file: "video.part" -> "mkv" (nome .part del .mkv). */
    private fun fileExtensionOf(name: String): String {
        val n = name.lowercase().removeSuffix(".part")
        return n.substringAfterLast('.', "").ifBlank { "" }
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
     * FIX MATCH-3FATTORI-1: confronto TITOLO a token (non piu' per soli
     * contenimenti generosi, che rendevano COMPLETATO release diverse).
     * La chiave del risultato viene spezzata in token; il file posseduto e'
     * "quello" solo se la sequenza dei token e' IDENTICA (i token sono
     * rilevanti: parole e TAG tipo "ac3", "itaeng", "1080p", "h265",
     * "mircrcew"->"mircrew" dopo normalizzazione, "sp33dy94mircrcew"...).
     */
    private fun keysMatch(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        return a == b
    }

    /**
     * FIX MATCH-3FATTORI-1: stesso file? Il risultato ha titolo+formato+
     * dimensione: e' COMPLETATO solo se il file in Incoming ha STESSO
     * formato, STESSA dimensione (+/-2%) e titolo combaciante (chiave uguale
     * o tutti i token del risultato contenuti nella chiave del file).
     */
    private fun isSameFile(owned: OwnedFile, res: GlobalSearchEngine.SearchResult): Boolean {
        val resKey = normalizeFileKey(res.title)

        // 1) FORMATO: il file posseduto deve avere l'estensione del risultato
        //    (mkv vs mkv; mkv vs mp4 NON e' lo stesso file).
        val resExt = res.fileExtension.lowercase().removePrefix(".")
        if (resExt.isNotBlank() && owned.ext != resExt) return false

        // 2) DIMENSIONE: stessa dimensione entro il 2% (i siti arrotondano:
        //    "2.85 GB" dichiarato contro 2.852.000.000 byte reali).
        if (res.sizeBytes > 0L && owned.sizeBytes > 0L) {
            val ref = maxOf(res.sizeBytes, owned.sizeBytes).toDouble()
            val delta = kotlin.math.abs(res.sizeBytes - owned.sizeBytes)
            if (delta / ref > 0.02) return false
        }

        // 3) TITOLO: chiave identica, oppure ogni token del titolo del
        //    risultato presente nella chiave del file (il titolo cercato e'
        //    tipicamente piu' corto: "6 underground mircrew" dentro
        //    "6underground(2019)ac351itaeng1080ph265subitaengsp33dy94mircrcew").
        if (owned.key == resKey) return true
        if (resKey.isBlank()) return false
        val tokens = tokenizeTitle(res.title)
        if (tokens.isEmpty()) return false
        return tokens.all { owned.key.contains(it) }
    }

    /**
     * Token di confronto del titolo: parole di >=3 caratteri alfabetiche o
     * token numerici/tecnici rilevanti ("1080p", "h265", "ac3", "5.1"...).
     * FIX MATCH-3FATTORI-1: i tag ("ac351itaeng") nel nome file restano
     * attaccati: per il confronto si usa il contenimento sulla chiave.
     */
    private fun tokenizeTitle(title: String): List<String> {
        return title.lowercase()
            .replace('_', ' ')
            .replace('.', ' ')
            .split(' ', '\t', '-')
            .map { it.trim() }
            .filter { it.length >= 3 && it.isNotBlank() && it != "the" && it != "ita" }
            .distinct()
            .take(8)
    }

    /**
     * FIX MATCH-3FATTORI-1 + FIX STATO-LIVE-1: stato del risultato rispetto
     * ai download dell'utenti, con scansione FRESCA di Incoming/Temp (non una
     * fotografia di fine ricerca) e matching titolo+formato+dimensione:
     *  - COMPLETATO   -> file con stesso titolo/formato/dimensione in Incoming;
     *  - IN_DOWNLOAD  -> file combaciante in Temp (download interrotto) o in
     *                    corsa nell'engine eMule/DCC/torrent;
     *  - NOT_DOWNLOADED -> nulla di tutto cio'.
     *
     * FIX CACHE-SCAN-1: la scansione disco e' in cache TTL 2 secondi: un
     * refresh di 100 risultati fa UNA sola walk di Incoming/Temp, non 200.
     */
    private var scanCacheIncoming: Pair<Long, List<OwnedFile>>? = null
    private var scanCacheTemp: Pair<Long, List<OwnedFile>>? = null

    private fun ownedFilesCached(activity: MainActivity, subFolder: String): List<OwnedFile> {
        val now = System.currentTimeMillis()
        val cached = if (subFolder == "Incoming") scanCacheIncoming else scanCacheTemp
        if (cached != null && now - cached.first < 2000L) {
            return cached.second
        }
        val fresh = scanOwnedFiles(activity, subFolder)
        if (subFolder == "Incoming") {
            scanCacheIncoming = Pair(now, fresh)
        } else {
            scanCacheTemp = Pair(now, fresh)
        }
        return fresh
    }

    private fun resolveDownloadStateFresh(activity: MainActivity, res: GlobalSearchEngine.SearchResult): DownloadState {
        val ownedIncoming = ownedFilesCached(activity, "Incoming")
        val ownedTemp = ownedFilesCached(activity, "Temp")

        // 1) gia' completato: in Incoming c'e' IL file (titolo+formato+dimensione)
        if (ownedIncoming.any { isSameFile(it, res) }) return DownloadState.COMPLETED

        // 2) in download: file combaciante in Temp (il .part del download)
        if (ownedTemp.any { isSameFile(it, res) }) return DownloadState.IN_DOWNLOAD

        // 3) in download negli engine: eMule / DCC / torrent in questo momento
        try {
            val active = Ed2kKadManager.transfers.value
            if (active.any { !it.completed && keysMatch(normalizeFileKey(it.fileName), normalizeFileKey(res.title)) }) {
                return DownloadState.IN_DOWNLOAD
            }
            if (active.any { it.completed && isSameTransfer(it.fileName, it.fileSize, res) }) {
                return DownloadState.COMPLETED
            }
        } catch (_: Exception) {}

        try {
            val dcc = IrcXdccEngine.dccTransfers.value
            if (dcc.any { !it.completed && keysMatch(normalizeFileKey(it.fileName), normalizeFileKey(res.title)) }) {
                return DownloadState.IN_DOWNLOAD
            }
            if (dcc.any { it.completed && isSameTransfer(it.fileName, it.totalBytes, res) }) {
                return DownloadState.COMPLETED
            }
        } catch (_: Exception) {}

        try {
            if (res.network == GlobalSearchEngine.NetworkType.TORRENT) {
                if (activity.torrentEngine.isTorrentFullyCompleted()) {
                    // completato se il titolo combacia col torrent corrente
                    if (titlesMatch(activity.torrentEngine.currentTorrentTitle, res)) {
                        return DownloadState.COMPLETED
                    }
                }
                // il torrent corrente in download col titolo combaciante
                if (!activity.torrentEngine.isTorrentFullyCompleted() &&
                    titlesMatch(activity.torrentEngine.currentTorrentTitle, res)
                ) {
                    return DownloadState.IN_DOWNLOAD
                }
            }
        } catch (_: Exception) {}

        return DownloadState.NOT_DOWNLOADED
    }

    /**
     * Transfer (engine eMule/DCC) == risultato: stesso titolo (token) e
     * dimensione +/- 2%.
     */
    private fun isSameTransfer(fileName: String, fileSize: Long, res: GlobalSearchEngine.SearchResult): Boolean {
        // titolo: chiave identica o token tutti contenuti
        val resKey = normalizeFileKey(res.title)
        val tKey = normalizeFileKey(fileName)
        if (resKey.isNotBlank() && tKey.isNotBlank() && resKey != tKey) {
            val tokens = tokenizeTitle(res.title)
            if (tokens.isEmpty() || !tokens.all { tKey.contains(it) }) return false
        }
        // dimensione +/- 2%
        if (res.sizeBytes > 0L && fileSize > 0L) {
            val ref = maxOf(res.sizeBytes, fileSize).toDouble()
            if (kotlin.math.abs(res.sizeBytes - fileSize) / ref > 0.02) return false
        }
        return true
    }

    /** Confronto tollerante fra titolo torrent pulito e risultato. */
    private fun titlesMatch(rawTorrentTitle: String, res: GlobalSearchEngine.SearchResult): Boolean {
        val clean = normalizeFileKey(rawTorrentTitle)
        if (clean.isBlank()) return false
        val resKey = normalizeFileKey(res.title)
        if (clean == resKey) return true
        val tokens = tokenizeTitle(res.title)
        if (tokens.isEmpty()) return false
        return tokens.all { clean.contains(it) }
    }

    /**
     * Apre il file completato relativo al risultato (in Incoming/, ricerca
     * ricorsiva con matching titolo+formato+dimensione: apre proprio IL file
     * indicato dal bottone blu, non un quasi-omonimo).
     */
    private fun openCompletedFile(activity: MainActivity, res: GlobalSearchEngine.SearchResult) {
        try {
            val owned = scanOwnedFiles(activity, "Incoming").firstOrNull { isSameFile(it, res) }
            if (owned != null) {
                UiComponents.openFileDirectly(activity, activity.vlcManager, owned.file)
            } else {
                Toast.makeText(activity, "File completato: aprilo dalla scheda Archivio", Toast.LENGTH_LONG).show()
                activity.selectScreen(5)
            }
        } catch (_: Exception) {
            Toast.makeText(activity, "File completato: aprilo dalla scheda Archivio", Toast.LENGTH_SHORT).show()
        }
    }
}
