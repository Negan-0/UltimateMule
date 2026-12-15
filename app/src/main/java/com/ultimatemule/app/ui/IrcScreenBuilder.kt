package com.ultimatemule.app.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.widget.ScrollView
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.ultimatemule.app.MainActivity
import com.ultimatemule.app.irc.IrcXdccEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

object IrcScreenBuilder {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private lateinit var ircServerInput: EditText
    private lateinit var btnIrcConnectToggle: Button
    private lateinit var ircActiveChannelsBanner: TextView
    private lateinit var ircLogContainer: LinearLayout
    private lateinit var ircCommandInput: EditText
    private lateinit var ircProgressBar: ProgressBar
    private lateinit var ircProgressLabel: TextView
    private lateinit var ircChannelFilesContainer: LinearLayout

    private var isIrcConnectedState = false
    /** FIX IRC-5: attivita' ospite (serve ai click sui link dopo la build). */
    private var hostActivity: MainActivity? = null
    /** FIX IRC-5: URL e link che i bot/canali scrivono in chat, notice o topic. */
    private val linkRegex = Regex(
        """(?:https?://|www\.|magnet:\?xt=urn:btih:|ed2k://\|file\|)[^\s<>"\x01-\x1f]+"""
    )
    /** FIX IRC-5: colori/grassetti IRC da ripulire prima di stampare la riga. */
    private val ircFormattingRegex = Regex("""\x03\d{0,2}(,\d{1,2})?|[\x02\x0F\x16\x1D\x1F]""")
    private const val MAX_LOG_ROWS = 16
    private val scannedChannels = mutableListOf<IrcXdccEngine.IrcChannelInfo>()
    private val discoveredChannelPacks = linkedMapOf<String, IrcXdccEngine.ChannelPackItem>()
    /** FIX IRC-6: ultima lista utenti del canale corrente (evento NAMES dell'engine). */
    private var currentChannelUsers: List<String> = emptyList()

    /**
     * FIX IRC-8 (revisione mIRC): non letti per nick delle query private.
     * Chiave = nick, valore = messaggi non ancora aperti nel dialog /query.
     */
    private val unreadPrivateMessages = linkedMapOf<String, Int>()

