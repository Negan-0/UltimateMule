package com.ultimatemule.app.streaming

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.CacheControl
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import org.libtorrent4j.*
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_handle_vector
import java.io.ByteArrayInputStream
import java.io.File
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

sealed class TorrentStreamState {
    object Idle : TorrentStreamState()
    data class Buffering(
        val statusText: String,
        val progressPercent: Int = 0,
        val downloadSpeedKbps: Int = 0,
        val peers: Int = 0,
        val torrentTitle: String = ""
    ) : TorrentStreamState()
    data class Ready(
        val videoFile: File,
        val torrentTitle: String = ""
    ) : TorrentStreamState()
    data class Error(val message: String) : TorrentStreamState()
}

/**
 * Motore BitTorrent / DHT puro (libtorrent4j).
 * Gestisce esclusivamente link Magnet, file .torrent e InfoHash (separato da eD2K e mIRC).
 */
class TorrentStreamEngine(private val context: Context) {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        logToFile("FATAL CoroutineExceptionHandler: ${throwable.message}\n${stackTraceToString(throwable)}")
        Log.e("TorrentEngine", "Eccezione intercettata in TorrentStreamEngine", throwable)
        _state.value = TorrentStreamState.Error(
            "Errore BitTorrent: ${throwable.localizedMessage ?: throwable.javaClass.simpleName}"
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private var monitorJob: Job? = null

    private var selectedFileIndex: Int = -1
    private var selectedVideoFile: File? = null
    private var selectedVideoSize: Long = 0L
    private var selectedFileOffset: Long = 0L
    private var currentPieceLength: Long = 256 * 1024L
    private var firstPieceIndex: Int = 0
    private var lastPieceIndex: Int = 0

    private var requiredHeadPieceCount: Int = 6
    private var requiredTailPieceCount: Int = 4
    private var mp4HeaderInspected: Boolean = false

    private var isConfigured: Boolean = false

    // FIX TORRENT-PAUSA-1: handle del torrent corrente, tenuto vivo per
    // pause/resume del download senza perdere i pezzi gia' scaricati.
    @Volatile
    private var currentHandle: TorrentHandle? = null
    /** FIX TORRENT-PAUSA-1: true quando l'utente ha messo in pausa il download. */
    @Volatile
    private var isPausedByUser: Boolean = false
    /** FIX TORRENT-PAUSA-2: notifica "completato" mandata una volta sola. */
    private var completionNotified: Boolean = false
    /** FIX TORRENT-PAUSA-3: il download e' arrivato davvero a 100%. */
    private var isFullyCompleted: Boolean = false

    @Volatile
    var currentTorrentTitle: String = ""
        private set

    private val _state = MutableStateFlow<TorrentStreamState>(TorrentStreamState.Idle)
    val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

    /**
     * FIX TEMP-INCOMING-1: durante il download il torrent viene salvato nella
     * cartella Temp/ (come eMule col .part): il file passa in Incoming/ SOLO
     * quando il download e' davvero completo (vedi onTorrentFullyCompleted).
     */
    private fun resolveTempDir(): File {
        val prefs = context.getSharedPreferences("UltimateMulePrefs", Context.MODE_PRIVATE)
        val defaultPath = File(Environment.getExternalStorageDirectory(), "UltimateMule").absolutePath
        val customBase = prefs.getString("custom_download_path", defaultPath) ?: defaultPath

        if (Environment.isExternalStorageManager()) {
            val temp = File(customBase, "Temp")
            if (temp.mkdirs() || temp.exists()) {
                return temp
            }
        }
        return File(context.cacheDir, "torrent_stream").apply { if (!exists()) mkdirs() }
    }

    /** Cartella finale dei file completati (in alternativa alla cache interna). */
    private fun resolveIncomingDir(): File {
        val prefs = context.getSharedPreferences("UltimateMulePrefs", Context.MODE_PRIVATE)
        val defaultPath = File(Environment.getExternalStorageDirectory(), "UltimateMule").absolutePath
        val customBase = prefs.getString("custom_download_path", defaultPath) ?: defaultPath

        if (Environment.isExternalStorageManager()) {
            val incoming = File(customBase, "Incoming")
            if (incoming.mkdirs() || incoming.exists()) {
                return incoming
            }
        }
        return File(context.cacheDir, "torrent_stream").apply { if (!exists()) mkdirs() }
    }

    private var currentSaveDir: File = File(context.cacheDir, "torrent_stream")

    fun logToFile(message: String) {
        try {
            val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.ITALIAN).format(Date())
            val line = "[$timestamp] $message\n"
            val externalFiles = context.getExternalFilesDir(null) ?: context.filesDir
            File(externalFiles, "torrent_debug.log").appendText(line)
        } catch (_: Throwable) {}
    }

    private fun clearLogFile() {
        try {
            val header = "=== AVVIO SESSIONE BITTORRENT (${LibTorrent.libtorrent4jVersion()}) ===\n"
            val externalFiles = context.getExternalFilesDir(null) ?: context.filesDir
            File(externalFiles, "torrent_debug.log").writeText(header)
        } catch (_: Throwable) {}
    }

