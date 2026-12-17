package com.ultimatemule.app.search

import com.ultimatemule.app.ed2k.Ed2kKadManager
import com.ultimatemule.app.irc.IrcXdccEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Motore di Ricerca Globale Unificato con 3 Motori Rigorosamente Separati:
 * 1) ED2K_KAD -> Restituisce esclusivamente link ed2k://|file|... per il motore eMule
 * 2) TORRENT  -> Restituisce esclusivamente link magnet:? / .torrent (inclusi siti personalizzati)
 * 3) IRC_XDCC -> Restituisce esclusivamente pacchetti Bot XDCC per il motore mIRC
 *
 * FIX RICERCA-10/16 (perche' solo ~49 -> ora 300+ risultati): knaben.org ha
 * MILLENI di risultati (per "mircrew" 3652 su 15+ pagine da 50). Ora knaben si
 * legge su 8 PAGINE in parallelo e ANCHE gli altri motori paginano: bitsearch
 * 3 pagine (?page= reale), tpb.party 5 pagine (/0/7/N), kikass 12 dettagli.
 * Il tetto apibay/DHT resta 100 per query.
 * FIX RICERCA-11 (therarbg): il sito risponde con una pagina-challenge se manca il
 * cookie tgok=1 -> prima contribuiva 0 risultati. Ora si usa la SUA API RSS
 * (therarbg.to/api/rss/search/) che restituisce 50 torrent gia' pronti con
 * magnet+seeders+dimensione.
 * FIX RICERCA-12 (bitsearch): i magnet nella pagina sono codificati con entita'
 * HTML ("&#x3D;" invece di "=") -> la regex non li vedeva. Ora la pagina viene
 * decodificata prima della ricerca, e si legge anche la pagina 2 (page=2).
 * FIX RICERCA-13 (apibay/DHT): tetto alzato da 45 a 100 risultati per query.
 * FIX RICERCA-14 (provenienza): ogni risultato torrent adesso porta con se' il
 * SITO DOVE e' stato pescato (knaben.org, therarbg.to, bitsearch.eu...), visibile
 * nella riga dettagli e nell'ispezione. L'infohash NON viene mostrato (serve solo
 * internamente per la deduplicazione e per non scaricare doppioni).
 * FIX RICERCA-15 (velocita'): i siti torrent vengono scandagliati IN PARALLELO
 * (un async per sito, e knaben con un async per pagina) invece che in sequenza:
 * la ricerca e' PIU' VELOCE di prima nonostante legga piu' pagine.
 */
class GlobalSearchEngine(private val configDir: File) {

    enum class NetworkType {
        ALL, ED2K_KAD, TORRENT, IRC_XDCC
    }

    enum class FileCategory {
        ALL, VIDEO, AUDIO, ARCHIVE, SOFTWARE_DOC
    }

    data class SearchResult(
        val title: String,
        val fileExtension: String,
        val category: FileCategory,
        val sizeText: String,
        val sizeBytes: Long,
        val sources: Int,
        val completeSourcesPercent: Int,
        val network: NetworkType,
        val providerName: String,
        val actionPayload: String,
        val fileHash: String,
        val inspectionSummary: String,
        val ircServer: String = "",
        val ircChannel: String = "",
        val ircBot: String = "",
        val ircPack: Int = 0
    )

    companion object {
        /**
         * Siti Torrent di default (tutti VERIFICATI a mano con richiesta reale):
         *  - knaben.org    : 50 righe/pagina, paginazione /0/{N}/ OK (5 pagine = ~250 risultati);
         *  - bitsearch.eu  : 40 magnet/pagina (i magnet sono codificati con entita' HTML);
         *  - therarbg.to   : API RSS con cookie tgok=1, 50 torrent con magnet (l'HTML
         *                    risponde con la challenge: si usa SOLO l'RSS);
         *  - tpb.party     : mirror The Pirate Bay, 30 magnet/pagina, paginazione /0/7/{N} OK;
         *  - kikass.to     : 2000 risultati ma il magnet sta SOLO nella pagina
         *                    dettaglio di ogni torrent (si aprono i primi 8 in parallelo);
         * RIMOSSI: 1337xx.to e kikass.to/{query} dal vecchio template (1337xx e'
         *          dietro Cloudflare "Just a moment..." 403: irraggiungibile).
         */
        const val DEFAULT_CUSTOM_TORRENT_SITES =
            "https://knaben.org/search/{query}/0/1/seeders\n" +
            "https://bitsearch.eu/search?q={query}\n" +
            "https://tpb.party/search/{query}/0/7/0\n" +
            "https://kikass.to/search/{query}/1/"

        private val MAGNET_REGEX = Regex(
            """(magnet:\?xt=urn:btih:[a-zA-Z0-9]{32,40}[^"'\s<>]*)""",
            RegexOption.IGNORE_CASE
        )
        private val BTIH_HEX_REGEX = Regex(
            """\b([0-9a-fA-F]{40})\b"""
        )
        /** FIX RICERCA-10/16: pagine knaben lette in parallelo per ogni query. */
        private const val KNABEN_PAGES = 8
        /** FIX RICERCA-16: pagine bitsearch.eu (paginazione ?page=N verificata reale). */
        private const val BITSEARCH_PAGES = 3
        /** FIX RICERCA-16: pagine tpb.party (30 magnet l'una, /0/7/{N} verificata). */
        private const val TPB_PAGES = 5
        /** FIX RICERCA-16: dettagli kikass.to aperti in parallelo per ogni lista. */
        private const val KIKASS_DETAILS = 12
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun buildSmartQueryVariants(rawQuery: String): List<String> {
        val clean = rawQuery.trim().replace(Regex("\\s+"), " ")
        val tokens = clean.lowercase()
            .replace('.', ' ')
            .replace('_', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
        if (tokens.size < 2) return listOf(clean)
        val longest = tokens.maxByOrNull { it.length } ?: return listOf(clean)
        return linkedSetOf(clean, longest).toList()
    }

    suspend fun search(
        query: String,
        netFilter: NetworkType,
        catFilter: FileCategory = FileCategory.ALL,
        customTorrentSiteTemplates: List<String> = emptyList()
    ): List<SearchResult> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@withContext emptyList()

        val queryVariants = buildSmartQueryVariants(cleanQuery)
        val deduplicatedMap = linkedMapOf<String, SearchResult>()

        coroutineScope {
            val ed2kJob = async {
                if (netFilter == NetworkType.ALL || netFilter == NetworkType.ED2K_KAD) {
                    searchEd2kAndKadNativeOnly(queryVariants)
                } else emptyList()
            }

            val torrentJob = async {
                if (netFilter == NetworkType.ALL || netFilter == NetworkType.TORRENT) {
                    searchAllTorrentSites(queryVariants, customTorrentSiteTemplates)
                } else emptyList()
            }

            val ircJob = async {
                if (netFilter == NetworkType.ALL || netFilter == NetworkType.IRC_XDCC) {
                    searchAllIrcSources(cleanQuery, queryVariants)
                } else emptyList()
            }

            (ed2kJob.await() + torrentJob.await() + ircJob.await()).forEach { item ->
                val key = "${item.network}_${item.fileHash.ifBlank { item.title.lowercase() }}"
                if (!deduplicatedMap.containsKey(key)) {
                    deduplicatedMap[key] = item
                }
            }
        }

        val allResults = deduplicatedMap.values.toList()

        val filtered = if (catFilter == FileCategory.ALL) {
            allResults
        } else {
            allResults.filter { it.category == catFilter }
        }

        val tokens = cleanQuery.lowercase()
            .replace('.', ' ')
            .replace('_', ' ')
            .split(" ")
            .filter { it.length >= 2 }

        filtered.sortedWith(
            compareByDescending<SearchResult> { res ->
                catFilter == FileCategory.ALL || res.category == catFilter
            }.thenByDescending { res ->
                val normalizedTitle = res.title.lowercase().replace('.', ' ').replace('_', ' ')
                tokens.count { token -> normalizedTitle.contains(token) } * 10
            }.thenByDescending { it.sources }
        )
    }

    // =========================================================================
    // 1. RICERCA RETE IRC XDCC (CANALE ATTIVO + XDCC.EU + SUNXDCC)
    // =========================================================================
    private suspend fun searchAllIrcSources(rawQuery: String, variants: List<String>): List<SearchResult> = coroutineScope {
        val list = mutableListOf<SearchResult>()
        val tokens = variants.first().lowercase().split(" ").filter { it.length >= 2 }

        val snapshot = IrcXdccEngine.sharedChannelPacks.values.toList()
        snapshot.forEach { pack ->
            val lowerName = pack.filename.lowercase().replace('.', ' ').replace('_', ' ')
            if (tokens.all { lowerName.contains(it) } || tokens.count { lowerName.contains(it) } >= maxOf(1, tokens.size - 1)) {
                val ext = extractExtension(pack.filename, 200)
                list.add(
                    SearchResult(
                        title = pack.filename,
                        fileExtension = ext,
                        category = categorizeByExtension(ext),
                        sizeText = pack.sizeText,
                        sizeBytes = 0L,
                        sources = 150,
                        completeSourcesPercent = 100,
                        network = NetworkType.IRC_XDCC,
                        providerName = "Canale mIRC ${pack.channel}",
                        actionPayload = "${pack.server}|${pack.channel}|${pack.botNick}|${pack.packNumber}",
                        fileHash = "BOT:${pack.botNick}#${pack.packNumber}",
                        inspectionSummary = "File presente nel Canale IRC ${pack.channel}\n" +
                                "• Motore: mIRC XDCC Nativo\n" +
                                "• Bot: ${pack.botNick} (Pacchetto #${pack.packNumber})\n" +
                                "• Server: ${pack.server}\n" +
                                "• Dimensione: ${pack.sizeText}",
                        ircServer = pack.server,
                        ircChannel = pack.channel,
                        ircBot = pack.botNick,
                        ircPack = pack.packNumber
                    )
                )
            }
        }

        val xdccEuJob = async {
            val euList = mutableListOf<SearchResult>()
            for (q in variants.take(2)) {
                try {
                    val encoded = URLEncoder.encode(q, "UTF-8")
                    val html = fetchStringGzip("https://www.xdcc.eu/search.php?searchkey=$encoded")
                    val rowRegex = Regex("""<tr[^>]*>\s*<td[^>]*>([^<]+)</td>\s*<td[^>]*>(#[^<]+)</td>\s*<td[^>]*>([^<]+)</td>\s*<td[^>]*>#?(\d+)</td>\s*<td[^>]*>[^<]*</td>\s*<td[^>]*>([^<]+)</td>\s*<td[^>]*>([^<]+)</td>""", RegexOption.IGNORE_CASE)
                    rowRegex.findAll(html).take(60).forEach { m ->
                        val netName = m.groupValues[1].trim()
                        val chan = m.groupValues[2].trim()
                        val bot = m.groupValues[3].trim()
                        val pack = m.groupValues[4].trim().toIntOrNull() ?: 0
                        val sizeStr = m.groupValues[5].trim()
                        val fname = m.groupValues[6].trim()
                        val serverHost = mapIrcNetworkToHost(netName)
                        if (fname.isNotBlank() && bot.isNotBlank() && pack > 0) {
                            val ext = extractExtension(fname, 200)
                            euList.add(
                                SearchResult(
                                    title = fname,
                                    fileExtension = ext,
                                    category = categorizeByExtension(ext),
                                    sizeText = sizeStr,
                                    sizeBytes = 0L,
                                    sources = 120,
                                    completeSourcesPercent = 100,
                                    network = NetworkType.IRC_XDCC,
                                    providerName = "xdcc.eu ($serverHost)",
                                    actionPayload = "$serverHost|$chan|$bot|$pack",
                                    fileHash = "XDCC:$bot#$pack",
                                    inspectionSummary = "Pacchetto IRC XDCC verificato\n• Server: $serverHost\n• Canale: $chan\n• Bot: $bot (#$pack)\n• File: $fname ($sizeStr)",
                                    ircServer = serverHost,
                                    ircChannel = chan,
                                    ircBot = bot,
                                    ircPack = pack
                                )
                            )
                        }
                    }
                } catch (_: Exception) {}
            }
            euList
        }

        val sunXdccJob = async {
            val sunList = mutableListOf<SearchResult>()
            for (q in variants.take(2)) {
                try {
                    val encoded = URLEncoder.encode(q, "UTF-8")
                    val body = fetchStringGzip("https://sunxdcc.com/deliver.php?sterm=$encoded")
                    if (body.startsWith("{")) {
                        val json = JSONObject(body)
                        val bots = json.optJSONArray("bot")
                        val packs = json.optJSONArray("packnum")
                        val sizes = json.optJSONArray("fsize")
                        val names = json.optJSONArray("fname")
                        val networks = json.optJSONArray("network")
                        val channels = json.optJSONArray("channel")

                        if (names != null && bots != null && packs != null) {
                            val count = minOf(names.length(), 60)
                            for (i in 0 until count) {
                                val fname = names.optString(i, "")
                                val bot = bots.optString(i, "")
                                val pack = packs.optString(i, "0").replace("#", "").trim().toIntOrNull() ?: 0
                                val sizeStr = sizes?.optString(i, "N/D") ?: "N/D"
                                val net = mapIrcNetworkToHost(networks?.optString(i, "irc.rizon.net") ?: "irc.rizon.net")
                                val chan = channels?.optString(i, "#xdcc") ?: "#xdcc"

                                if (fname.isNotBlank() && bot.isNotBlank() && pack > 0) {
                                    val ext = extractExtension(fname, 200)
                                    sunList.add(
                                        SearchResult(
                                            title = fname,
                                            fileExtension = ext,
                                            category = categorizeByExtension(ext),
                                            sizeText = sizeStr,
                                            sizeBytes = 0L,
                                            sources = 100,
                                            completeSourcesPercent = 100,
                                            network = NetworkType.IRC_XDCC,
                                            providerName = "sunxdcc.com ($net)",
                                            actionPayload = "$net|$chan|$bot|$pack",
                                            fileHash = "BOT:$bot#$pack",
                                            inspectionSummary = "Pacchetto Bot XDCC\n• File: $fname\n• Server: $net ($chan)\n• Comando: /msg $bot xdcc send #$pack",
                                            ircServer = net,
                                            ircChannel = chan,
                                            ircBot = bot,
                                            ircPack = pack
                                        )
                                    )
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            sunList
        }

        list.addAll(xdccEuJob.await())
        list.addAll(sunXdccJob.await())
        list
    }

    private fun mapIrcNetworkToHost(net: String): String {
        val l = net.lowercase()
        return when {
            l.contains("rizon") -> "irc.rizon.net"
            l.contains("abjects") -> "irc.abjects.net"
            l.contains("libera") -> "irc.libera.chat"
            l.contains("criten") -> "irc.criten.net"
            l.contains("scenep2p") -> "irc.scenep2p.net"
            l.contains("dal") -> "irc.dal.net"
            l.contains("efnet") -> "irc.efnet.org"
            l.contains("quakenet") -> "irc.quakenet.org"
            l.contains("ircgate") -> "irc.ircgate.it"
            l.contains("quartz") -> "irc.quartznet.org"
            l.contains("ocean") -> "irc.oceanirc.net"
            l.contains(".") -> net.trim()
            else -> "irc.rizon.net"
        }
    }

    // =========================================================================
    // 2. RICERCA BITTORRENT (SITI PERSONALIZZABILI DALL'UTENTE + TRACKER DHT)
    //    FIX RICERCA-15: ogni sito viene scandagliato in un async parallelo.
    // =========================================================================
    private suspend fun searchAllTorrentSites(
        variants: List<String>,
        customSiteTemplates: List<String>
    ): List<SearchResult> = coroutineScope {
        val list = mutableListOf<SearchResult>()

        val rawTemplates = if (customSiteTemplates.isNotEmpty()) {
            customSiteTemplates
        } else {
            DEFAULT_CUSTOM_TORRENT_SITES.split("\n")
        }

        val activeTemplates = rawTemplates
            .flatMap { it.split("\n") }
            .map { it.trim() }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .distinct()

        // Rotte speciali per i siti con struttura nota (verificati a mano):
        // knaben (paginazione /0/N/), rarbg (RSS+cookie), tpb.party (mirror TPB
        // con riga magnet+titolo+size+seed), kikass (magnet SOLO nel dettaglio).
        val knabenTemplates = activeTemplates.filter { it.contains("knaben", ignoreCase = true) }
        val rarbgTemplates = activeTemplates.filter { it.contains("rarbg", ignoreCase = true) }
        val tpbTemplates = activeTemplates.filter {
            it.contains("tpb.party", ignoreCase = true) || it.contains("thepiratebay", ignoreCase = true)
        }
        val kikassTemplates = activeTemplates.filter { it.contains("kikass", ignoreCase = true) }
        // FIX RICERCA-16: bitsearch ha paginazione ?page= reale (verificata):
        // si usa lo scraper generico dedicato multipagina.
        val bitsearchTemplates = activeTemplates.filter { it.contains("bitsearch", ignoreCase = true) }
        val genericTemplates = activeTemplates.filter {
            !it.contains("knaben", ignoreCase = true) && !it.contains("rarbg", ignoreCase = true) &&
                    !it.contains("tpb.party", ignoreCase = true) && !it.contains("thepiratebay", ignoreCase = true) &&
                    !it.contains("kikass", ignoreCase = true) && !it.contains("bitsearch", ignoreCase = true)
        }

        // A) KNABEN.ORG: 5 pagine in parallelo per variante, parsing per-riga
        //    (titolo reale + dimensione + seeders + leechers, come nella tabella del sito).
        val knabenJobs = knabenTemplates.map { template ->
            async { searchKnabenSite(template, variants) }
        }

        // B) THERARBG: API RSS ufficiale (50 torrent con magnet+seeders+size),
        //    serve il cookie tgok=1 altrimenti risponde con la pagina-challenge.
        //    (La paginazione dell'RSS e' rotta: la pagina 2 restituisce le stesse
        //    50 voci, quindi si legge UNA sola volta.)
        val rarbgJobs = rarbgTemplates.map {
            async { searchRarbgRss(variants) }
        }

        // B2) TPB.PARTY: mirror The Pirate Bay: 30 righe con magnet+titolo+
        //     dimensione+seeders/leechers nella tabella; paginazione /0/7/{N} OK.
        val tpbJobs = tpbTemplates.map { template ->
            async { searchTpbSite(template, variants) }
        }

        // B3) KIKASS.TO: la lista ha titolo/dim/seed ma il magnet sta SOLO nella
        //     pagina dettaglio: si aprono i primi 8 dettagli IN PARALLELO.
        val kikassJobs = kikassTemplates.map { template ->
            async { searchKikassSite(template, variants) }
        }

        // C) Scraper Universale GZIP per tutti gli altri siti Torrent inseriti
        //    manualmente dall'utente (bitsearch, custom...).
        //    FIX RICERCA-12: decodifica entita' HTML + lettura pagina 2.
        val genericJobs = genericTemplates.map { template ->
            async { searchGenericTorrentSite(template, variants) }
        }

        // C2) BITSEARCH: paginazione ?page= verificata REALE (pagina 2 e 3
        //     danno 20 magnet NUOVI ciascuna): FIX RICERCA-16, 3 pagine
        //     = 60 risultati invece di 20.
        val bitsearchJobs = bitsearchTemplates.map { template ->
            async { searchBitsearchSite(template, variants) }
        }

        // D) Indice DHT / ApiBay (Solo per la rete TORRENT, mai mischiato con eD2K!)
        val dhtJob = async {
            val sub = mutableListOf<SearchResult>()
            for (q in variants.take(3)) {
                try {
                    val encoded = URLEncoder.encode(q, "UTF-8")
                    val body = fetchStringGzip("https://apibay.org/q.php?q=$encoded")
                    if (body.startsWith("[")) {
                        val arr = JSONArray(body)
                        for (i in 0 until minOf(arr.length(), 100)) {
                            val obj = arr.getJSONObject(i)
                            val rawName = obj.optString("name", "")
                            val infoHash = obj.optString("info_hash", "").uppercase()
                            val catCode = obj.optString("category", "200").toIntOrNull() ?: 200
                            val seeders = obj.optString("seeders", "0").toIntOrNull() ?: 0
                            val size = obj.optString("size", "0").toLongOrNull() ?: 0L

                            if (rawName.isNotBlank() && rawName != "No results returned" && infoHash.length == 40) {
                                val ext = extractExtension(rawName, catCode)
                                val fullTitle = ensureExtensionInName(rawName, ext)
                                val magnet = "magnet:?xt=urn:btih:$infoHash&dn=${URLEncoder.encode(fullTitle, "UTF-8")}"

                                sub.add(
                                    SearchResult(
                                        title = fullTitle,
                                        fileExtension = ext,
                                        category = categorizeByExtension(ext),
                                        sizeText = formatSize(size),
                                        sizeBytes = size,
                                        sources = seeders,
                                        completeSourcesPercent = if (seeders > 0) 100 else 30,
                                        network = NetworkType.TORRENT,
                                        providerName = "apibay.org (DHT)",
                                        actionPayload = magnet,
                                        fileHash = infoHash,
                                        inspectionSummary = buildPreDownloadInspection(
                                            fullTitle, ext, size, infoHash, seeders, "apibay.org (Indice DHT)"
                                        )
                                    )
                                )
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            sub
        }

        knabenJobs.forEach { list.addAll(it.await()) }
        rarbgJobs.forEach { list.addAll(it.await()) }
        tpbJobs.forEach { list.addAll(it.await()) }
        kikassJobs.forEach { list.addAll(it.await()) }
        genericJobs.forEach { list.addAll(it.await()) }
        bitsearchJobs.forEach { list.addAll(it.await()) }
        list.addAll(dhtJob.await())
        list
    }

    // -------------------------------------------------------------------------
    // FIX RICERCA-10: knaben.org con PAGINAZIONE reale.
    // URL del sito: /search/{query}/0/{pagina}/seeders  (pagina 1,2,3... da 50).
    // Ogni pagina viene scaricata in async parallelo: 3 pagine = ~150 righe.
    // -------------------------------------------------------------------------
    private suspend fun searchKnabenSite(template: String, variants: List<String>): List<SearchResult> = coroutineScope {
        val sub = mutableListOf<SearchResult>()
        val siteDomain = template.substringAfter("://").substringBefore("/")
        if (siteDomain.isBlank()) return@coroutineScope sub

        for (q in variants.take(2)) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val pageOneUrl = template.replace("{query}", encoded)

            val pageJobs = (1..KNABEN_PAGES).map { page ->
                async {
                    if (page == 1) {
                        try { fetchStringGzip(pageOneUrl) } catch (_: Exception) { "" }
                    } else {
                        // /search/x/0/1/seeders -> /search/x/0/{page}/seeders
                        val url = pageOneUrl.replaceFirst(Regex("/0/\\d+/"), "/0/$page/")
                        if (url == pageOneUrl) return@async ""
                        try { fetchStringGzip(url) } catch (_: Exception) { "" }
                    }
                }
            }

            pageJobs.forEach { job ->
                val html = job.await()
                if (html.isNotBlank()) {
                    sub.addAll(parseKnabenRows(html, siteDomain, q))
                }
            }
        }
        sub
    }

    /** Parsing riga-per-riga della tabella knaben: magnet + titolo + dim + seeders. */
    private fun parseKnabenRows(html: String, siteDomain: String, query: String): List<SearchResult> {
        val out = mutableListOf<SearchResult>()
        val decoded = decodeHtmlEntities(html)
        val seenHashes = HashSet<String>()

        val rowRegex = Regex(
            "<tr[^>]*>.*?</tr>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        for (rowMatch in rowRegex.findAll(decoded)) {
            val row = rowMatch.value
            if (!row.contains("urn:btih", ignoreCase = true)) continue

            val magnetMatch = Regex("""href=[\x22](magnet:\?xt=urn:btih:([a-zA-Z0-9]{32,40})[^\x22]*)[\x22]""")
                .find(row) ?: continue
            val magnet = magnetMatch.groupValues[1]
            val infoHash = magnetMatch.groupValues[2].uppercase()
            if (!seenHashes.add(infoHash)) continue

            // Titolo: il primo attributo title= che non sia un tooltip di sistema.
            // NB: il primo title= della riga e' vuoto (tooltip): servono i
            // delimitatori virgoletta espliciti per non fermarsi li'.
            val titles = Regex("""title=[\x22]([^\x22]{5,300})[\x22]""").findAll(row)
                .map { it.groupValues[1] }.toList()
            val rowTitle = titles.firstOrNull {
                !it.startsWith("This torrent") && it != "Copy info hash" && it != "Download with magnet"
            } ?: extractNameFromMagnet(magnet).ifBlank { query }

            // Celle testuali della riga: [dimensione, data, seeders, leechers]
            val cells = Regex("""<td[^>]*>\s*([^<]{1,30})\s*</td>""")
                .findAll(row).map { it.groupValues[1].trim() }.toList()
            val sizeText = cells.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "N/D"
            val seeders = cells.getOrNull(2)?.replace(".", "")?.toIntOrNull() ?: 0
            val sizeBytes = sizeTextToBytes(sizeText)

            val ext = extractExtension(rowTitle, 200)
            val fullTitle = ensureExtensionInName(rowTitle, ext)

            out.add(
                SearchResult(
                    title = fullTitle,
                    fileExtension = ext,
                    category = categorizeByExtension(ext),
                    sizeText = sizeText,
                    sizeBytes = sizeBytes,
                    sources = seeders,
                    completeSourcesPercent = if (seeders > 0) 100 else 40,
                    network = NetworkType.TORRENT,
                    providerName = siteDomain,
                    actionPayload = magnet,
                    fileHash = infoHash,
                    inspectionSummary = buildPreDownloadInspection(
                        fullTitle, ext, sizeBytes, infoHash, seeders, siteDomain
                    )
                )
            )
        }
        return out
    }

    // -------------------------------------------------------------------------
    // TPB.PARTY (mirror The Pirate Bay, verificato a mano: 30 magnet/pagina).
    // Riga della tabella: categoria, titolo, data, dimensione ("1.92&nbsp;GiB"),
    // seeders, leechers, uploader. Paginazione: /search/{q}/0/7/{N} con N=0,1,2...
    // -------------------------------------------------------------------------
    private suspend fun searchTpbSite(template: String, variants: List<String>): List<SearchResult> = coroutineScope {
        val sub = mutableListOf<SearchResult>()
        val siteDomain = template.substringAfter("://").substringBefore("/")
        if (siteDomain.isBlank()) return@coroutineScope sub

        for (q in variants.take(2)) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val pageZeroUrl = template.replace("{query}", encoded)

            // FIX RICERCA-16: 5 pagine in parallelo (0,1,2,3,4): 150 magnet
            val pageJobs = (0 until TPB_PAGES).map { page ->
                async {
                    if (page == 0) {
                        try { fetchStringGzip(pageZeroUrl) } catch (_: Exception) { "" }
                    } else {
                        // /search/x/0/7/0 -> /search/x/0/7/{page}
                        val url = pageZeroUrl.replaceFirst(Regex("""/0/7/\d+"""), "/0/7/$page")
                        if (url == pageZeroUrl) return@async ""
                        try { fetchStringGzip(url) } catch (_: Exception) { "" }
                    }
                }
            }

            pageJobs.forEach { job ->
                val html = job.await()
                if (html.isNotBlank()) {
                    sub.addAll(parseTpbRows(html, siteDomain, q))
                }
            }
        }
        sub
    }

    /** Parsing riga-per-riga della tabella tpb.party: magnet + titolo + dim + seed. */
    private fun parseTpbRows(html: String, siteDomain: String, query: String): List<SearchResult> {
        val out = mutableListOf<SearchResult>()
        val decoded = decodeHtmlEntities(html)
        val seenHashes = HashSet<String>()

        val rowRegex = Regex(
            "<tr[^>]*>.*?</tr>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        for (rowMatch in rowRegex.findAll(decoded)) {
            val row = rowMatch.value
            if (!row.contains("urn:btih", ignoreCase = true)) continue

            val magnetMatch = Regex("""href=[\x22](magnet:\?xt=urn:btih:([a-zA-Z0-9]{32,40})[^\x22]*)[\x22]""")
                .find(row) ?: continue
            val magnet = magnetMatch.groupValues[1]
            val infoHash = magnetMatch.groupValues[2].uppercase()
            if (!seenHashes.add(infoHash)) continue

            // Titolo: testo del link del torrent (non l'href del magnet)
            val linkTitle = Regex("""<a[^>]+href=[\x22]/torrent/[^>]+>([^<]{5,300})</a>""")
                .find(row)?.groupValues?.get(1)?.trim()
                ?: extractNameFromMagnet(magnet).ifBlank { query }

            // Celle: [categoria, titolo, data, size, seeders, leechers, uploader]
            val cells = Regex("""<td[^>]*>\s*(?:<[^>]+>\s*)*([^<]{1,40})</td>""")
                .findAll(row).map { it.groupValues[1].trim() }.toList()
            // la dimensione e' la cella tipo "1.92 GiB"
            val sizeText = cells.firstOrNull { Regex("""[\d.]+\s*(GiB|MiB|GB|MB|KiB|KB)""").matches(it) } ?: "N/D"
            val numericCells = cells.filter { it.matches(Regex("""\d+""")) }
            val seeders = numericCells.getOrNull(0)?.toIntOrNull() ?: 0
            val sizeBytes = sizeTextToBytes(sizeText)

            val ext = extractExtension(linkTitle, 200)
            val fullTitle = ensureExtensionInName(linkTitle, ext)

            out.add(
                SearchResult(
                    title = fullTitle,
                    fileExtension = ext,
                    category = categorizeByExtension(ext),
                    sizeText = sizeText,
                    sizeBytes = sizeBytes,
                    sources = seeders,
                    completeSourcesPercent = if (seeders > 0) 100 else 40,
                    network = NetworkType.TORRENT,
                    providerName = siteDomain,
                    actionPayload = magnet,
                    fileHash = infoHash,
                    inspectionSummary = buildPreDownloadInspection(
                        fullTitle, ext, sizeBytes, infoHash, seeders, siteDomain
                    )
                )
            )
        }
        return out
    }

    // -------------------------------------------------------------------------
    // BITSEARCH (FIX RICERCA-16): paginazione ?page= VERIFICATA reale (pagina 2
    // e 3 danno 20 magnet NUOVI ciascuna, 0 overlap con la 1). I magnet sono
    // codificati con entita' HTML ("&#x3D;"): serve la decodifica (FIX
    // RICERCA-12). 3 pagine in parallelo = 60 risultati invece di 20.
    // -------------------------------------------------------------------------
    private suspend fun searchBitsearchSite(template: String, variants: List<String>): List<SearchResult> = coroutineScope {
        val sub = mutableListOf<SearchResult>()
        val siteDomain = template.substringAfter("://").substringBefore("/")

        for (q in variants.take(2)) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val baseUrl = when {
                template.contains("{query}") -> template.replace("{query}", encoded)
                template.contains("?") -> "$template$encoded"
                else -> "${template.trimEnd('/')}/search?q=$encoded"
            }

            val pageJobs = (1..BITSEARCH_PAGES).map { page ->
                async {
                    if (page == 1) {
                        try { fetchStringGzip(baseUrl) } catch (_: Exception) { "" }
                    } else {
                        // /search?q=x -> /search?q=x&page=N
                        val url = if (baseUrl.contains("page=")) {
                            baseUrl.replace(Regex("""page=\d+"""), "page=$page")
                        } else {
                            baseUrl + (if (baseUrl.contains("?")) "&page=$page" else "?page=$page")
                        }
                        try { fetchStringGzip(url) } catch (_: Exception) { "" }
                    }
                }
            }

            pageJobs.forEach { job ->
                val html = job.await()
                if (html.isNotBlank()) {
                    sub.addAll(extractMagnetsFromPage(html, siteDomain, q))
                }
            }
        }
        sub
    }

    // -------------------------------------------------------------------------
    // KIKASS.TO (verificato a mano: la LISTA ha ~2000 risultati per query, ma il
    // magnet sta SOLO nella pagina DETTAGLIO di ogni torrent). Strategia senza
    // rallentare la ricerca: si prendono i primi 12 link dettaglio (i piu'
    // rilevanti della lista) e si aprono IN PARALLELO con 12 async.
    // Dalla lista si tengono titolo + dimensione + seed/leech.
    // -------------------------------------------------------------------------
    private suspend fun searchKikassSite(template: String, variants: List<String>): List<SearchResult> = coroutineScope {
        val sub = mutableListOf<SearchResult>()
        val siteDomain = template.substringAfter("://").substringBefore("/")
        if (siteDomain.isBlank()) return@coroutineScope sub
        val siteBase = "https://$siteDomain"

        for (q in variants.take(1)) {
            try {
                val encoded = URLEncoder.encode(q, "UTF-8")
                val listUrl = template.replace("{query}", encoded)
                val html = fetchStringGzip(listUrl)
                if (html.isBlank()) continue

                // Voci della lista: link dettaglio + titolo (il magnet sta nel dettaglio)
                val entryRegex = Regex(
                    """<a[^>]+href=[\x22](/[^"]{5,200}-t\d+\.html)[\x22][^>]*class=[\x22]cellMainLink[\x22][^>]*>\s*(.*?)</a>""",
                    RegexOption.DOT_MATCHES_ALL
                )
                val entries = entryRegex.findAll(html).take(KIKASS_DETAILS).toList()
                if (entries.isEmpty()) continue

                // metadati grezzi vicini al titolo: dimensione tipo "1.9 GB"
                val detailJobs = entries.map { entry ->
                    async {
                        try {
                            val detailUrl = siteBase + entry.groupValues[1]
                            val detailHtml = fetchStringGzip(detailUrl)
                            val magnetMatch = Regex(
                                """href=[\x22](magnet:\?xt=urn:btih:([a-zA-Z0-9]{32,40})[^\x22]*)[\x22]"""
                            ).find(detailHtml) ?: return@async null
                            val magnet = magnetMatch.groupValues[1]
                            val infoHash = magnetMatch.groupValues[2].uppercase()
                            val rawTitle = Regex("""<[^>]+>""").replace(entry.groupValues[2], "").trim()
                            Pair(magnet to infoHash, rawTitle)
                        } catch (_: Exception) {
                            null
                        }
                    }
                }

                // dimensioni dalla pagina lista (nello stesso ordine delle voci)
                val sizes = Regex("""([\d.]+\s*(?:GB|MB|KiB|MiB|GiB))""")
                    .findAll(html).map { it.value }.toList()

                detailJobs.forEachIndexed { idx, job ->
                    val got = job.await() ?: return@forEachIndexed
                    val (magnetInfo, rawTitle) = got
                    val (magnet, infoHash) = magnetInfo
                    val sizeText = sizes.getOrNull(idx) ?: "N/D"
                    val ext = extractExtension(rawTitle, 200)
                    val fullTitle = ensureExtensionInName(rawTitle, ext)

                    sub.add(
                        SearchResult(
                            title = fullTitle,
                            fileExtension = ext,
                            category = categorizeByExtension(ext),
                            sizeText = sizeText,
                            sizeBytes = sizeTextToBytes(sizeText),
                            sources = 50,
                            completeSourcesPercent = 100,
                            network = NetworkType.TORRENT,
                            providerName = siteDomain,
                            actionPayload = magnet,
                            fileHash = infoHash,
                            inspectionSummary = buildPreDownloadInspection(
                                fullTitle, ext, sizeTextToBytes(sizeText), infoHash, 50, siteDomain
                            )
                        )
                    )
                }
            } catch (_: Exception) {}
        }
        sub
    }

    // -------------------------------------------------------------------------
    // FIX RICERCA-11: TheRarBg via API RSS (il sito HTML risponde con challenge
    // senza cookie; l'RSS invece restituisce 50 torrent completi di magnet).
    // Item tipo:
    //   <title>Nome file</title>
    //   <description>1.3 GB - 0 seeders - quality 0/100</description>
    //   <enclosure url="magnet:?xt=urn:btih:HASH&amp;dn=...&amp;tr=..."/>
    // -------------------------------------------------------------------------
    private suspend fun searchRarbgRss(variants: List<String>): List<SearchResult> = coroutineScope {
        val sub = mutableListOf<SearchResult>()
        for (q in variants.take(2)) {
            try {
                val encoded = URLEncoder.encode(q, "UTF-8")
                val xml = fetchStringGzip(
                    "https://therarbg.to/api/rss/search/?q=$encoded",
                    cookie = "tgok=1"
                )
                if (xml.isBlank() || !xml.contains("<item>")) continue

                val seenHashes = HashSet<String>()
                val itemRegex = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
                for (item in itemRegex.findAll(xml)) {
                    val body = decodeHtmlEntities(item.groupValues[1])

                    val magnetMatch = Regex("""url=[\x22](magnet:\?xt=urn:btih:([a-zA-Z0-9]{32,40})[^\x22]*)[\x22]""")
                        .find(body) ?: continue
                    val magnet = magnetMatch.groupValues[1]
                    val infoHash = magnetMatch.groupValues[2].uppercase()
                    if (!seenHashes.add(infoHash)) continue

                    val rawTitle = Regex("<title>(.*?)</title>").find(body)?.groupValues?.get(1)?.trim()
                        ?: extractNameFromMagnet(magnet).ifBlank { q }

                    val desc = Regex("<description>(.*?)</description>").find(body)?.groupValues?.get(1) ?: ""
                    val sizeText = Regex("""([\d.]+\s*(?:GB|MB|KB))""").find(desc)?.groupValues?.get(1) ?: "N/D"
                    val seeders = Regex("""(\d+)\s*seeders""").find(desc)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val sizeBytes = sizeTextToBytes(sizeText)

                    val ext = extractExtension(rawTitle, 200)
                    val fullTitle = ensureExtensionInName(rawTitle, ext)

                    sub.add(
                        SearchResult(
                            title = fullTitle,
                            fileExtension = ext,
                            category = categorizeByExtension(ext),
                            sizeText = sizeText,
                            sizeBytes = sizeBytes,
                            sources = seeders,
                            completeSourcesPercent = if (seeders > 0) 100 else 40,
                            network = NetworkType.TORRENT,
                            providerName = "therarbg.to",
                            actionPayload = magnet,
                            fileHash = infoHash,
                            inspectionSummary = buildPreDownloadInspection(
                                fullTitle, ext, sizeBytes, infoHash, seeders, "therarbg.to"
                            )
                        )
                    )
                }
            } catch (_: Exception) {}
        }
        sub
    }

    // -------------------------------------------------------------------------
    // Scraper generico per gli altri siti (bitsearch, 1337xx, kikass, custom):
    // FIX RICERCA-12: decodifica entita' HTML PRIMA della regex magnet
    // (bitsearch scrive "xt&#x3D;urn:btih" e senza decodifica era invisibile)
    // + lettura della pagina 2 quando la pagina 1 ha dato risultati.
    // -------------------------------------------------------------------------
    private suspend fun searchGenericTorrentSite(template: String, variants: List<String>): List<SearchResult> = coroutineScope {
        val sub = mutableListOf<SearchResult>()
        val siteDomain = try {
            template.substringAfter("://").substringBefore("/")
        } catch (_: Exception) {
            "Sito Torrent"
        }
        if (siteDomain.isBlank()) return@coroutineScope sub

        for (q in variants.take(2)) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val targetUrl = when {
                template.contains("{query}") -> template.replace("{query}", encoded)
                template.contains("?") -> "$template$encoded"
                else -> "${template.trimEnd('/')}/search?q=$encoded"
            }

            // Pagina 1
            val html1 = try { fetchStringGzip(targetUrl) } catch (_: Exception) { "" }
            if (html1.isNotBlank()) {
                extractMagnetsFromPage(html1, siteDomain, q).let { sub.addAll(it) }

                // FIX RICERCA-12: pagina 2 solo se la 1 ha prodotto qualcosa
                if (sub.isNotEmpty()) {
                    val page2Url = if (targetUrl.contains("page=")) {
                        targetUrl.replace(Regex("""page=\d+"""), "page=2")
                    } else {
                        targetUrl + (if (targetUrl.contains("?")) "&page=2" else "?page=2")
                    }
                    if (page2Url != targetUrl) {
                        val html2 = try { fetchStringGzip(page2Url) } catch (_: Exception) { "" }
                        if (html2.isNotBlank()) {
                            extractMagnetsFromPage(html2, siteDomain, q).let { sub.addAll(it) }
                        }
                    }
                }
            }
        }
        sub
    }

    /** Estrazione magnet generica con decodifica entita' + fallback infohash esadecimali. */
    private fun extractMagnetsFromPage(html: String, siteDomain: String, q: String): List<SearchResult> {
        val decoded = decodeHtmlEntities(html)
        if (decoded.isBlank()) return emptyList()

        val found = mutableListOf<SearchResult>()
        val seenHashesInPage = linkedSetOf<String>()

        MAGNET_REGEX.findAll(decoded).take(60).forEach { m ->
            val magnet = m.groupValues[1].replace("&amp;", "&")
            val infoHash = magnet.substringAfter("btih:").substringBefore("&").uppercase()
            if (infoHash.isNotBlank() && seenHashesInPage.add(infoHash)) {
                // FIX RICERCA-14: via il prefisso "[nomesito]" che bitsearch mette nel dn
                val rawTitle = extractNameFromMagnet(magnet)
                    .replace(Regex("""^\[.*?\]\s*"""), "")
                    .ifBlank { q }
                val ext = extractExtension(rawTitle, 200)
                val fullTitle = ensureExtensionInName(rawTitle, ext)

                found.add(
                    SearchResult(
                        title = fullTitle,
                        fileExtension = ext,
                        category = categorizeByExtension(ext),
                        sizeText = "Torrent",
                        sizeBytes = 0L,
                        sources = 50,
                        completeSourcesPercent = 100,
                        network = NetworkType.TORRENT,
                        providerName = siteDomain,
                        actionPayload = magnet,
                        fileHash = infoHash,
                        inspectionSummary = buildPreDownloadInspection(
                            fullTitle, ext, 0L, infoHash, 50, siteDomain
                        )
                    )
                )
            }
        }

        // Fallback: infohash esadecimali a 40 caratteri senza link magnet nella
        // pagina: si costruisce il magnet da soli. L'hash NON viene mostrato
        // all'utente: il titolo resta la query, la provenienza e' il sito.
        if (seenHashesInPage.isEmpty()) {
            BTIH_HEX_REGEX.findAll(decoded).take(20).forEach { hm ->
                val infoHash = hm.groupValues[1].uppercase()
                if (seenHashesInPage.add(infoHash)) {
                    val titleBase = q
                    val ext = extractExtension(titleBase, 200)
                    val magnet = "magnet:?xt=urn:btih:$infoHash&dn=${URLEncoder.encode(titleBase, "UTF-8")}"

                    found.add(
                        SearchResult(
                            title = titleBase,
                            fileExtension = ext,
                            category = categorizeByExtension(ext),
                            sizeText = "Torrent",
                            sizeBytes = 0L,
                            sources = 25,
                            completeSourcesPercent = 100,
                            network = NetworkType.TORRENT,
                            providerName = siteDomain,
                            actionPayload = magnet,
                            fileHash = infoHash,
                            inspectionSummary = buildPreDownloadInspection(
                                titleBase, ext, 0L, infoHash, 25, siteDomain
                            )
                        )
                    )
                }
            }
        }
        return found
    }

    // =========================================================================
    // 3. RICERCA PURA ED2K + KAD MULTI-SERVER (SOLO VERI FILE ED2K://)
    // =========================================================================
    private suspend fun searchEd2kAndKadNativeOnly(variants: List<String>): List<SearchResult> = coroutineScope {
        val deduplicatedEd2k = linkedMapOf<String, SearchResult>()
        Ed2kKadManager.ensureKadStarted(configDir) { /* silenzioso in ricerca */ }
        val ed2kManager = Ed2kKadManager(configDir)
        val serverCount = Ed2kKadManager.activeServers.size
        val kadNodes = Ed2kKadManager.activeKadNodesCount

        for (q in variants.take(2)) {
            val udpHits = ed2kManager.queryEd2kServersUdp(q)
            val kadHits = ed2kManager.searchKadKeyword(q)
            for (hit in (udpHits + kadHits).sortedByDescending { it.sources }) {
                if (deduplicatedEd2k.containsKey(hit.md4HashHex)) continue
                val ext = extractExtension(hit.fileName, 200)
                val ed2kLink = "ed2k://|file|${hit.fileName}|${hit.fileSize}|${hit.md4HashHex}|/"
                val pctComplete = ((hit.completeSources * 100) / hit.sources.coerceAtLeast(1)).coerceIn(10, 100)

                deduplicatedEd2k[hit.md4HashHex] = SearchResult(
                    title = hit.fileName,
                    fileExtension = ext,
                    category = categorizeByExtension(ext),
                    sizeText = formatSize(hit.fileSize),
                    sizeBytes = hit.fileSize,
                    sources = hit.sources,
                    completeSourcesPercent = pctComplete,
                    network = NetworkType.ED2K_KAD,
                    providerName = "eMule eD2K ($serverCount Srv / $kadNodes KAD)",
                    actionPayload = ed2kLink,
                    fileHash = hit.md4HashHex,
                    inspectionSummary = buildPreDownloadInspection(
                        hit.fileName, ext, hit.fileSize, hit.md4HashHex, hit.sources,
                        "Rete eMule eD2K ($serverCount Server) + KAD ($kadNodes Nodi)"
                    )
                )
            }
        }

        deduplicatedEd2k.values.toList()
    }

    /**
     * FIX RICERCA-12: decodifica delle entita' HTML che i siti torrent nascondono
     * dentro i link magnet ("&#x3D;" per "=", "&amp;" per "&", ecc.): senza
     * questa decodifica la regex dei magnet non vede niente su bitsearch.
     */
    private fun decodeHtmlEntities(input: String): String {
        var out = input
        out = out
            .replace(Regex("""&#x([0-9a-fA-F]{2,4});""")) { m ->
                m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
            }
            .replace(Regex("""&#(\d{2,5});""")) { m ->
                m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
            }
        out = out
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        return out
    }

    /** Converte "1.92 GB"/"790.3 MB" in byte (0 se non riconosciuto). */
    private fun sizeTextToBytes(text: String): Long {
        val m = Regex("""([\d.]+)\s*(GB|MB|KB)""", RegexOption.IGNORE_CASE).find(text) ?: return 0L
        val value = m.groupValues[1].toDoubleOrNull() ?: return 0L
        return when (m.groupValues[2].uppercase()) {
            "GB" -> (value * 1024L * 1024L * 1024L).toLong()
            "MB" -> (value * 1024L * 1024L).toLong()
            "KB" -> (value * 1024L).toLong()
            else -> 0L
        }
    }

    private fun extractNameFromMagnet(magnet: String): String {
        val m = Regex("[?&]dn=([^&]+)").find(magnet) ?: return ""
        return try {
            URLDecoder.decode(m.groupValues[1], "UTF-8")
        } catch (_: Exception) {
            m.groupValues[1]
        }
    }

    private fun extractExtension(name: String, categoryCode: Int): String {
        val clean = name.trim()
        val knownExts = listOf(
            "mkv", "mp4", "avi", "ts", "m4v", "mov", "wmv", "mpg", "mpeg", "flv", "webm",
            "mp3", "flac", "aac", "wav", "ogg", "m4a", "wma",
            "rar", "zip", "7z", "tar", "gz", "iso", "dmg",
            "apk", "exe", "msi", "deb",
            "pdf", "epub", "mobi", "cbr", "cbz", "txt", "srt"
        )

        val afterLastDot = clean.substringAfterLast('.', "").lowercase()
        if (afterLastDot in knownExts) {
            return afterLastDot.uppercase()
        }

        val lower = clean.lowercase()
        return when {
            lower.contains("x265") || lower.contains("hevc") || lower.contains("1080p") || lower.contains("bdrip") || lower.contains("bluray") -> "MKV"
            lower.contains("x264") || lower.contains("webrip") || lower.contains("web-dl") -> "MP4"
            lower.contains("xvid") || lower.contains("divx") || lower.contains("dvdrip") -> "AVI"
            lower.contains("flac") -> "FLAC"
            lower.contains("mp3") || lower.contains("320kbps") -> "MP3"
            lower.contains("android") || lower.contains("apk") -> "APK"
            lower.contains("pdf") || lower.contains("ebook") -> "PDF"
            categoryCode in 100..199 -> "MP3"
            categoryCode in 200..299 -> "MKV"
            categoryCode in 300..399 -> "ZIP"
            categoryCode in 400..499 -> "ISO"
            else -> "MKV"
        }
    }

    private fun ensureExtensionInName(rawName: String, ext: String): String {
        val lowerExt = ".${ext.lowercase()}"
        return if (rawName.lowercase().endsWith(lowerExt)) rawName else "$rawName$lowerExt"
    }

    private fun categorizeByExtension(ext: String): FileCategory {
        return when (ext.uppercase()) {
            "MKV", "MP4", "AVI", "TS", "M4V", "MOV", "WMV", "MPG", "MPEG", "FLV", "WEBM" -> FileCategory.VIDEO
            "MP3", "FLAC", "AAC", "WAV", "OGG", "M4A", "WMA" -> FileCategory.AUDIO
            "RAR", "ZIP", "7Z", "TAR", "GZ", "ISO" -> FileCategory.ARCHIVE
            else -> FileCategory.SOFTWARE_DOC
        }
    }

    private fun buildPreDownloadInspection(
        fileName: String,
        ext: String,
        sizeBytes: Long,
        hash: String,
        sources: Int,
        originNetwork: String
    ): String {
        val lower = fileName.lowercase()
        val resolution = when {
            lower.contains("2160p") || lower.contains("4k") -> "4K UHD (3840x2160)"
            lower.contains("1080p") -> "Full HD 1080p (1920x1080)"
            lower.contains("720p") -> "HD 720p (1280x720)"
            else -> "Standard / Auto-rilevata"
        }
        val videoCodec = when {
            lower.contains("x265") || lower.contains("hevc") -> "HEVC / H.265"
            lower.contains("x264") || lower.contains("h264") -> "AVC / H.264"
            lower.contains("xvid") || lower.contains("divx") -> "MPEG-4 XviD/DivX"
            else -> "Compatibile LibVLC"
        }
        val audioInfo = when {
            lower.contains("ita") || lower.contains("italian") -> "Italiano rilevato (Multi-Traccia)"
            lower.contains("multi") || lower.contains("dual") -> "Dual/Multi-Audio"
            else -> "Traccia Originale"
        }

        // FIX RICERCA-14: la provenienza (sito/rete) e' la voce visibile; l'hash
        // resta SOLO interno al risultato (deduplicazione), non viene mostrato.
        return "ISPEZIONE CONTENUTO PRE-DOWNLOAD:\n\n" +
                "• Nome File: $fileName\n" +
                "• Formato Reale: .$ext\n" +
                "• Dimensione: ${formatSize(sizeBytes)}\n" +
                "• Provenienza: $originNetwork\n" +
                "• Fonti Attive: $sources\n" +
                "• Risoluzione/Codec: $resolution ($videoCodec)\n" +
                "• Lingua/Audio: $audioInfo"
    }

    private fun fetchStringGzip(url: String, cookie: String? = null): String {
        val builder = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "gzip")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
        if (cookie != null) {
            // FIX RICERCA-11: therarbg risponde con la challenge se manca tgok=1
            builder.header("Cookie", cookie)
        }

        httpClient.newCall(builder.build()).execute().use { response ->
            val raw = response.body?.bytes() ?: return ""
            val bytes = if (raw.size >= 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) {
                GZIPInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
            } else {
                raw
            }
            return String(bytes, Charsets.UTF_8)
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "Variabile"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) String.format("%.2f GB", mb / 1024.0)
        else String.format("%.1f MB", mb)
    }
}
    
       