    fun build(activity: MainActivity): LinearLayout {
        hostActivity = activity
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL

            addView(UiComponents.sectionTitle(activity, "Client mIRC Protetto (IP Cloaking +ix & Anti-Leak CTCP)"))

            val verifiedServers = listOf(
                "Scegli Server IRC verificato...",
                "irc.rizon.net",
                "irc.abjects.net",
                "irc.libera.chat",
                "irc.criten.net",
                "irc.scenep2p.net",
                "irc.dal.net",
                "irc.efnet.org",
                "irc.quakenet.org"
            )

            val serverSpinner = Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, verifiedServers)
                setBackgroundColor(Color.parseColor("#262B36"))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                        if (position > 0) ircServerInput.setText(verifiedServers[position])
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }
            addView(serverSpinner)

            ircServerInput = UiComponents.styledEditText(activity, "irc.rizon.net").apply {
                hint = "Indirizzo Server IRC"
            }
            addView(ircServerInput)

            val connRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            btnIrcConnectToggle = UiComponents.compactRowButton(activity, "CONNETTI", "#16A34A", 1f) {
                if (isIrcConnectedState || activity.ircEngine != null) {
                    disconnectIrc(activity)
                } else {
                    connectToIrcServer(activity, ircServerInput.text.toString().trim(), "")
                }
            }

            connRow.addView(btnIrcConnectToggle)
            // FIX IRC-7 (revisione mIRC): il bottone blu /QUERY in alto diventa
            // COMANDI: apre il riferimento completo dei comandi mIRC; toccandone
            // uno il comando viene INIETTATO nella chat input, pronto da INVIA
            // (parametri = < > da completare, es. /join <#canale>).
            connRow.addView(UiComponents.compactRowButton(activity, "COMANDI", "#2563EB", 1.1f) {
                showMircCommandsDialog(activity)
            })
            connRow.addView(UiComponents.compactRowButton(activity, "CANALI", "#0284C7", 0.9f) {
                showScannedChannelsDialog(activity)
            })
            addView(connRow)

            ircActiveChannelsBanner = TextView(activity).apply {
                text = "Stato IRC: Offline | Protezione IP +ix Pronta"
                textSize = 11f
                setTextColor(Color.parseColor("#FBBF24"))
                setBackgroundColor(Color.parseColor("#181C24"))
                setPadding(16, 12, 16, 12)
                setTypeface(null, Typeface.BOLD)
            }
            addView(ircActiveChannelsBanner)

            // FIX IRC-5: console a righe; le righe con URL (http/https/www, magnet,
            // ed2k://) hanno il segmento link toccabile: browser / eMule / torrent.
            ircLogContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#0B0E14"))
                setPadding(16, 14, 16, 14)
                minimumHeight = 180
            }
            addView(ircLogContainer)
            appendLog("Console mIRC pronta. Lo scudo IP (+ix) viene attivato dopo la registrazione sul server.")

            addView(UiComponents.sectionTitle(activity, "Barra Comandi mIRC"))
            val cmdRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            ircCommandInput = EditText(activity).apply {
                hint = "/list, /join #canale, /msg Bot xdcc send #1"
                textSize = 12f
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#6B7280"))
                setBackgroundColor(Color.parseColor("#1E2430"))
                setPadding(20, 14, 20, 14)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(0, 4, 6, 4)
                }
            }

            val btnSendCmd = UiComponents.compactRowButton(activity, "INVIA", "#16A34A", 0f) {
                val cmd = ircCommandInput.text.toString().trim()
                if (cmd.isNotEmpty()) {
                    if (cmd.equals("/list", ignoreCase = true)) scannedChannels.clear()
                    activity.ircEngine?.executeMircCommand(cmd)
                    ircCommandInput.setText("")
                }
            }

            cmdRow.addView(ircCommandInput)
            cmdRow.addView(btnSendCmd)
            addView(cmdRow)

            val quickCmdsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            quickCmdsRow.addView(UiComponents.compactRowButton(activity, "/list", "#374151", 1f) {
                scannedChannels.clear()
                activity.ircEngine?.executeMircCommand("/list")
            })
            quickCmdsRow.addView(UiComponents.compactRowButton(activity, "!list", "#374151", 1f) {
                activity.ircEngine?.executeMircCommand("!list")
            })
            quickCmdsRow.addView(UiComponents.compactRowButton(activity, "/query", "#374151", 1f) {
                val engine = activity.ircEngine ?: return@compactRowButton
                val ch = engine.currentChannel
                if (ch.isNullOrBlank()) {
                    Toast.makeText(activity, "Entra prima in un canale", Toast.LENGTH_SHORT).show()
                } else {
                    val cached = engine.requestChannelUsers()
                    if (cached.isNotEmpty()) currentChannelUsers = cached
                    showChannelUsersDialog(activity, ch)
                }
            })
            quickCmdsRow.addView(UiComponents.compactRowButton(activity, "/part", "#374151", 1f) {
                activity.ircEngine?.executeMircCommand("/part")
            })
            addView(quickCmdsRow)

            ircProgressLabel = UiComponents.infoLabel(activity, "Nessun download XDCC in corso")
            ircProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
            }
            addView(ircProgressLabel)
            addView(ircProgressBar)

            addView(UiComponents.sectionTitle(activity, "File Presenti nel Canale"))
            ircChannelFilesContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 8, 0, 0)
            }
            addView(ircChannelFilesContainer)
        }
    }

    fun setIrcButtonState(connected: Boolean) {
        isIrcConnectedState = connected
        if (connected) {
            btnIrcConnectToggle.text = "DISCONNETTI"
            btnIrcConnectToggle.setBackgroundColor(Color.parseColor("#DC2626"))
        } else {
            btnIrcConnectToggle.text = "CONNETTI"
            btnIrcConnectToggle.setBackgroundColor(Color.parseColor("#16A34A"))
        }
    }

    fun disconnectIrc(activity: MainActivity) {
        activity.ircEngine?.disconnect()
        activity.ircEngine = null
        scannedChannels.clear()
        setIrcButtonState(false)
        ircActiveChannelsBanner.text = "Stato IRC: Disconnesso"
        appendLog("Disconnesso dal server IRC.")
    }

    fun connectToIrcServer(activity: MainActivity, server: String, channel: String, onConnectedAction: (() -> Unit)? = null) {
        val prefs = activity.getSharedPreferences("UltimateMulePrefs", Context.MODE_PRIVATE)
        val base = File(UiComponents.getBaseMulePath(activity))
        val incomingDir = File(base, "Incoming").apply { mkdirs() }
        val tempDir = File(base, "Temp").apply { mkdirs() }

        val customNick = prefs.getString("irc_nick", "")?.takeIf { it.isNotBlank() }
            ?: ("Mule" + (1000..9999).random())
        val useSsl = prefs.getBoolean("irc_ssl", false)
        // FIX IRC-1: la porta salvata puo' essere vuota/rotta ("", "0", lettere):
        // toIntOrNull() la butta via e l'engine parte con la catena di fallback
        // (6697 SSL -> 6667 -> 7000 -> 6660) invece di collegarsi a "server:0".
        val port = prefs.getString("irc_port", "6667")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
        val ipCloak = prefs.getBoolean("irc_ip_cloak", true)
        val blockCtcp = prefs.getBoolean("irc_block_ctcp", true)
        val proxyHost = prefs.getString("irc_proxy_host", "") ?: ""
        val proxyPort = prefs.getString("irc_proxy_port", "0")?.toIntOrNull() ?: 0

        activity.ircEngine?.disconnect()
        setIrcButtonState(true)

        val engine = IrcXdccEngine(
            server = server,
            port = port,
            nickname = customNick,
            incomingDir = incomingDir,
            tempDir = tempDir,
            scope = scope,
            useSsl = useSsl,
            ipCloakMode = ipCloak,
            blockCtcpInfo = blockCtcp,
            socksProxyHost = proxyHost,
            socksProxyPort = proxyPort,
            autoJoinChannel = channel.takeIf { it.isNotBlank() }
        )
        activity.ircEngine = engine

        scope.launch {
            engine.events.collect { event ->
                when (event) {
                    is IrcXdccEngine.Event.Log -> appendLog(event.text)
                    is IrcXdccEngine.Event.Connected -> {
                        setIrcButtonState(true)
                        val shield = if (event.cloaked) "IP Protetto (+ix)" else "Connesso"
                        activity.topStatusBanner.text = "UltimateMule  |  IRC: ${event.server} ($shield)"
                        ircActiveChannelsBanner.text = "Connesso a ${event.server} [$shield] | Premi SCANSIONA (/LIST)"
                        onConnectedAction?.invoke()
                    }
                    is IrcXdccEngine.Event.ChannelJoined -> {
                        ircActiveChannelsBanner.text = "Canale: ${event.channel} (IP Protetto +ix)"
                        appendLog("Entrato in ${event.channel}. In ascolto annunci pacchetti...")
                    }
                    is IrcXdccEngine.Event.ChannelMessage ->
                        appendLog("[${event.target}] <${event.from}> ${event.text}")
                    is IrcXdccEngine.Event.ChannelUsers -> {
                        // FIX IRC-6: lista utenti arrivata dal server (NAMES).
                        currentChannelUsers = event.users
                        appendLog("[${event.channel}] ${event.users.size} utenti/bot in canale")
                    }
                    is IrcXdccEngine.Event.PrivateMessage -> {
                        // FIX IRC-8 (revisione mIRC): messaggio privato in arrivo:
                        // 1) conta come NON LETTO per il mittente (badge nel dialog
                        //    /query: punto se 1 messaggio, contatore se piu' di uno);
                        // 2) notifica Android (chi ti contatta lo vedi subito);
                        // 3) resta anche in console, come prima.
                        unreadPrivateMessages[event.from] = (unreadPrivateMessages[event.from] ?: 0) + 1
                        com.ultimatemule.app.ed2k.DownloadNotifier.onPrivateMessage(
                            event.from, event.text
                        )
                        appendLog("[privato] <${event.from}> ${event.text}")
                    }
                    is IrcXdccEngine.Event.ChannelListStart -> {
                        scannedChannels.clear()
                        appendLog("Scansione /list avviata...")
                    }
                    is IrcXdccEngine.Event.ChannelListItem -> {
                        if (scannedChannels.size < 600) scannedChannels.add(event.info)
                    }
                    is IrcXdccEngine.Event.ChannelListEnd -> {
                        scannedChannels.sortByDescending { it.usersCount }
                        showScannedChannelsDialog(activity)
                    }
                    is IrcXdccEngine.Event.ChannelPacksDiscovered -> {
                        event.packs.forEach { pack ->
                            discoveredChannelPacks["${pack.botNick}#${pack.packNumber}"] = pack
                        }
                        refreshIrcChannelFilesUI(activity)
                    }
                    is IrcXdccEngine.Event.DccOfferReceived ->
                        appendLog("DCC SEND: ${event.offer.filename} (${event.offer.size / 1024} KB)")
                    is IrcXdccEngine.Event.DownloadProgress -> {
                        val pct = if (event.total > 0) ((event.received * 100) / event.total).toInt() else 0
                        ircProgressBar.progress = pct
                        val speedKb = event.speedBps / 1024
                        ircProgressLabel.text = "XDCC: ${event.filename} - $pct% ($speedKb KB/s)"
                    }
                    is IrcXdccEngine.Event.DownloadComplete -> {
                        ircProgressBar.progress = 100
                        ircProgressLabel.text = "Completato: ${event.file.name}"
                    }
                    is IrcXdccEngine.Event.DownloadFailed ->
                        appendLog("Errore DCC: ${event.reason}")
                    is IrcXdccEngine.Event.Disconnected -> {
                        setIrcButtonState(false)
                        activity.ircEngine = null
                        ircActiveChannelsBanner.text = "Stato IRC: Disconnesso"
                    }
                }
            }
        }
        engine.connect()
    }

    /**
     * FIX IRC-6: finestra con TUTTI gli utenti e i bot del canale (come la lista
     * di mIRC): toccando un nick si apre la chat privata (query) dove si incolla
     * il link della pubblicita' per il rito banner+30s dei canali XDCC.
     */
    private fun showChannelUsersDialog(activity: MainActivity, channel: String) {
        val engine = activity.ircEngine
        if (engine == null) {
            Toast.makeText(activity, "Non connesso", Toast.LENGTH_SHORT).show()
            return
        }
        if (currentChannelUsers.isEmpty()) {
            Toast.makeText(activity, "Lista utenti in arrivo: riprova tra 2 secondi (NAMES)", Toast.LENGTH_SHORT).show()
            engine.requestChannelUsers()
            return
        }

        // I nick che contengono "list"/"xdcc" (i bot) vanno in cima: sono quelli
        // a cui si incolla il link del banner o si chiede la lista.
        val sorted = currentChannelUsers.sortedWith(
            compareByDescending<String> { nick ->
                val l = nick.lowercase()
                l.contains("list") || l.contains("xdcc") || l.contains("bot")
            }.thenBy { it.lowercase() }
        )

        // FIX IRC-8: chi ha messaggi privati non letti va ancora piu' in alto:
        // e' chi ti ha appena scritto in query.
        val sortedWithUnread = sorted.sortedByDescending { (unreadPrivateMessages[it] ?: 0) > 0 }

        val labels = sortedWithUnread.map { nick ->
            val isBot = nick.lowercase().let { it.contains("list") || it.contains("xdcc") || it.contains("bot") }
            // FIX IRC-8: punto se 1 messaggio non letto, contatore se piu' di uno,
            // sempre accanto al nome di chi ti ha scritto in privato.
            val unread = unreadPrivateMessages[nick] ?: 0
            val badge = when {
                unread == 1 -> "  \u25CF"
                unread > 1 -> "  [$unread]"
                else -> ""
            }
            (if (isBot) "[BOT] " else "") + nick + badge
        }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle("Utenti in $channel (${sortedWithUnread.size}) — tocca per la query privata")
            .setItems(labels) { _, which ->
                openPrivateQueryDialog(activity, sortedWithUnread[which])
            }
            .setNeutralButton("AGGIORNA") { _, _ ->
                engine.requestChannelUsers()
            }
            .setNegativeButton("Chiudi", null)
            .show()
    }

    /**
     * FIX IRC-7 (revisione mIRC): finestra con l'elenco dei comandi mIRC.
     * Toccando un comando viene INIETTATO nella chat input (ircCommandInput),
     * pronto da completare con i parametri < > e INVIA. I comandi rapidi restano
     * comunque nella riga dedicata (/list, !list, /query, /part).
     */
    private fun showMircCommandsDialog(activity: MainActivity) {
        // Comandi mIRC (riferimento mirc.com/help, mirc_commands). Per ogni voce:
        // nome, template da iniettare e descrizione breve in italiano.
        // I piu' usati in un client XDCC sono in cima.
        val commands = listOf(
            listOf("/join <#canale>", "/join ", "Entra in un canale"),
            listOf("/part [<#canale>]", "/part ", "Esci dal canale (senza argomento: quello attivo)"),
            listOf("/list [<filtro>]", "/list ", "Elenco canali del server (SCANSIONA)"),
            listOf("/query <nick>", "/query ", "Apre la chat privata 1-a-1 con un nick"),
            listOf("/msg <nick> <testo>", "/msg ", "Manda un messaggio privato senza aprire la query"),
            listOf("/me <azione>", "/me ", "Azione in canale (come /me saluta)"),
            listOf("/nick <nuovonick>", "/nick ", "Cambia il tuo nick"),
            listOf("/whois <nick>", "/whois ", "Info su un utente (IP protetto dall' cloak +ix)"),
            listOf("/names [<#canale>]", "/names ", "Elenco utenti in canale (NAMES)"),
            listOf("/away [<motivo>]", "/away ", "Segna assente (senza motivo: ritorna attivo)"),
            listOf("/quit [<motivo>]", "/quit ", "Disconnette dal server"),
            listOf("/topic [<#canale>]", "/topic ", "Legge o imposta il topic del canale"),
            listOf("/mode <target> <modi>", "/mode ", "Cambia i modi di canale/utente"),
            listOf("/invite <nick> <#canale>", "/invite ", "Invita un utente in canale"),
            listOf("/kick <#canale> <nick>", "/kick ", "Espelli un utente (solo op)"),
            listOf("/ban <#canale> <mask>", "/ban ", "Banna una mask dal canale (solo op)"),
            listOf("/ignore <nick>", "/ignore ", "Ignora un utente (niente piu' messaggi)"),
            listOf("/unignore <nick>", "/unignore ", "Rimuove dall'ignora"),
            listOf("/notice <nick> <testo>", "/notice ", "Notice privata a un nick"),
            listOf("/ctcp <nick> <cmd>", "/ctcp ", "Client-to-client: PING, VERSION, FINGER"),
            listOf("/ping <nick>", "/ping ", "Misura il lag verso un utente"),
            listOf("/dcc <chat|send> <nick>", "/dcc ", "Chat o invio file diretto (DCC)"),
            listOf("/clear", "/clear", "Svuota la console della chat"),
            listOf("/close", "/close", "Chiude la query privata aperta"),
            listOf("/who <#canale>", "/who ", "Elenco dettagliato degli utenti in canale"),
            listOf("/omsg <testo>", "/omsg ", "Messaggio a tutti gli op del canale"),
            listOf("/onotice <testo>", "/onotice ", "Notice a tutti gli op"),
            listOf("/describe <nick> <azione>", "/describe ", "Azione in query privata (come /me)"),
            listOf("/amsg <testo>", "/amsg ", "Messaggio a tutti i canali in cui sei"),
            listOf("/ame <azione>", "/ame ", "Azione in tutti i canali"),
            listOf("/disconnect", "/disconnect", "Disconnette dal server IRC"),
            listOf("/dns <nick|host>", "/dns ", "Risolvi DNS di nick o host"),
            listOf("/echo <testo>", "/echo ", "Stampa in locale, non invia nulla"),
            listOf("/url <indirizzo>", "/url ", "Apre un URL nel browser"),
            listOf("/beep", "/beep", "Emette un suono di sistema"),
            listOf("/timestamp [on|off]", "/timestamp ", "Data/ora su ogni riga"),
            listOf("/help <comando>", "/help ", "Aiuto su un comando")
        )

        val labels = commands.map { "${it[0]}  \u2014  ${it[2]}" }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle("Comandi mIRC (${commands.size}) \u2014 tocca per inserirlo nella chat")
            .setItems(labels) { _, which ->
                val template = commands[which][1]
                // Il comando scelto viene iniettato nella chat input...
                ircCommandInput.setText(template)
                ircCommandInput.setSelection(ircCommandInput.text.length)
                ircCommandInput.requestFocus()
                Toast.makeText(activity, "Comando inserito: completa i parametri e INVIA", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Chiudi", null)
            .show()
    }

    /**
     * FIX IRC-6: finestra di query privata con il nick scelto (incolla qui il link del banner). */
    private fun openPrivateQueryDialog(activity: MainActivity, nick: String) {
        val engine = activity.ircEngine
        if (engine == null) {
            Toast.makeText(activity, "Non connesso", Toast.LENGTH_SHORT).show()
            return
        }
        engine.executeMircCommand("/query $nick")
        // FIX IRC-8: aprire la query privata del nick azzera i suoi non letti.
        unreadPrivateMessages.remove(nick)

        val input = UiComponents.styledEditText(activity, "").apply {
            hint = "Scrivi o incolla qui il testo per $nick (es. il link della pubblicita')"
            minLines = 2
        }

        AlertDialog.Builder(activity)
            .setTitle("Query privata: $nick")
            .setMessage("Tutto cio' che scrivi qui va' in privato a $nick (come mIRC).\nPer il rito del canale: apri il link del banner nel browser, copia il link della pubblicita' e incollalo qui.")
            .setView(input)
            .setPositiveButton("INVIA") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) {
                    engine.sendMessage(nick, text)
                    appendLog("-> [$nick] $text")
                }
            }
            .setNeutralButton("CHIUDI QUERY") { _, _ ->
                engine.executeMircCommand("/close")
            }
            .setNegativeButton("Annulla", null)
            .show()
    }

    private fun showScannedChannelsDialog(activity: MainActivity) {
        if (scannedChannels.isEmpty()) {
            Toast.makeText(activity, "Nessun canale in lista. Premi SCANSIONA (/LIST).", Toast.LENGTH_SHORT).show()
            return
        }

        val displayList = scannedChannels.take(250)
        val labels = displayList.map { "${it.channel} (${it.usersCount} ut.) - ${it.topic.take(40)}" }.toTypedArray()
        val checkedItems = BooleanArray(labels.size) { false }

        AlertDialog.Builder(activity)
            .setTitle("Seleziona Canali (${displayList.size})")
            .setMultiChoiceItems(labels, checkedItems) { _, which, isChecked ->
                checkedItems[which] = isChecked
            }
            .setPositiveButton("CONFERMA ED ENTRA") { _, _ ->
                val selected = mutableListOf<String>()
                for (i in checkedItems.indices) {
                    if (checkedItems[i]) selected.add(displayList[i].channel)
                }
                if (selected.isNotEmpty()) {
                    discoveredChannelPacks.clear()
                    activity.ircEngine?.joinMultipleChannels(selected)
                }
            }
            .setNegativeButton("Chiudi", null)
            .show()
    }

    private fun refreshIrcChannelFilesUI(activity: MainActivity) {
        ircChannelFilesContainer.removeAllViews()
        val packs = discoveredChannelPacks.values.toList()

        if (packs.isEmpty()) {
            ircChannelFilesContainer.addView(
                UiComponents.infoLabel(activity, "In attesa di annunci dai Bot del canale...")
            )
            return
        }

        packs.take(35).forEach { pack ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#1C212B"))
                setPadding(18, 14, 18, 14)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 10)
                layoutParams = lp
            }

            card.addView(TextView(activity).apply {
                text = "[${pack.fileExtension}]  ${pack.filename}"
                textSize = 12f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            })

            card.addView(TextView(activity).apply {
                text = "Bot: ${pack.botNick}  |  Pack: #${pack.packNumber}  |  Dim: ${pack.sizeText}"
                textSize = 11f
                setTextColor(Color.parseColor("#38BDF8"))
                setPadding(0, 4, 0, 8)
            })

            card.addView(UiComponents.compactButton(activity, "SCARICA (${pack.botNick} #${pack.packNumber})", "#16A34A") {
                activity.ircEngine?.requestPack(pack.botNick, pack.packNumber)
                Toast.makeText(activity, "Richiesto #${pack.packNumber} a ${pack.botNick}", Toast.LENGTH_SHORT).show()
            })

            ircChannelFilesContainer.addView(card)
        }
    }

    /**
     * FIX IRC-5: aggiunge una riga in console pulendo i codici colore IRC; se la riga
     * contiene link, i segmenti diventano toccabili. Lungo-premere copia la riga.
     */
    private fun appendLog(msg: String) {
        if (!::ircLogContainer.isInitialized) return
        val clean = msg.replace(ircFormattingRegex, "").trim()
        if (clean.isEmpty()) return
        ircLogContainer.addView(buildLogRow(clean))
        while (ircLogContainer.childCount > MAX_LOG_ROWS) ircLogContainer.removeViewAt(0)
    }

    private fun buildLogRow(text: String): TextView {
        val row = TextView(ircLogContainer.context).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(0, 2, 0, 2)
            movementMethod = LinkMovementMethod.getInstance()
            setOnLongClickListener {
                copyLogRowToClipboard(context, text)
                true
            }
        }
        val matches = linkRegex.findAll(text).distinctBy { it.range.first }.toList()
        if (matches.isEmpty()) {
            row.text = text
            return row
        }
        val spannable = SpannableStringBuilder(text)
        matches.forEach { match ->
            // La punteggiatura finale (".", ")", "]") e' della frase, non del link
            val url = match.value.trimEnd('.', ',', ';', ')', ']', '}')
            if (url.length < 8) return@forEach
            val start = match.range.first
            spannable.setSpan(
                LogLinkSpan(url),
                start,
                start + url.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        row.text = spannable
        return row
    }

    /** Segmento toccabile del log: URL web, link ed2k:// o magnet:. */
    private class LogLinkSpan(private val url: String) : ClickableSpan() {
        override fun onClick(widget: View) {
            openIrcLink(url)
        }

        override fun updateDrawState(ds: TextPaint) {
            ds.color = Color.parseColor("#38BDF8")
            ds.isUnderlineText = true
        }
    }

    /** FIX IRC-5: il tocco sul link sceglie l'azione giusta per tipo di link. */
    private fun openIrcLink(url: String) {
        val activity = hostActivity ?: return
        when {
            url.startsWith("ed2k://", ignoreCase = true) -> {
                val base = File(UiComponents.getBaseMulePath(activity))
                activity.ed2kManager.startEd2kDownload(
                    ed2kLink = url,
                    tempDir = File(base, "Temp").apply { mkdirs() },
                    incomingDir = File(base, "Incoming").apply { mkdirs() }
                )
                Toast.makeText(activity, "Avviato nel motore eMule: link ed2k", Toast.LENGTH_LONG).show()
            }
            url.startsWith("magnet:", ignoreCase = true) -> {
                activity.torrentEngine.startStream(url)
                Toast.makeText(activity, "Avviato nel motore BitTorrent: link magnet", Toast.LENGTH_LONG).show()
            }
            else -> {
                val normalized = if (url.startsWith("www.", ignoreCase = true)) "http://$url" else url
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(normalized)))
                } catch (_: Exception) {
                    Toast.makeText(activity, "Nessuna app puo' aprire questo link", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun copyLogRowToClipboard(context: android.content.Context, text: String) {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("IRC", text))
            Toast.makeText(context, "Riga copiata negli appunti", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
        }
    }

    fun startIrcAutomatedDownloadInBackground(activity: MainActivity, server: String, channel: String, bot: String, pack: Int) {
        val activeSrv = activity.ircEngine?.server.orEmpty()
        if (activity.ircEngine != null && activeSrv.equals(server, ignoreCase = true)) {
            if (activity.ircEngine?.joinedChannels?.contains(channel) != true) {
                activity.ircEngine?.joinChannel(channel)
            }
            activity.ircEngine?.requestPack(bot, pack)
        } else {
            ircServerInput.setText(server)
            connectToIrcServer(activity, server, channel) {
                scope.launch {
                    kotlinx.coroutines.delay(2500L)
                    activity.ircEngine?.requestPack(bot, pack)
                }
            }
        }
    }
}
