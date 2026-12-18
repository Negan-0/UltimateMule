package com.ultimatemule.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.StrictMode
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ultimatemule.app.ed2k.DownloadNotifier
import com.ultimatemule.app.ed2k.Ed2kKadManager
import com.ultimatemule.app.irc.IrcXdccEngine
import com.ultimatemule.app.player.VlcPlayerManager
import com.ultimatemule.app.search.GlobalSearchEngine
import com.ultimatemule.app.service.P2PEngineService
import com.ultimatemule.app.streaming.TorrentStreamEngine
import com.ultimatemule.app.streaming.TorrentStreamState
import com.ultimatemule.app.ui.ArchiveScreenBuilder
import com.ultimatemule.app.ui.OnboardingWizard
import com.ultimatemule.app.ui.SettingsScreenBuilder
import com.ultimatemule.app.ui.UiComponents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : Activity() {

    private val mainScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // Contenitore Scroll Principale
    private lateinit var contentScroll: ScrollView

    // Le 7 Sezioni UI
    private lateinit var screenNetworks: LinearLayout
    private lateinit var screenSearch: LinearLayout
    private lateinit var screenTorrent: LinearLayout
    private lateinit var screenIrc: LinearLayout
    private lateinit var screenFilesVlc: LinearLayout
    private lateinit var screenArchive: LinearLayout
    private lateinit var screenSettings: LinearLayout

    private val navItems = mutableListOf<LinearLayout>()

    // Riferimenti di stato globali condivisi con le schermate
    lateinit var topStatusBanner: TextView
    lateinit var btnGlobalConnectToggle: Button
    lateinit var serverListLog: TextView
    var selectedEd2kConnectionMode = 0

    // Motori P2P + Player + Wizard
    lateinit var ed2kManager: Ed2kKadManager
    lateinit var torrentEngine: TorrentStreamEngine
    var ircEngine: IrcXdccEngine? = null
    lateinit var vlcManager: VlcPlayerManager
    lateinit var searchEngine: GlobalSearchEngine
    private lateinit var onboardingWizard: OnboardingWizard

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())

        val configDir = File(UiComponents.getBaseMulePath(this), "Config")
        DownloadNotifier.init(this)
        ed2kManager = Ed2kKadManager(configDir)
        torrentEngine = TorrentStreamEngine(this)
        vlcManager = VlcPlayerManager(this)
        searchEngine = GlobalSearchEngine(configDir)
        onboardingWizard = OnboardingWizard(this)

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111318"))
        }

        // --- BARRA SUPERIORE ---
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1E2430"))
            setPadding(20, 14, 20, 14)
        }

        topStatusBanner = TextView(this).apply {
            text = "UltimateMule  |  Pronto"
            textSize = 11f
            setTextColor(Color.parseColor("#E5E7EB"))
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnQuickDisconnect = UiComponents.compactRowButton(this, "SCOLLEGA RETI", "#991B1B", 0f) {
            disconnectAllNetworks()
        }

        topBar.addView(topStatusBanner)
        topBar.addView(btnQuickDisconnect)
        rootLayout.addView(topBar)

        // --- CONTENITORE SCHERMATE CON SCROLL ---
        contentScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val contentHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 16, 22, 28)
        }

        // Istanziamo le 7 schermate
        screenNetworks = com.ultimatemule.app.ui.NetworksScreenBuilder.build(this)
        screenSearch = com.ultimatemule.app.ui.SearchScreenBuilder.build(this)
        screenTorrent = com.ultimatemule.app.ui.TorrentScreenBuilder.build(this)
        screenIrc = com.ultimatemule.app.ui.IrcScreenBuilder.build(this)
        screenFilesVlc = com.ultimatemule.app.ui.FilesVlcScreenBuilder.build(this)
        screenArchive = ArchiveScreenBuilder.build(this)
        screenSettings = SettingsScreenBuilder.build(this)

        contentHolder.addView(screenNetworks)
        contentHolder.addView(screenSearch)
        contentHolder.addView(screenTorrent)
        contentHolder.addView(screenIrc)
        contentHolder.addView(screenFilesVlc)
        contentHolder.addView(screenArchive)
        contentHolder.addView(screenSettings)

        contentScroll.addView(contentHolder)
        rootLayout.addView(contentScroll)

        // --- BARRA NAV INFERIORE ---
        val bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#181C24"))
        }

        val tabs = listOf(
            R.drawable.ic_networks to "Reti",
            R.drawable.ic_search to "Cerca",
            R.drawable.ic_torrent to "Torrent",
            R.drawable.ic_irc to "mIRC",
            R.drawable.ic_transfers to "Download",
            R.drawable.ic_nav_archive to "Archivio",
            R.drawable.ic_settings to "Opzioni"
        )
        tabs.forEachIndexed { idx, pair ->
            val navItem = UiComponents.createBottomNavItem(this, pair.first, pair.second, idx) {
                selectScreen(it)
            }
            navItems.add(navItem)
            bottomNav.addView(navItem)
        }

        rootLayout.addView(bottomNav)
        setContentView(rootLayout)

        observeEd2kEngineState()
        observeTorrentEngineState()
        observeDccEngineState()

        try {
            P2PEngineService.updateNotificationStatus(this, "Servizio P2P pronto")
        } catch (_: Throwable) {}

        selectScreen(0)
    }

    override fun onResume() {
        super.onResume()
        onboardingWizard.checkAndRunNextStep()
    }

    fun selectScreen(index: Int) {
        if (::contentScroll.isInitialized) {
            contentScroll.scrollTo(0, 0)
        }

        screenNetworks.visibility = if (index == 0) View.VISIBLE else View.GONE
        screenSearch.visibility = if (index == 1) View.VISIBLE else View.GONE
        screenTorrent.visibility = if (index == 2) View.VISIBLE else View.GONE
        screenIrc.visibility = if (index == 3) View.VISIBLE else View.GONE
        screenFilesVlc.visibility = if (index == 4) View.VISIBLE else View.GONE
        screenArchive.visibility = if (index == 5) View.VISIBLE else View.GONE
        screenSettings.visibility = if (index == 6) View.VISIBLE else View.GONE

        navItems.forEachIndexed { idx, layout ->
            val icon = layout.getChildAt(0) as ImageView
            val label = layout.getChildAt(1) as TextView
            if (idx == index) {
                layout.setBackgroundColor(Color.parseColor("#252B38"))
                icon.setColorFilter(Color.parseColor("#38BDF8"))
                label.setTextColor(Color.parseColor("#38BDF8"))
                label.setTypeface(null, Typeface.BOLD)
            } else {
                layout.setBackgroundColor(Color.TRANSPARENT)
                icon.setColorFilter(Color.parseColor("#9CA3AF"))
                label.setTextColor(Color.parseColor("#9CA3AF"))
                label.setTypeface(null, Typeface.NORMAL)
            }
        }

        if (index == 4) {
            // FIX DCC-SCHEDA-1: aprendo la scheda Download si riaggiornano le
            // righe mIRC (i .part in Temp sopravvivono anche a engine nullo).
            com.ultimatemule.app.ui.FilesVlcScreenBuilder.updateDccTransfers(this)
            com.ultimatemule.app.ui.FilesVlcScreenBuilder.refreshFiles(this)
        } else if (index == 5) {
            ArchiveScreenBuilder.refreshFiles(this)
        } else if (index == 1) {
            // FIX STATO-LIVE-1: riaprendo la scheda Ricerca gli stati dei
            // risultati si ricalcolano (eliminato un file? download finito?
            // il bottone cambia da solo senza rifare la ricerca).
            com.ultimatemule.app.ui.SearchScreenBuilder.refreshCurrentResults(this)
        }
    }

    private fun disconnectAllNetworks() {
        Ed2kKadManager.disconnectAll()
        com.ultimatemule.app.ui.IrcScreenBuilder.disconnectIrc(this)
        torrentEngine.stopKeepFiles()
        vlcManager.stopAndDetach()
        try {
            stopService(Intent(this, P2PEngineService::class.java))
        } catch (_: Throwable) {}

        topStatusBanner.text = "UltimateMule  |  DISCONNESSO"
        Toast.makeText(this, "Scollegato da tutte le reti P2P.", Toast.LENGTH_SHORT).show()
    }

    private fun observeEd2kEngineState() {
        mainScope.launch {
            Ed2kKadManager.transfers.collect { list ->
                com.ultimatemule.app.ui.FilesVlcScreenBuilder.updateEd2kTransfers(this@MainActivity, list)
            }
        }
    }

    private fun observeTorrentEngineState() {
        mainScope.launch {
            torrentEngine.state.collect { state ->
                com.ultimatemule.app.ui.FilesVlcScreenBuilder.updateTorrentState(this@MainActivity, state)
                // FIX STATO-LIVE-1: quando il torrent COMPLETA (Ready) o viene
                // rimosso (Idle, es. ELIMINA) i bottoni della scheda Ricerca
                // si aggiornano da soli: arancione DOWNLOAD -> blu COMPLETATO,
                // o qualsiasi stato -> verde SCARICA dopo l'eliminazione.
                if (state is TorrentStreamState.Ready || state is TorrentStreamState.Idle) {
                    com.ultimatemule.app.ui.SearchScreenBuilder.refreshCurrentResults(this@MainActivity)
                }
            }
        }
    }

    /**
     * FIX DCC-SCHEDA-1: i download DCC di mIRC finiscono nella scheda Download:
     * si osserva la StateFlow dell'engine (presente anche a engine nullo per
     *che e' nel companion object) e si ridisegnano le righe mIRC.
     */
    private fun observeDccEngineState() {
        mainScope.launch {
            com.ultimatemule.app.irc.IrcXdccEngine.dccTransfers.collect { _ ->
                com.ultimatemule.app.ui.FilesVlcScreenBuilder.updateDccTransfers(this@MainActivity)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainScope.cancel()
        vlcManager.release()
    }
}