    fun startStream(rawInput: String) {
        val previousJob = monitorJob
        monitorJob = scope.launch {
            previousJob?.cancelAndJoin()

            isConfigured = false
            mp4HeaderInspected = false
            selectedFileIndex = -1
            selectedVideoFile = null
            selectedVideoSize = 0L
            selectedFileOffset = 0L
            // FIX TORRENT-PAUSA-1/2/3: reset per la nuova sessione di download
            currentHandle = null
            isPausedByUser = false
            completionNotified = false
            isFullyCompleted = false
            currentTorrentTitle = extractDisplayNameFromInput(rawInput)
            clearLogFile()

            _state.value = TorrentStreamState.Buffering(
                statusText = "Inizializzazione sessione BitTorrent...",
                torrentTitle = currentTorrentTitle
            )

            try {
                val session = getOrStartSession(context)
                applyDynamicSettingsFromPrefs(session)

                removeAllActiveTorrents(session, deleteFiles = false)
                delay(450)

                // FIX TEMP-INCOMING-1: il download parte in Temp/ (non in Incoming/):
                // il file finira' in Incoming/ SOLO al reale 100%.
                currentSaveDir = resolveTempDir().apply { mkdirs() }

                when (val resolved = resolveTorrentInputOnly(rawInput)) {
                    is ResolvedInput.Magnet -> {
                        val magnetTitle = extractDisplayNameFromInput(resolved.magnetUri)
                        if (magnetTitle.isNotBlank()) currentTorrentTitle = magnetTitle

                        _state.value = TorrentStreamState.Buffering(
                            statusText = "Ricerca peer su DHT / PEX / Tracker...",
                            torrentTitle = currentTorrentTitle
                        )
                        session.download(
                            resolved.magnetUri,
                            currentSaveDir,
                            TorrentFlags.SEQUENTIAL_DOWNLOAD
                        )
                    }
                    is ResolvedInput.TorrentFile -> {
                        val ti = TorrentInfo(resolved.file)
                        pinnedSwigObjects.add(ti)
                        if (ti.isValid && !ti.name().isNullOrBlank()) {
                            currentTorrentTitle = cleanTorrentTitle(ti.name())
                        }
                        _state.value = TorrentStreamState.Buffering(
                            statusText = "Apertura descrittore file .torrent...",
                            torrentTitle = currentTorrentTitle
                        )
                        session.download(
                            ti,
                            currentSaveDir,
                            null,
                            null,
                            null,
                            TorrentFlags.SEQUENTIAL_DOWNLOAD
                        )
                    }
                }

                var activeHandle: TorrentHandle? = null

                while (isActive) {
                    delay(450L)

                    if (activeHandle == null || !activeHandle.isValid) {
                        activeHandle = findNewestTorrentHandle(session)
                        if (activeHandle != null && activeHandle.isValid) {
                            pinnedSwigObjects.add(activeHandle)
                            // FIX TORRENT-PAUSA-1: l'handle resta salvato anche
                            // fuori dal loop: serve ai pulsanti PAUSA/RIPRENDI.
                            currentHandle = activeHandle
                            if (isPausedByUser) {
                                try { activeHandle.pause() } catch (_: Throwable) {}
                            }
                        }
                    }

                    val handle = activeHandle ?: continue
                    if (!handle.isValid) continue

                    val status = handle.status(true) ?: continue

                    // FIX PROGRESSO-1: emette lo stato ad OGNI tick (anche quando
                    // il buffer di riproduzione e' gia' pieno): velocita' e
                    // progresso reale restano vivi nella schede Download e
                    // Torrent fino al 100% vero. Il "Buffering" NON viene mai
                    // sostituito da Ready prima del completamento reale.
                    val speedKbps = status.downloadPayloadRate() / 1024
                    val peers = status.numPeers()

                    if (currentTorrentTitle.isBlank() && !status.name().isNullOrBlank()) {
                        currentTorrentTitle = cleanTorrentTitle(status.name())
                    }

                    // FIX COMPLETATO-1: completamento VERO del download (tutti i
                    // pezzi, non il buffer di riproduzione): si sposta in Incoming,
                    // si toglie il torrent dalla sessione (DELETE_FILES libera
                    // Temp/ da ogni residuo) e si esce dal loop di monitoraggio.
                    if (status.isFinished || status.isSeeding) {
                        if (!isFullyCompleted) {
                            isFullyCompleted = true
                            onTorrentFullyCompleted(handle, status)
                            // FIX COMPLETATO-1: il file e' in Incoming/ e la
                            // sessione e' stata pulita: il monitoraggio finisce
                            // qui, cosi' nessuno stato sovrascrive il Ready.
                            break
                        }
                    }

                    if (!status.hasMetadata()) {
                        _state.value = TorrentStreamState.Buffering(
                            statusText = if (isPausedByUser) "In pausa (download fermato, pezzi conservati)"
                            else "Connessione ai peer DHT e recupero metadati...",
                            progressPercent = lastKnownProgressPercent,
                            downloadSpeedKbps = speedKbps,
                            peers = peers,
                            torrentTitle = currentTorrentTitle
                        )
                    } else {
                        // FIX PROGRESSO-1: progresso reale del torrent (0-100)
                        // sempre aggiornato e mostrato; anche in pausa la barra
                        // resta fedele. Il buffer-video non e' piu' usato come
                        // "progresso" mostrato all'utente.
                        val progressValue = status.progress()
                        if (progressValue >= 0f && progressValue <= 1f) {
                            lastKnownProgressPercent = (progressValue * 100f).toInt()
                        }

                        _state.value = TorrentStreamState.Buffering(
                            statusText = if (isPausedByUser) "In pausa (premi RIPRENDI: i pezzi restano sul disco)"
                            else "Scaricamento BitTorrent...",
                            progressPercent = lastKnownProgressPercent,
                            downloadSpeedKbps = speedKbps,
                            peers = peers,
                            torrentTitle = currentTorrentTitle
                        )

                        if (!isConfigured) {
                            configureVideoSelectionOnce(handle)
                        }
                        if (isConfigured) {
                            if (!mp4HeaderInspected && handle.havePiece(firstPieceIndex)) {
                                inspectMp4StructureAndBoostMoov(handle)
                            }
                            if (!isPausedByUser) {
                                maintainSlidingWindowPriorities(handle)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logToFile("ERRORE in startStream: ${e.message}\n${stackTraceToString(e)}")
                _state.value = TorrentStreamState.Error(
                    "Errore BitTorrent: ${e.localizedMessage ?: "Impossibile avviare il torrent"}"
                )
            }
        }
    }

    private fun applyDynamicSettingsFromPrefs(session: SessionManager) {
        try {
            val prefs = context.getSharedPreferences("UltimateMulePrefs", Context.MODE_PRIVATE)
            val enableDht = prefs.getBoolean("ut_dht", true)
            if (enableDht && !session.isDhtRunning) session.startDht()
            else if (!enableDht && session.isDhtRunning) session.stopDht()

            val dlLimitKb = prefs.getString("ut_dl_limit", "0")?.toIntOrNull() ?: 0
            val ulLimitKb = prefs.getString("ut_ul_limit", "0")?.toIntOrNull() ?: 0
            session.downloadRateLimit(dlLimitKb * 1024)
            session.uploadRateLimit(ulLimitKb * 1024)
        } catch (_: Throwable) {}
    }

    private fun findNewestTorrentHandle(session: SessionManager): TorrentHandle? {
        val rawSession = session.swig() ?: return null
        val vector: torrent_handle_vector = rawSession.get_torrents()
        pinnedSwigObjects.add(vector)
        val size = vector.size
        for (i in (size - 1) downTo 0) {
            val th = vector.get(i)
            if (th != null && th.is_valid()) {
                return TorrentHandle(th)
            }
        }
        return null
    }

    private fun configureVideoSelectionOnce(handle: TorrentHandle) {
        if (isConfigured || !handle.isValid) return

        val ti = handle.torrentFile() ?: return
        pinnedSwigObjects.add(ti)
        pinnedSwigObjects.add(ti.swig())

        if (!ti.isValid) return
        val numFiles = ti.numFiles()
        if (numFiles <= 0) return

        val files = ti.files()
        pinnedSwigObjects.add(files)

        var bestIndex = 0
        var maxVideoSize = -1L
        val videoExtensions = listOf(
            ".mp4", ".mkv", ".avi", ".ts", ".webm", ".mov",
            ".m4v", ".flv", ".mpg", ".mpeg", ".m2ts", ".wmv", ".ogv"
        )

        for (i in 0 until numFiles) {
            val name = files.fileName(i).lowercase()
            val size = files.fileSize(i)
            val isVideo = videoExtensions.any { name.endsWith(it) } && !name.contains("sample")
            if (isVideo && size > maxVideoSize) {
                maxVideoSize = size
                bestIndex = i
            }
        }

        if (maxVideoSize == -1L) {
            for (i in 0 until numFiles) {
                val size = files.fileSize(i)
                if (size > maxVideoSize) {
                    maxVideoSize = size
                    bestIndex = i
                }
            }
        }

        selectedFileIndex = bestIndex
        val relPath = files.filePath(selectedFileIndex)
        selectedVideoFile = File(currentSaveDir, relPath)
        selectedVideoSize = files.fileSize(selectedFileIndex).coerceAtLeast(1L)
        selectedFileOffset = files.fileOffset(selectedFileIndex)

        val rawMetadataName = ti.name()?.takeIf { it.isNotBlank() }
            ?: files.fileName(selectedFileIndex)
        val cleanedTitle = cleanTorrentTitle(rawMetadataName)
        if (cleanedTitle.isNotBlank()) {
            currentTorrentTitle = cleanedTitle
        }

        currentPieceLength = ti.pieceLength().toLong().coerceAtLeast(16 * 1024L)
        val totalPieces = ti.numPieces().coerceAtLeast(1)

        firstPieceIndex = (selectedFileOffset / currentPieceLength).toInt().coerceIn(0, totalPieces - 1)
        lastPieceIndex = ((selectedFileOffset + max(0L, selectedVideoSize - 1L)) / currentPieceLength).toInt()
            .coerceIn(firstPieceIndex, totalPieces - 1)

        val totalVideoPieces = (lastPieceIndex - firstPieceIndex + 1).coerceAtLeast(1)

        val piecesFor45Mb = ceil((4.5 * 1024 * 1024) / currentPieceLength.toDouble()).toInt()
        requiredHeadPieceCount = piecesFor45Mb.coerceIn(4, min(24, totalVideoPieces))

        val fileNameLower = selectedVideoFile?.name?.lowercase() ?: ""
        val isMp4Family = fileNameLower.endsWith(".mp4") || fileNameLower.endsWith(".m4v") || fileNameLower.endsWith(".mov")
        val tailBytesTarget = if (isMp4Family) (3.5 * 1024 * 1024) else (1.0 * 1024 * 1024)
        val piecesForTail = ceil(tailBytesTarget / currentPieceLength.toDouble()).toInt()
        requiredTailPieceCount = piecesForTail.coerceIn(2, min(18, totalVideoPieces))

        if (numFiles > 1) {
            val filePriorities = Array(numFiles) { idx ->
                if (idx == selectedFileIndex) Priority.DEFAULT else Priority.IGNORE
            }
            handle.prioritizeFiles(filePriorities)
        }

        try {
            handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)

            handle.piecePriority(firstPieceIndex, Priority.TOP_PRIORITY)
            handle.setPieceDeadline(firstPieceIndex, 50)

            val tailStart = max(firstPieceIndex, lastPieceIndex - requiredTailPieceCount + 1)
            for (p in tailStart..lastPieceIndex) {
                handle.piecePriority(p, Priority.TOP_PRIORITY)
                handle.setPieceDeadline(p, 120 + (p - tailStart) * 60)
            }

            val headEnd = min(lastPieceIndex, firstPieceIndex + requiredHeadPieceCount - 1)
            for (p in (firstPieceIndex + 1)..headEnd) {
                handle.piecePriority(p, Priority.TOP_PRIORITY)
                handle.setPieceDeadline(p, 250 + (p - firstPieceIndex) * 100)
            }
        } catch (_: Throwable) {}

        handle.resume()
        isConfigured = true
    }

    private fun inspectMp4StructureAndBoostMoov(handle: TorrentHandle) {
        val file = selectedVideoFile ?: return
        if (!file.exists() || file.length() < 64) return
        mp4HeaderInspected = true

        val nameLower = file.name.lowercase()
        if (!nameLower.endsWith(".mp4") && !nameLower.endsWith(".m4v") && !nameLower.endsWith(".mov")) {
            return
        }

        try {
            val offsetInFirstPiece = (selectedFileOffset % currentPieceLength).toInt()
            val readableBytesInFirstPiece = currentPieceLength - offsetInFirstPiece
            if (readableBytesInFirstPiece < 64) return

            RandomAccessFile(file, "r").use { raf ->
                var pos = 0L
                val maxScan = min(file.length(), readableBytesInFirstPiece)

                while (pos + 8 <= maxScan) {
                    raf.seek(pos)
                    val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
                    val typeBytes = ByteArray(4)
                    raf.readFully(typeBytes)
                    val boxType = String(typeBytes, Charsets.US_ASCII)

                    val boxSize = when {
                        size32 == 1L -> {
                            if (pos + 16 > maxScan) break
                            raf.readLong()
                        }
                        size32 == 0L -> selectedVideoSize - pos
                        else -> size32
                    }

                    if (boxSize < 8L) break

                    if (boxType == "moov") {
                        val moovEndByte = pos + boxSize + (3L * 1024 * 1024)
                        val neededHeadPieces = ceil(moovEndByte.toDouble() / currentPieceLength.toDouble()).toInt()
                        val totalVideoPieces = (lastPieceIndex - firstPieceIndex + 1).coerceAtLeast(1)
                        requiredHeadPieceCount = max(requiredHeadPieceCount, neededHeadPieces.coerceIn(4, min(30, totalVideoPieces)))
                        requiredTailPieceCount = 1
                        return
                    } else if (boxType == "mdat") {
                        val moovStartOffsetInFile = pos + boxSize
                        if (moovStartOffsetInFile in 1 until selectedVideoSize) {
                            val moovTailBytes = selectedVideoSize - moovStartOffsetInFile
                            val exactMoovPieces = ceil(moovTailBytes.toDouble() / currentPieceLength.toDouble()).toInt() + 1
                            val totalVideoPieces = (lastPieceIndex - firstPieceIndex + 1).coerceAtLeast(1)
                            requiredTailPieceCount = exactMoovPieces.coerceIn(2, min(25, totalVideoPieces))

                            val tailStart = max(firstPieceIndex, lastPieceIndex - requiredTailPieceCount + 1)
                            for (p in tailStart..lastPieceIndex) {
                                if (!handle.havePiece(p)) {
                                    handle.piecePriority(p, Priority.TOP_PRIORITY)
                                    handle.setPieceDeadline(p, 80 + (p - tailStart) * 50)
                                }
                            }
                        }
                        return
                    }

                    pos += boxSize
                }
            }
        } catch (_: Throwable) {}
    }

    private fun maintainSlidingWindowPriorities(handle: TorrentHandle) {
        if (!handle.isValid) return
        try {
            var boosted = 0
            val tailStart = max(firstPieceIndex, lastPieceIndex - requiredTailPieceCount + 1)

            for (p in tailStart..lastPieceIndex) {
                if (!handle.havePiece(p)) {
                    handle.piecePriority(p, Priority.TOP_PRIORITY)
                    handle.setPieceDeadline(p, 100 + boosted * 80)
                    boosted++
                }
            }

            var headBoosted = 0
            for (p in firstPieceIndex..lastPieceIndex) {
                if (!handle.havePiece(p)) {
                    handle.piecePriority(p, Priority.TOP_PRIORITY)
                    handle.setPieceDeadline(p, 250 + headBoosted * 150)
                    headBoosted++
                    if (headBoosted >= 10) break
                }
            }
        } catch (_: Throwable) {}
    }

    private fun removeAllActiveTorrents(session: SessionManager, deleteFiles: Boolean = true) {
        try {
            val rawSession = session.swig() ?: return
            val vector: torrent_handle_vector = rawSession.get_torrents()
            val size = vector.size
            for (i in 0 until size) {
                val th = vector.get(i)
                if (th != null && th.is_valid()) {
                    if (deleteFiles) {
                        session.remove(TorrentHandle(th), SessionHandle.DELETE_FILES)
                    } else {
                        session.remove(TorrentHandle(th))
                    }
                }
            }
            pinnedSwigObjects.clear()
        } catch (e: Throwable) {
            Log.e("TorrentEngine", "Errore pulizia torrent attivi", e)
        }
    }

    fun stopKeepFiles() {
        monitorJob?.cancel()
        monitorJob = null
        scope.launch {
            try {
                val session = sharedSession
                if (session != null && session.isRunning) {
                    removeAllActiveTorrents(session, deleteFiles = false)
                }
            } catch (_: Throwable) {}
            _state.value = TorrentStreamState.Idle
        }
    }

    fun stopAndClearCache() {
        monitorJob?.cancel()
        monitorJob = null
        selectedVideoFile = null
        scope.launch {
            try {
                val session = sharedSession
                if (session != null && session.isRunning) {
                    removeAllActiveTorrents(session, deleteFiles = true)
                    delay(250)
                }
            } catch (_: Throwable) {}
            _state.value = TorrentStreamState.Idle
        }
    }

    // =========================================================================
    // FIX TORRENT-PAUSA-1/2/3: PAUSA / RIPRENDI del download torrent.
    // Come per eMule e mIRC: la PAUSA ferma il download SENZA cancellare i
    // pezzi gia' scaricati (libtorrent li mantiene su disco nella cartella
    // di salvataggio); la RIPRESA riparte ESATTAMENTE da dove era arrivato.
    // =========================================================================

    /**
     * FIX TORRENT-PAUSA-1: mette in pausa il download corrente.
     * handle.pause() sospende il torrent SENZA rimuoverlo dalla sessione:
     * i pezzi scaricati restano su disco e i peer si riallacceranno alla ripresa.
     */
    fun pauseCurrentTorrent() {
        val handle = currentHandle ?: return
        isPausedByUser = true
        try {
            handle.pause()
            logToFile("PAUSA download torrent: pezzi conservati su disco")
            _state.value = TorrentStreamState.Buffering(
                statusText = "In pausa (premi RIPRENDI per continuare dal punto esatto)",
                progressPercent = lastKnownProgressPercent,
                downloadSpeedKbps = 0,
                peers = 0,
                torrentTitle = currentTorrentTitle
            )
        } catch (e: Throwable) {
            logToFile("Errore pausa torrent: ${e.message}")
        }
    }

    /**
     * FIX TORRENT-PAUSA-1: riprende il download messo in pausa: handle.resume()
     * riattiva lo STESSO torrent: nessun pezzo si riscarica, si prosegue.
     */
    fun resumeCurrentTorrent() {
        val handle = currentHandle ?: return
        isPausedByUser = false
        try {
            handle.resume()
            logToFile("RIPRESA download torrent: continuo dai pezzi gia' ottenuti")
            _state.value = TorrentStreamState.Buffering(
                statusText = "Ripresa dal punto esatto...",
                progressPercent = lastKnownProgressPercent,
                downloadSpeedKbps = 0,
                peers = 0,
                torrentTitle = currentTorrentTitle
            )
        } catch (e: Throwable) {
            logToFile("Errore ripresa torrent: ${e.message}")
        }
    }

    /** true se il download corrente e' in pausa (per la UI: PAUSA <-> RIPRENDI). */
    fun isTorrentPausedByUser(): Boolean = isPausedByUser

    /** true se il torrent corrente e' arrivato davvero al 100%. */
    fun isTorrentFullyCompleted(): Boolean = isFullyCompleted

    /**
     * FIX ANTEPRIMA-TORRENT: file video corrente per l'ANTEPRIMA VLC mentre
     * scarica (il file .part del torrent e' gia' sul disco via libtorrent:
     * i primi pezzi sequenziali ci sono, quindi si puo' guardare come eMule).
     */
    fun getCurrentVideoFileForPreview(): File? {
        val videoFile = selectedVideoFile ?: return null
        return if (videoFile.exists() && videoFile.length() > 0L) videoFile else null
    }

    /**
     * FIX ELIMINA-CONFERMA-1: nome del file in download (con estensione) da
     * mostrare nel dialog di conferma ELIMINA: "spiderman.mkv".
     */
    fun getCurrentFileNameForDelete(): String {
        val name = selectedVideoFile?.name?.takeIf { it.isNotBlank() }
            ?: currentTorrentTitle.ifBlank { "torrent" }
        // se manca l'estensione si aggiunge quella tipica del contenuto
        return if (name.contains('.')) name else "$name.mkv"
    }

    /**
     * FIX ELIMINA-CONFERMA-1: ELIMINA totale del download corrente:
     * interrompe il torrent, cancella i file parziali in Temp/ (cache pulita)
     * e riporta l'engine in Idle. Il file COMPLETO in Incoming non viene
     * toccato (quello e' un file finale dell'utente).
     */
    fun deleteCurrentTorrent() {
        val saveDir = currentSaveDir
        monitorJob?.cancel()
        monitorJob = null
        selectedVideoFile = null
        scope.launch {
            try {
                val session = sharedSession
                if (session != null && session.isRunning) {
                    removeAllActiveTorrents(session, deleteFiles = true)
                    delay(250)
                }
            } catch (_: Throwable) {}
            // FIX ELIMINA-CONFERMA-1: pulizia dei residui in Temp/ anche se la
            // sessione non ha cancellato tutto (file .part, pezzi sparsi).
            try {
                saveDir.listFiles()?.forEach { f ->
                    val n = f.name.lowercase()
                    if (n.endsWith(".part") || n.endsWith(".resume") || n.endsWith(".pfcl") ||
                        n.startsWith(".resume") || n.startsWith("remote_")
                    ) {
                        f.delete()
                    }
                }
            } catch (_: Throwable) {}
            currentHandle = null
            isPausedByUser = false
            isFullyCompleted = false
            completionNotified = false
            _state.value = TorrentStreamState.Idle
        }
    }

    /** Ultimo progresso noto (0-100) per mostrare la barra durante la pausa. */
    private var lastKnownProgressPercent: Int = 0

    /**
     * FIX COMPLETATO-1 + FIX TEMP-INCOMING-1: completamento REALE del torrent:
     * 1) il file viene SPOSTATO da Temp/ a Incoming/;
     * 2) il torrent viene RIMOSSO dalla sessione con DELETE_FILES: libtorrent
     *    stesso rimuove i suoi file di supporto e il file gia' spostato non
     *    puo' essere ricreato (quindi NESSUN duplicato resta in Temp/);
     * 3) si emette Ready con il file in Incoming;
     * 4) notifica "nomefile completato (BitTorrent)" con suono, una volta sola;
     * 5) sweep finale di Temp/ contro ogni residuo (cartelle torrent incluse).
     */
    private fun onTorrentFullyCompleted(handle: TorrentHandle, status: TorrentStatus) {
        try {
            val videoFile = selectedVideoFile
            val movedFile = moveTorrentToIncoming(videoFile)

            _state.value = TorrentStreamState.Ready(
                videoFile = movedFile ?: videoFile ?: File(resolveIncomingDir(), currentTorrentTitle),
                torrentTitle = currentTorrentTitle.ifBlank { movedFile?.name ?: videoFile?.name ?: "Torrent" }
            )

            if (!completionNotified) {
                completionNotified = true
                val displayTitle = currentTorrentTitle.ifBlank {
                    selectedVideoFile?.name ?: "Torrent"
                }
                // FIX NOTIFY-1: "Superman completato" visiva + audio anche per torrent
                com.ultimatemule.app.ed2k.DownloadNotifier.onCompleted(displayTitle, "BitTorrent")
                logToFile("Completato al 100%: $displayTitle (notifica inviata, file in Incoming)")
            }

            // FIX DOPPIO-FILE-1: il file completato vive SOLO in Incoming/.
            // Il torrent esce dalla sessione con DELETE_FILES: cosi' libtorrent
            // non ricrea il file in Temp/ (era la causa del doppio file) e
            // Temp/ non conserva tracce del download finito.
            try {
                currentHandle = null
                val session = getOrStartSession(context)
                try {
                    session.remove(handle, SessionHandle.DELETE_FILES)
                } catch (_: Throwable) {}
                // il tempo di grazia per la rimozione asincrona di libtorrent
                // non richiede delay() sospensivo: lo sweep finale sotto copre
                // ogni residuo comunque rimasto.
            } catch (_: Throwable) {}

            sweepTempResidues()
        } catch (e: Throwable) {
            logToFile("Errore in completamento torrent: ${e.message}")
        }
    }

    /**
     * FIX DOPPIO-FILE-1: spazzatura finale di Temp/: cancella i residui del
     * torrent completato (file .resume/.pfcl, cartelle del torrent, file con
     * lo stesso nome) cosi' il completato resta SOLO in Incoming/ e la scheda
     * File non lo mostra piu' tra gli incompleti.
     */
    private fun sweepTempResidues() {
        try {
            val tempDir = resolveTempDir()
            val srcName = selectedVideoFile?.name?.lowercase()
            val srcNoExt = srcName?.removeSuffix(".part")?.substringBeforeLast('.')
            val srcTitleKey = normalizeKey(currentTorrentTitle)

            // 1) file di supporto libtorrent in Temp/
            tempDir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val n = f.name.lowercase()
                if (n.endsWith(".resume") || n.endsWith(".pfcl") ||
                    n.startsWith(".resume") || n.startsWith("remote_")
                ) {
                    f.delete()
                }
            }

            // 2) cartelle torrent (torrent multi-file: "NomeTorrent/" con il
            //    video gia' spostato via) e file col nome del torrent
            tempDir.listFiles()?.forEach { dirOrFile ->
                val n = dirOrFile.name.lowercase()
                val nNoExt = n.removeSuffix(".part").substringBeforeLast('.')
                val nKey = normalizeKey(dirOrFile.name)
                val isResidue = (dirOrFile.isDirectory && nKey == srcTitleKey && srcTitleKey.isNotBlank()) ||
                    (dirOrFile.isFile && srcName != null && (n == srcName ||
                        (srcNoExt != null && nNoExt == srcNoExt)))
                if (isResidue) {
                    if (dirOrFile.isDirectory) dirOrFile.deleteRecursively()
                    else dirOrFile.delete()
                }
            }
            logToFile("Sweep Temp/ completato: residui del torrent rimossi")
        } catch (e: Throwable) {
            logToFile("Errore sweep Temp/: ${e.message}")
        }
    }

    /** Chiave normalizzata per confronti nome-filename (punti/spazi/underscore uguali). */
    private fun normalizeKey(raw: String): String {
        return raw.lowercase()
            .replace(".", "")
            .replace("_", "")
            .replace(" ", "")
            .trim()
    }

    /**
     * FIX TEMP-INCOMING-1: sposta il file completato da Temp/ a Incoming/.
     * Supporta anche i torrent multi-file (cartella con dentro il video):
     * si sposta il file video piu' grande; se non si trova si copia il file
     * piu' grande presente nella cartella di salvataggio del torrent.
     * Ritorna il file ORA in Incoming/ (o null se non spostabile).
     */
    private fun moveTorrentToIncoming(videoFile: File?): File? {
        try {
            val incoming = resolveIncomingDir().apply { mkdirs() }
            val src = videoFile?.takeIf { it.exists() && it.length() > 0L }
                ?: currentSaveDir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.length() }
                ?: return null

            val dst = File(incoming, src.name)
            if (dst.exists()) {
                // FIX DOPPIO-FILE-1: gia' presente in Incoming: la copia Temp
                // va comunque ELIMINATA (il file completato esiste una volta
                // sola); sovrascrive solo se la sorgente e' piu' grande.
                if (dst.length() < src.length()) {
                    dst.delete()
                } else {
                    src.delete()
                    logToFile("Incoming gia' aveva ${dst.name}: copia Temp eliminata")
                    return dst
                }
            }

            // rinomina .part -> nome finale se il file ancora lo ha
            val finalDst = if (dst.name.endsWith(".part")) {
                File(incoming, dst.name.removeSuffix(".part"))
            } else dst

            val ok = src.renameTo(finalDst)
            if (!ok) {
                // fallback cross-device: copia + cancella
                src.copyTo(finalDst, overwrite = true)
                src.delete()
            }

            // FIX ELIMINA-CACHE-1: pulizia dei file di supporto del torrent
            // (.fastresume/.pfcl rimasti in Temp): la cartella Temp non
            // conserva tracce del download completato.
            try {
                currentSaveDir.listFiles()?.forEach { f ->
                    val n = f.name.lowercase()
                    if (n.endsWith(".resume") || n.endsWith(".pfcl") ||
                        n.startsWith(".resume") || n.startsWith("remote_")
                    ) {
                        f.delete()
                    }
                }
            } catch (_: Throwable) {}

            // FIX DOPPIO-FILE-1: torrent multi-file: si ELIMINA anche la
            // cartella del torrent in Temp/ (il video e' gia' in Incoming).
            try {
                if (src.parentFile != null && src.parentFile != incoming &&
                    src.parentFile.absolutePath != currentSaveDir.parentFile?.absolutePath
                ) {
                    src.parentFile.deleteRecursively()
                }
            } catch (_: Throwable) {}

            logToFile("File completato spostato: ${finalDst.name} -> Incoming/")
            return finalDst
        } catch (e: Throwable) {
            logToFile("Errore spostamento in Incoming: ${e.message}")
            return videoFile
        }
    }

    private sealed class ResolvedInput {
        data class Magnet(val magnetUri: String) : ResolvedInput()
        data class TorrentFile(val file: File) : ResolvedInput()
    }

    private fun resolveTorrentInputOnly(raw: String): ResolvedInput {
        val trimmed = raw.trim()
            .replace("&amp;", "&")
            .replace("\n", "")
            .replace("\r", "")

        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            val bytes = downloadWithOkHttpGzip(trimmed)
            val extractedMagnet = extractMagnetOrHashFromBytes(bytes)
            return if (extractedMagnet != null) {
                ResolvedInput.Magnet(appendDefaultTrackers(extractedMagnet))
            } else {
                val tempTorrent = File(currentSaveDir, "remote_${System.currentTimeMillis()}.torrent")
                tempTorrent.writeBytes(bytes)
                ResolvedInput.TorrentFile(tempTorrent)
            }
        }

        val localFile = when {
            trimmed.startsWith("file://") -> Uri.parse(trimmed).path?.let { File(it) }
            trimmed.startsWith("/") -> File(trimmed)
            else -> null
        }

        if (localFile != null && localFile.exists()) {
            val extractedMagnet = extractMagnetOrHashFromBytes(localFile.readBytes())
            return if (extractedMagnet != null) {
                ResolvedInput.Magnet(appendDefaultTrackers(extractedMagnet))
            } else {
                ResolvedInput.TorrentFile(localFile)
            }
        }

        if (trimmed.startsWith("magnet:?", ignoreCase = true)) {
            return ResolvedInput.Magnet(appendDefaultTrackers(trimmed))
        }

        val cleanHash = trimmed.removePrefix("urn:btih:").trim()
        if (cleanHash.matches(INFOHASH_HEX_REGEX) || cleanHash.matches(INFOHASH_BASE32_REGEX)) {
            val magnet = "magnet:?xt=urn:btih:$cleanHash"
            return ResolvedInput.Magnet(appendDefaultTrackers(magnet))
        }

        throw IllegalArgumentException("Inserisci un link Magnet valido, un InfoHash o un URL .torrent.")
    }

    private fun downloadWithOkHttpGzip(url: String): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "gzip")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            val rawBytes = response.body?.bytes() ?: ByteArray(0)
            if (rawBytes.isEmpty()) {
                throw IllegalStateException("Risposta vuota")
            }
            val isGzipped = rawBytes.size >= 2 &&
                rawBytes[0] == 0x1f.toByte() &&
                rawBytes[1] == 0x8b.toByte()

            return if (isGzipped) {
                GZIPInputStream(ByteArrayInputStream(rawBytes)).use { it.readBytes() }
            } else {
                rawBytes
            }
        }
    }

    private fun stackTraceToString(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }

    companion object {
        private val INFOHASH_HEX_REGEX = Regex("^[0-9a-fA-F]{40}$")
        private val INFOHASH_BASE32_REGEX = Regex("^[a-zA-Z2-7]{32}$")
        private val MAGNET_IN_TEXT_REGEX = Regex("(magnet:\\?[^\\s\"'<>]+)", RegexOption.IGNORE_CASE)
        private val MAGNET_DN_REGEX = Regex("[?&]dn=([^&]+)", RegexOption.IGNORE_CASE)

        private val pinnedSwigObjects: MutableList<Any> = Collections.synchronizedList(mutableListOf())

        private val okHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
                .build()
        }

        @Volatile
        private var sharedSession: SessionManager? = null
        private val sessionLock = Any()

        private fun getOrStartSession(context: Context): SessionManager {
            synchronized(sessionLock) {
                val existing = sharedSession
                if (existing != null && existing.isRunning) {
                    return existing
                }
                val prefs = context.getSharedPreferences("UltimateMulePrefs", Context.MODE_PRIVATE)
                val maxConn = prefs.getString("ut_max_conn", "300")?.toIntOrNull() ?: 300
                val maxActive = prefs.getString("ut_max_active", "6")?.toIntOrNull() ?: 6
                val dlLimit = (prefs.getString("ut_dl_limit", "0")?.toIntOrNull() ?: 0) * 1024
                val ulLimit = (prefs.getString("ut_ul_limit", "0")?.toIntOrNull() ?: 0) * 1024

                val newSession = SessionManager()
                try {
                    val sp = SettingsPack()
                    sp.connectionsLimit(maxConn)
                    sp.maxPeerlistSize(2000)
                    sp.downloadRateLimit(dlLimit)
                    sp.uploadRateLimit(ulLimit)
                    sp.activeDownloads(maxActive)
                    sp.setString(
                        settings_pack.string_types.dht_bootstrap_nodes.swigValue(),
                        "router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881,dht.aelitis.com:6881,dht.libtorrent.org:25401"
                    )
                    val params = SessionParams(sp)
                    newSession.start(params)
                } catch (_: Throwable) {
                    newSession.start()
                }
                sharedSession = newSession
                return newSession
            }
        }

        private val DEFAULT_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker1.bt.moack.co.kr:80/announce",
            "http://tracker.opentrackr.org:1337/announce"
        )

        fun extractDisplayNameFromInput(input: String): String {
            val match = MAGNET_DN_REGEX.find(input) ?: return ""
            val encoded = match.groupValues.getOrNull(1) ?: return ""
            return try {
                cleanTorrentTitle(URLDecoder.decode(encoded, "UTF-8"))
            } catch (_: Exception) {
                cleanTorrentTitle(Uri.decode(encoded))
            }
        }

        fun cleanTorrentTitle(rawName: String?): String {
            if (rawName.isNullOrBlank()) return ""
            return rawName
                .replace(Regex("\\.(mp4|mkv|avi|ts|webm|mov|m4v|flv|mpg|mpeg)$", RegexOption.IGNORE_CASE), "")
                .replace('.', ' ')
                .replace('_', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        fun extractMagnetOrHashFromBytes(bytes: ByteArray): String? {
            if (bytes.isEmpty()) return null
            val text = try {
                String(bytes, Charsets.UTF_8).trim().replace("&amp;", "&")
            } catch (_: Exception) {
                return null
            }

            val magnetMatch = MAGNET_IN_TEXT_REGEX.find(text)
            if (magnetMatch != null) {
                return magnetMatch.value.trim()
            }

            val firstLine = text.lineSequence().firstOrNull()?.trim()?.removePrefix("urn:btih:")?.trim() ?: ""
            if (firstLine.matches(INFOHASH_HEX_REGEX) || firstLine.matches(INFOHASH_BASE32_REGEX)) {
                return "magnet:?xt=urn:btih:$firstLine"
            }

            return null
        }

        private fun appendDefaultTrackers(magnetUri: String): String {
            val sb = StringBuilder(magnetUri.trim())
            for (tr in DEFAULT_TRACKERS) {
                val encoded = Uri.encode(tr)
                if (!magnetUri.contains(tr, ignoreCase = true) && !magnetUri.contains(encoded, ignoreCase = true)) {
                    sb.append("&tr=").append(encoded)
                }
            }
            return sb.toString()
        }
    }
}
