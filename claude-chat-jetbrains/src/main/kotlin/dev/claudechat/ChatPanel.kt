package dev.claudechat

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.DataManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogBuilder
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.CollectionListModel
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.Alarm
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.swing.AbstractAction
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.BorderFactory
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.SwingConstants
import javax.swing.JButton
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.event.HyperlinkEvent

/** Panneau de conversation piloté par la CLI `claude` (stream-json). */
class ChatPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()) {
    private val settings = ClaudeSettings.get()
    private var session = Session()
    /** Identifiant de la session de la CLI portée par cet onglet (absent tant que la conversation n'a pas démarré). */
    val sessionId: String? get() = session.id
    private var streaming = false
    private var generation = 0
    private var renderPending = false
    private var turn: CliTurn? = null
    private var idleTurn: CliTurn? = null
    private var interrupted = false
    private var forkNext = false
    private var remoteOn = settings.state.remoteDefault
    private val phoneSink = object : RemoteHub.Sink {
        override fun onPhoneMessage(text: String) {
            ApplicationManager.getApplication().invokeLater({ receivePhone(text) }, ModalityState.any())
        }
    }
    var content: com.intellij.ui.content.Content? = null
    private var customTitle: String? = null
    private var activeModel: String? = null
    private var liveCtx = 0
    private var liveOut = 0
    private var turnStart = 0L
    private var lastDurationMs = 0L          // durée de la dernière réponse terminée normalement (0 = aucune / en cours)
    private var autoResumeOn = settings.state.autoResume
    private var quotaGuardOn = false
    private var sessionLocked = false
    private var lastLimits: RateLimits? = null
    private var resumeAt = 0L
    private var lockResume = false
    private var resumeAttempts = 0
    private var quotaError: String? = null
    private var popupRef: com.intellij.openapi.ui.popup.JBPopup? = null
    private var noQuotaLastTurn = false
    private var searchQuery = ""
    private var searchMatchCase = false
    private var recalledText: String? = null     // dernier message rappelé de l'historique de saisie (↑ / ↓)
    private var recalledCaret = -1
    private var searchIndex = 0          // occurrence courante (0-based)
    private var searchTotal = 0
    private var costUsd = 0.0
    private var openKind: Kind? = null
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, parent)
    private val cwd: String get() = project.basePath ?: System.getProperty("user.home")

    // Affichage (FR-03, FR-05)
    private var showThinking = false
    private var showTools = true

    // Permissions (FR-40..44)
    private inner class Interaction(
        val req: PermissionRequest, val title: String, val body: String,
        val options: List<String>, val freeText: Boolean, val resolve: (String) -> Unit,
    ) {
        var handle: RemoteHub.Handle? = null
        var done = false
    }
    private val pending = ArrayDeque<Interaction>()
    private var current: Interaction? = null
    private var allowAll = false
    private val editedDocs = HashMap<String, com.intellij.openapi.editor.Document>()
    private val proposed = HashMap<String, String>()

    // Messages empilés pendant que Claude travaille (FR-09)
    private val queue = mutableListOf<String>()

    private var codeTexts: List<String> = emptyList()
    // Déclarés avant le bloc init (qui appelle render()) : un champ déclaré plus bas serait encore null à ce moment
    private val renderer = TranscriptRenderer { cwd }
    private var lastHtml = ""
    private var copyPayload: String? = null

    private val view = JEditorPane().apply {
        isEditable = false
        editorKit = HTMLEditorKitBuilder().withGapsBetweenParagraphs().build()
        border = JBUI.Borders.empty(8)
        addHyperlinkListener { e ->
            if (e.eventType != HyperlinkEvent.EventType.ACTIVATED) return@addHyperlinkListener
            val d = e.description ?: return@addHyperlinkListener
            if (d.startsWith("open:")) openFile(d.removePrefix("open:")) else e.url?.let { BrowserUtil.browse(it) }
        }
    }
    private val scroll = JBScrollPane(view)
    private val welcome = WelcomePanel(Avatar.load())
    // Pastille flottante en bas de la conversation : visible quand on est remonté, un clic revient tout en bas
    // (et la conversation est de nouveau suivie automatiquement, voir render)
    private val toBottomPill = object : JPanel(BorderLayout()) {
        override fun paintComponent(g: java.awt.Graphics) {
            val g2 = g.create() as java.awt.Graphics2D
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getPanelBackground()
            g2.fillRoundRect(0, 0, width - 1, height - 1, height, height)
            g2.color = JBColor.border()
            g2.drawRoundRect(0, 0, width - 1, height - 1, height, height)
            g2.dispose()
        }
    }.apply {
        isOpaque = false; isVisible = false
        border = JBUI.Borders.empty(2, 4)
        add(FlatButton("Aller en bas", AllIcons.General.ArrowDown) { scrollToBottom() }.apply { toolTipText = "Revenir au dernier message et suivre la conversation" }, BorderLayout.CENTER)
    }
    // La conversation remplit le panneau ; la pastille est posée par-dessus, centrée, à 10 px du bas (ajoutée en premier : peinte au-dessus)
    private val scrollHost = object : JPanel(object : java.awt.LayoutManager {
        override fun addLayoutComponent(name: String?, comp: java.awt.Component?) {}
        override fun removeLayoutComponent(comp: java.awt.Component?) {}
        override fun preferredLayoutSize(parent: java.awt.Container) = scroll.preferredSize
        override fun minimumLayoutSize(parent: java.awt.Container) = scroll.minimumSize
        override fun layoutContainer(parent: java.awt.Container) {
            scroll.setBounds(0, 0, parent.width, parent.height)
            val d = toBottomPill.preferredSize
            toBottomPill.setBounds((parent.width - d.width) / 2, parent.height - d.height - JBUI.scale(10), d.width, d.height)
        }
    }) {
        // les enfants se chevauchent : sans ça, Swing repeint la conversation seule (au défilement) par-dessus la pastille
        override fun isOptimizedDrawingEnabled() = false
    }.apply {
        add(toBottomPill)
        add(scroll)
    }
    private fun scrollToBottom() { val b = scroll.verticalScrollBar; b.value = b.maximum; updateToBottomPill() }
    private fun updateToBottomPill() {
        val b = scroll.verticalScrollBar
        toBottomPill.isVisible = b.value + b.visibleAmount < b.maximum - 40
    }
    private val transcriptCards = JPanel(java.awt.CardLayout()).apply {
        scroll.verticalScrollBar.addAdjustmentListener { updateToBottomPill(); updateStickyVisibility() }
        scroll.viewport.addChangeListener { updateToBottomPill(); updateStickyVisibility() }
        add(scrollHost, "chat")
        add(JBScrollPane(welcome).apply { border = JBUI.Borders.empty() }, "welcome")
    }
    // Message de l'utilisateur épinglé en haut de la conversation : une ligne discrète, dépliable d'un clic (voir StickyPrompt)
    private var stickyChoice: StickyPrompt.Choice? = null
    private var stickyOpen = false
    private val stickyLabel = object : JBLabel() {
        // largeur nulle : un message long ne doit pas élargir le panneau, le libellé est tronqué avec « … »
        override fun getPreferredSize() = java.awt.Dimension(0, super.getPreferredSize().height)
    }.apply {
        font = JBUI.Fonts.smallFont()
        iconTextGap = JBUI.scale(4)
        border = JBUI.Borders.empty(2, 6)
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        toolTipText = "Votre message — cliquer pour l'afficher ou le masquer"
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { stickyOpen = !stickyOpen; applySticky() }
        })
    }
    private val stickyText = JBTextArea().apply {
        isEditable = false; lineWrap = true; wrapStyleWord = true
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (!stickyOpen) { stickyOpen = true; applySticky() } }
        })
        font = JBUI.Fonts.smallFont()
        isOpaque = false
        border = JBUI.Borders.empty(0, 24, 4, 6)
    }
    private val stickyScroll = JBScrollPane(stickyText).apply { border = JBUI.Borders.empty(); isOpaque = false; viewport.isOpaque = false; isVisible = false }
    // Barre de recherche (Ctrl+F) : champ natif de l'IDE (loupe, croix d'effacement), compteur « 2/7 », barre d'outils
    // (précédent, suivant, respecter la casse, fermer) ; le champ passe en rouge quand rien n'est trouvé
    private val searchField = com.intellij.ui.SearchTextField(false).apply {
        textEditor.emptyText.text = "Rechercher dans la conversation"
        addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = changed()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = changed()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = changed()
            fun changed() { searchQuery = text.trim(); searchIndex = 0; render(); revealMatch() }
        })
        textEditor.apply {
            inputMap.put(KeyStroke.getKeyStroke("ENTER"), "find-next")
            inputMap.put(KeyStroke.getKeyStroke("shift ENTER"), "find-prev")
            inputMap.put(KeyStroke.getKeyStroke("F3"), "find-next")
            inputMap.put(KeyStroke.getKeyStroke("shift F3"), "find-prev")
            inputMap.put(KeyStroke.getKeyStroke("ESCAPE"), "find-close")
            actionMap.put("find-next", object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = gotoMatch(1) })
            actionMap.put("find-prev", object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = gotoMatch(-1) })
            actionMap.put("find-close", object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = closeSearch() })
        }
    }
    private val searchCount = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(0, 8, 0, 4) }
    private val searchBar = JPanel(BorderLayout(4, 0)).apply {
        isVisible = false
        border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0), JBUI.Borders.empty(4, 6))
        val group = DefaultActionGroup().apply {
            add(action("Occurrence précédente (Maj+Entrée)", AllIcons.Actions.PreviousOccurence, { searchTotal > 0 }) { gotoMatch(-1) })
            add(action("Occurrence suivante (Entrée)", AllIcons.Actions.NextOccurence, { searchTotal > 0 }) { gotoMatch(1) })
            add(toggle("Respecter la casse", AllIcons.Actions.MatchCase, { searchMatchCase }) { searchMatchCase = it; searchIndex = 0; render(); revealMatch() })
            add(action("Fermer (Échap)", AllIcons.Actions.Close) { closeSearch() })
        }
        val tb = ActionManager.getInstance().createActionToolbar("ClaudeChatSearch", group, true).apply {
            targetComponent = this@ChatPanel
            setReservePlaceAutoPopupIcon(false)
            component.isOpaque = false
            component.border = JBUI.Borders.empty()
        }
        add(searchField, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply { isOpaque = false; add(searchCount, BorderLayout.WEST); add(tb.component, BorderLayout.CENTER) }, BorderLayout.EAST)
    }
    private val stickyBar = JPanel(BorderLayout()).apply {
        isVisible = false
        // même bleu que le message « Vous » de la conversation : liseré à gauche et fond teinté
        isOpaque = true
        background = USER_BG
        border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0), JBUI.Borders.customLine(USER_ACCENT, 0, 4, 0, 0))
        add(stickyLabel, BorderLayout.NORTH)
        add(stickyScroll, BorderLayout.CENTER)
    }

    private val input = object : JBTextArea(3, 20) {
        override fun paste() {
            if (!pasteFromClipboard(null, "paste()")) super.paste()
        }
    }.apply {
        lineWrap = true
        // Ctrl+V est souvent traité par l'IDE / le TransferHandler sans passer par paste() : on intercepte aussi ces chemins
        val mask = java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
        for (k in listOf(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_V, mask), KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_INSERT, java.awt.event.InputEvent.SHIFT_DOWN_MASK))) {
            inputMap.put(k, "claude-paste")
        }
        actionMap.put("claude-paste", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) { LOG.info("Collage : raccourci Ctrl+V"); paste() }
        })
        val textHandler = transferHandler
        transferHandler = object : javax.swing.TransferHandler() {
            private fun ours(f: Array<out java.awt.datatransfer.DataFlavor>) =
                f.any { it == java.awt.datatransfer.DataFlavor.imageFlavor || it == java.awt.datatransfer.DataFlavor.javaFileListFlavor }
            override fun canImport(c: javax.swing.JComponent, f: Array<out java.awt.datatransfer.DataFlavor>) = ours(f) || textHandler.canImport(c, f)
            override fun importData(c: javax.swing.JComponent, t: java.awt.datatransfer.Transferable): Boolean =
                pasteFromClipboard(t, "TransferHandler") || textHandler.importData(c, t)
            override fun getSourceActions(c: javax.swing.JComponent) = textHandler.getSourceActions(c)
            override fun exportToClipboard(c: javax.swing.JComponent, clip: java.awt.datatransfer.Clipboard, action: Int) = textHandler.exportToClipboard(c, clip, action)
        }
        lineWrap = true
        wrapStyleWord = true
        emptyText.setText(DEFAULT_PLACEHOLDER)
        // par défaut le texte par défaut disparaît dès que le champ a le focus : la suggestion doit rester visible tant qu'il est vide
        putClientProperty("StatusVisibleFunction", java.util.function.Predicate<javax.swing.text.JTextComponent> { it.text.isNullOrEmpty() })
        inputMap.put(KeyStroke.getKeyStroke("ENTER"), "claude-send")
        actionMap.put("claude-send", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) { if (!completionKey("accept")) send() }
        })
        inputMap.put(KeyStroke.getKeyStroke("TAB"), "claude-complete")
        actionMap.put("claude-complete", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) { if (!completionKey("accept") && !acceptSuggestion()) transferFocus() }
        })
        for ((key, dir, base) in listOf(Triple("UP", "up", "caret-up"), Triple("DOWN", "down", "caret-down"))) {
            val original = actionMap.get(base)
            inputMap.put(KeyStroke.getKeyStroke(key), "claude-$dir")
            actionMap.put("claude-$dir", object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) {
                    if (completionKey(dir)) return
                    // ↑ sur la 1re ligne / ↓ sur la dernière : historique des messages envoyés. Tant qu'on enchaîne les rappels
                    // (texte intact, curseur là où le rappel l'a mis), ↑ et ↓ changent directement de message, même s'il fait
                    // plusieurs lignes ; déplacer le curseur ou modifier le texte rend les flèches à l'édition.
                    val caret = caretPosition
                    val chaining = recalledText != null && text == recalledText && caret == recalledCaret
                    val recalled = when {
                        dir == "up" && (chaining || !document.getText(0, caret).contains('\n')) -> history.previous(text)
                        dir == "down" && (chaining || !document.getText(caret, document.length - caret).contains('\n')) -> history.next(text)
                        else -> null
                    }
                    if (recalled != null) {
                        text = recalled
                        caretPosition = document.length
                        recalledText = recalled; recalledCaret = caretPosition
                    } else original?.actionPerformed(e)
                }
            })
        }
        inputMap.put(KeyStroke.getKeyStroke("shift ENTER"), "insert-break")
        inputMap.put(KeyStroke.getKeyStroke("control ENTER"), "claude-refine")
        actionMap.put("claude-refine", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = send(otherBusyMode())
        })
        inputMap.put(KeyStroke.getKeyStroke("ESCAPE"), "claude-stop")
        actionMap.put("claude-stop", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) { if (!completionKey("close") && streaming) stop() }
        })
        document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent?) { mentionChanged(); syncSend() }
            override fun removeUpdate(e: javax.swing.event.DocumentEvent?) { mentionChanged(); syncSend() }
            override fun changedUpdate(e: javax.swing.event.DocumentEvent?) {}
        })
    }
    private val history = InputHistory()
    private enum class SendMode { QUEUE, REFINE }

    /** Comportement du bouton / d'Entrée pendant une réponse (mémorisé). */
    private var busyMode = if (settings.state.busyMode == "queue") SendMode.QUEUE else SendMode.REFINE
    private fun otherBusyMode() = if (busyMode == SendMode.QUEUE) SendMode.REFINE else SendMode.QUEUE
    private val sendControl = SendControl()

    private fun setBusyMode(m: SendMode) {
        busyMode = m
        settings.state.busyMode = if (m == SendMode.QUEUE) "queue" else "refine"
        syncSend()
    }

    /** Rond orange avec flèche (envoyer) ou carré (interrompre) ; le menu mémorise « file d'attente » ou « préciser ». */
    private fun syncSend() {
        updateHints()
        val blank = input.text.isBlank() && extraFiles.isEmpty() && extraImages.isEmpty()
        val menu = listOf(
            SplitItem("Mettre en file d'attente", AllIcons.Actions.MoveDown, "Envoyé quand la réponse en cours est terminée", busyMode == SendMode.QUEUE) { setBusyMode(SendMode.QUEUE) },
            SplitItem("Préciser l'exécution en cours", AllIcons.Actions.Lightning, "Injecté dans la réponse en cours, sans l'interrompre", busyMode == SendMode.REFINE) { setBusyMode(SendMode.REFINE) },
        )
        if (streaming && blank) sendControl.configure(RoundSendButton.Mode.STOP, true, "Interrompre la réponse (Échap)", menu) { stop() }
        else {
            val tip = if (streaming) {
                if (busyMode == SendMode.QUEUE) "Mettre en file d'attente (Ctrl+Entrée : préciser)" else "Préciser l'exécution en cours (Ctrl+Entrée : mettre en file d'attente)"
            } else if (sessionLocked) "Session verrouillée — déverrouillez pour envoyer" else "Envoyer (Entrée)"
            sendControl.configure(RoundSendButton.Mode.SEND, !blank && !sessionLocked, tip, menu) { send() }
        }
    }

    private fun setSuggestion(text: String?) { suggestion = text; updateHints() }

    private fun colorHex(c: java.awt.Color) = "#%02x%02x%02x".format(c.red, c.green, c.blue)

    /**
     * Met à jour la pastille « fichiers modifiés » (au-dessus de la carte de saisie, donc hors du champ : les images collées
     * ne la bousculent plus) et le texte par défaut du champ : la suggestion de la suite, quand Claude a fini.
     */
    private fun updateHints() {
        val files = changedFiles
        val sugg = suggestion?.takeIf { !streaming }
        val placeholder = if (sugg == null) DEFAULT_PLACEHOLDER else
            "💡 " + sugg.replace(Regex("\\s+"), " ").let { if (it.length > 90) it.take(89) + "…" else it } + "  (Tab pour l'insérer)"
        if (input.emptyText.text != placeholder) { input.emptyText.setText(placeholder); input.repaint() }
        val key = if (files.isEmpty()) "" else "${files.size}|${files.sumOf { it.added }}|${files.sumOf { it.removed }}"
        if (key == hintsKey) return
        hintsKey = key
        hintsStrip.removeAll()
        if (files.isNotEmpty()) {
            val n = files.size
            val text = "<html>$n fichier${if (n > 1) "s" else ""} modifié${if (n > 1) "s" else ""}&nbsp; " +
                "<font color='${colorHex(ADDED)}'>+${files.sumOf { it.added }}</font> <font color='${colorHex(REMOVED)}'>−${files.sumOf { it.removed }}</font></html>"
            hintsStrip.add(chip(AllIcons.Actions.Diff, text, ChangedFilesView.summary(files) + " — cliquer pour comparer avec l'état avant Claude",
                { showChangedFiles() }, "Oublier ces modifications") { clearChangedFiles() })
        }
        hintsStrip.isVisible = hintsStrip.componentCount > 0
        hintsStrip.revalidate(); hintsStrip.repaint()
    }

    /** Insère la suggestion dans le champ vide ; false s'il n'y en a pas ou si le champ contient déjà du texte. */
    private fun acceptSuggestion(): Boolean {
        val s = suggestion ?: return false
        if (input.text.isNotBlank()) return false
        suggestion = null
        input.text = s
        input.requestFocusInWindow()
        input.caretPosition = input.document.length
        return true
    }

    private val titleLabel = JBLabel().apply { border = JBUI.Borders.emptyLeft(6) }
    private var contextOn = true
    private val extraFiles = mutableListOf<Pair<String, String>>()
    private val extraImages = mutableListOf<Triple<String, String, String>>()
    private val extrasStrip = JPanel(WrapFlowLayout(FlowLayout.LEFT, 4, 2)).apply { isOpaque = false }
    private val thumbCache = java.util.IdentityHashMap<Triple<String, String, String>, javax.swing.Icon>()
    private val extrasRow = JPanel(BorderLayout()).apply {
        isVisible = false
        border = JBUI.Borders.empty(0, 6)
        add(extrasStrip, BorderLayout.CENTER)
        add(ActionLink("effacer").apply { addActionListener { extraFiles.clear(); extraImages.clear(); updateExtras() } }, BorderLayout.EAST)
    }
    private val queueLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { showQueueDetails() }
        })
    }
    private val queueRow = JPanel(BorderLayout()).apply {
        isVisible = false
        border = JBUI.Borders.empty(0, 6)
        add(queueLabel, BorderLayout.CENTER)
        add(ActionLink("vider").apply { addActionListener { queue.clear(); updateQueue() } }, BorderLayout.EAST)
    }
    // Fichiers modifiés par Claude dans cette conversation (voir ChangeTracker) : ligne au-dessus du champ + fenêtre de la liste
    private val changeTracker = ChangeTracker({ cwd })
    // Photo du projet prise avant chaque réponse : retrouve ce qu'une commande (Bash, sous-agent, outil MCP) a modifié (voir FsBaseline)
    private val fsBaseline = FsBaseline(
        { cwd },
        skipDir = { it in GENERATED_DIRS },
        skipFile = { FileTypeManager.getInstance().isFileIgnored(it) },
    )
    private val changeExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "claude-changes").apply { isDaemon = true } }
    private val commandStarts = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // commandes git qui réécrivent l'arbre de travail (pull, checkout…) : leurs fichiers ne sont pas attribués à Claude
    private val gitTreeCommands = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val pendingScan = java.util.concurrent.atomic.AtomicReference<Pair<Long, Long>?>(null)
    @Volatile private var changedFiles: List<ChangedFile> = emptyList()
    // Pastille des fichiers modifiés par Claude, au-dessus de la carte de saisie (voir updateHints). Même style que les pièces jointes.
    private val hintsStrip = JPanel(WrapFlowLayout(FlowLayout.LEFT, 4, 2)).apply {
        isOpaque = false; isVisible = false; alignmentX = java.awt.Component.LEFT_ALIGNMENT
    }
    private var hintsKey = ""
    private val changesTask = Runnable { refreshChangedFiles() }

    // Suggestion du message suivant proposée par la CLI (--prompt-suggestions) : affichée comme texte par défaut du champ ; Tab l'insère
    private var suggestion: String? = null
    // Modèle, effort et permissions : état + boutons plats (menus au-dessus de la carte de saisie)
    private var selectedModel = ModelCatalog.resolve(settings.state.model)
    private var selectedEffort = settings.state.effort
    private var selectedMode = settings.state.permissionMode
    private val contextWindows = HashMap<String, Int>()
    private val ring = ContextRing()

    private fun modeLabel() = PERMISSION_MODES.firstOrNull { it.first == selectedMode }?.second ?: selectedMode

    private val plusButton = FlatButton("", AllIcons.General.Add) { showPlusMenu(it) }.apply {
        toolTipText = "Joindre des fichiers ou des images, mentionner un fichier (@) ou une commande (/)"
    }
    private val modeButton = FlatButton(modeLabel(), AllIcons.Nodes.Locked) { showModeMenu(it) }.apply {
        toolTipText = "Permissions : ce que Claude peut faire sans te demander (appliqué tout de suite, sauf « Tout autoriser » : au message suivant)"
    }
    private val contextChip = FlatButton("", AllIcons.FileTypes.Any_type) { toggleContext() }
    private val modelButton = FlatButton("", null) { showModelMenu(it) }.apply {
        toolTipText = "Modèle et niveau d'effort"
    }

    private fun refreshModelButton() {
        modelButton.text = ModelCatalog.label(selectedModel) + if (selectedEffort != "auto") " · $selectedEffort" else ""
        modelButton.toolTipText = "Modèle : $selectedModel · effort : $selectedEffort (cliquer pour changer)"
    }

    private fun refreshContextChip() {
        val vf = FileEditorManager.getInstance(project).selectedEditor?.file
        contextChip.text = (vf?.name ?: "Aucun fichier").let { if (it.length > 24) it.take(23) + "…" else it }
        contextChip.icon = vf?.fileType?.icon ?: AllIcons.FileTypes.Any_type
        contextChip.dimmed = !contextOn || vf == null
        contextChip.toolTipText = when {
            vf == null -> "Aucun fichier ouvert dans l'éditeur"
            contextOn -> "Contexte : ${vf.path.removePrefix("$cwd/")} sera joint (ou la sélection). Cliquer pour désactiver."
            else -> "Contexte désactivé. Cliquer pour joindre ${vf.name} automatiquement."
        }
    }

    private fun toggleContext() { contextOn = !contextOn; refreshContextChip() }

    private fun saveChoices() {
        settings.state.model = selectedModel; settings.state.effort = selectedEffort; settings.state.permissionMode = selectedMode
    }

    private fun popupOf(group: DefaultActionGroup, anchor: java.awt.Component, right: Boolean = false) {
        val popup = JBPopupFactory.getInstance().createActionGroupPopup(
            null, group, DataManager.getInstance().getDataContext(anchor), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true,
        )
        showAbove(popup, anchor, right)
    }

    private fun choice(text: String, desc: String?, selected: () -> Boolean, set: () -> Unit) = panelChoice(text, desc, selected, set)

    /**
     * Applique le mode tout de suite au processus de la conversation (réponse en cours ou récemment terminée) au lieu
     * d'attendre le message suivant. La CLI refuse « Tout autoriser » pour une session lancée sans cette option : ce
     * mode ne s'applique donc qu'au message suivant.
     */
    private fun applyModeNow(id: String) {
        val live = turn ?: idleTurn ?: return
        if (id == "bypassPermissions") {
            if (streaming) { session.entries.add(Entry(Kind.NOTICE, "« Tout autoriser » sera appliqué au message suivant : la CLI ne le permet pas en cours de réponse.")); scheduleRender() }
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val r = live.setPermissionMode(id)
            if (r != null && !r.ok) ApplicationManager.getApplication().invokeLater({
                Notifier.warn(project, "Mode non appliqué tout de suite (${r.error ?: "refusé"}) : il le sera au message suivant.")
            }, ModalityState.any())
        }
    }

    private fun showModeMenu(anchor: java.awt.Component) {
        val g = DefaultActionGroup()
        PERMISSION_MODES.forEach { (id, label) ->
            g.add(choice(label, PERMISSION_HELP[label], { selectedMode == id }) { selectedMode = id; modeButton.text = modeLabel(); saveChoices(); applyModeNow(id) })
        }
        popupOf(g, anchor)
    }

    /** Efforts proposés pour le modèle choisi : ceux qu'il accepte (annoncés par la CLI), sinon la liste générale. */
    private fun effortChoices(model: String) = ModelCatalog.effortChoices(model, EFFORTS)

    /**
     * `/mcp reconnect|enable|disable <serveur>` : la CLI refuse ces actions comme commande hors terminal, mais accepte les
     * requêtes de contrôle équivalentes. Sur le processus de la conversation s'il tourne, sinon dans un processus à part
     * (activer ou désactiver est mémorisé par la CLI pour le projet ; une reconnexion n'a de sens que sur un processus vivant).
     */
    private fun mcpAction(action: String, server: String) {
        fun notice(text: String) { session.entries.add(Entry(Kind.NOTICE, text)); render(forceBottom = true) }
        val (subtype, fields) = CliTurn.mcpControl(action, server)
        val live = turn ?: idleTurn
        val cli = settings.cliPath()
        val dir = cwd
        ApplicationManager.getApplication().executeOnPooledThread {
            var r = live?.request(subtype, fields)
            val text = if (r == null && action == "reconnect") "Aucun processus actif : le serveur « $server » est reconnecté au prochain message."
            else {
                if (r == null) r = CliTurn.mcpControlOnce(cli, dir, action, server)
                if (r?.ok != true) "Serveur MCP « $server » : ${if (r != null) (r.error ?: "refusé par la CLI") else "la CLI ne répond pas"}."
                else "Serveur MCP « $server » : " + when (action) { "reconnect" -> "reconnexion demandée."; "enable" -> "activé (dès le prochain message)."; else -> "désactivé (dès le prochain message)." }
            }
            ApplicationManager.getApplication().invokeLater({ notice(text) }, ModalityState.any())
        }
    }

    /**
     * `/model` et `/effort` : la CLI ne les applique qu'à son processus, que le plugin relance à chaque message. On règle donc
     * les sélecteurs du plugin, qui servent à lancer chaque message. Renvoie false si ce n'est pas l'une de ces commandes.
     */
    private fun slashChoice(original: String): Boolean {
        val m = Regex("""^/(model|effort)(?:[ \t]+(\S+))?$""", RegexOption.IGNORE_CASE).find(original) ?: return false
        fun notice(text: String) { session.entries.add(Entry(Kind.NOTICE, text)); render(forceBottom = true) }
        val arg = m.groupValues[2].ifEmpty { null }
        if (m.groupValues[1].lowercase() == "model") {
            val names = ModelCatalog.known.joinToString(", ") { it.first }
            if (arg == null) { notice("Modèle : ${ModelCatalog.display(selectedModel)}. Usage : /model <nom> — $names."); return true }
            val id = ModelCatalog.resolve(arg)
            if (ModelCatalog.known.none { it.first == id }) { notice("Modèle « $arg » inconnu. Disponibles : $names."); return true }
            selectModel(id)
            notice("Modèle : ${ModelCatalog.display(id)}${if (selectedEffort == "auto") "" else " · effort $selectedEffort"} (dès le prochain message).")
        } else {
            val levels = effortChoices(selectedModel)
            if (arg == null) { notice("Effort : $selectedEffort. Usage : /effort <niveau> — ${levels.joinToString(", ")}."); return true }
            val level = arg.lowercase()
            if (level !in levels) { notice("Effort « $arg » non pris en charge par ce modèle. Disponibles : ${levels.joinToString(", ")}."); return true }
            selectedEffort = level; refreshModelButton(); saveChoices()
            notice("Effort : $level (dès le prochain message).")
        }
        return true
    }

    private fun selectModel(id: String) {
        selectedModel = id
        // un effort que le nouveau modèle n'accepte pas ferait échouer la CLI : retour à « auto »
        if (selectedEffort !in effortChoices(id)) selectedEffort = "auto"
        refreshModelButton(); saveChoices()
    }

    private fun showModelMenu(anchor: java.awt.Component) {
        val g = DefaultActionGroup()
        fun item(id: String) {
            val desc = ModelCatalog.description(id)
            g.add(choice(ModelCatalog.label(id), if (desc != null) "$desc ($id)" else id, { selectedModel == id }) { selectModel(id) })
        }
        val fromCli = ModelCatalog.all()
        if (fromCli.isEmpty()) {
            g.addSeparator("Modèle")
            (settings.models() + selectedModel).distinct().forEach(::item)
        } else {
            g.addSeparator("Modèle")
            fromCli.filter { it.isAlias }.forEach { item(it.id) }
            val listed = fromCli.map { it.id }.toSet()
            // modèles personnalisés (réglages) et modèle courant s'il n'est pas annoncé par la CLI
            (settings.models() + selectedModel).distinct().filter { it !in listed }.forEach(::item)
            val others = fromCli.filterNot { it.isAlias }
            if (others.isNotEmpty()) { g.addSeparator("Autres versions"); others.forEach { item(it.id) } }
        }
        val efforts = effortChoices(selectedModel)
        if (efforts.size > 1) {
            g.addSeparator("Effort")
            efforts.forEach { e -> g.add(choice(e, null, { selectedEffort == e }) { selectedEffort = e; refreshModelButton(); saveChoices() }) }
        } else if (ModelCatalog.all().isNotEmpty()) {
            g.addSeparator("Effort : non pris en charge par ce modèle")
        }
        popupOf(g, anchor, right = true)
    }

    private fun showPlusMenu(anchor: java.awt.Component) {
        val g = DefaultActionGroup()
        g.add(action("Joindre des fichiers ou des images…", AllIcons.General.Add) { addFiles() })
        g.add(action("Mentionner un fichier (@)", AllIcons.FileTypes.Any_type) { input.requestFocusInWindow(); input.insert("@", input.caretPosition) })
        g.add(action("Commandes (/)", AllIcons.Actions.Execute) { input.requestFocusInWindow(); input.insert("/", input.caretPosition) })
        popupOf(g, anchor)
    }

    private val usageLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.emptyRight(6)
        toolTipText = "Tokens cumulés de cette conversation (entrée / sortie)"
    }
    private var usageIn = 0
    private var usageOut = 0
    private var skipAttachOnce = false
    private val slashCommands = Constants.slashPrompts

    // Quota de la session de 5 h : icône batterie cliquable (FR-63) et statut en direct
    private val batteryLabel = JBLabel().apply {
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        iconTextGap = JBUI.scale(4)
        border = JBUI.Borders.empty(0, 6)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { showUsageDetails() }
        })
    }
    private val cancelResumeLink = ActionLink("Annuler la reprise").apply {
        isVisible = false
        addActionListener { cancelResume(); session.entries.add(Entry(Kind.NOTICE, "Reprise automatique annulée.")); render() }
    }
    private val statusLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(2, 8)
    }

    // Panneau d'interaction : approbation, plan, question (IDE ou téléphone, le premier gagne)
    private val permText = JBLabel()
    private val permBody = JBTextArea(4, 40).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val permBodyScroll = JBScrollPane(permBody)
    private val permButtons = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0))
    private val permFree = com.intellij.ui.components.JBTextField().apply {
        emptyText.setText("Réponse libre…")
        addActionListener { sendFree() }
    }
    private val permFreeRow = JPanel(BorderLayout(4, 0)).apply {
        add(permFree, BorderLayout.CENTER)
        add(JButton("Répondre").apply { addActionListener { sendFree() } }, BorderLayout.EAST)
    }
    private val permPanel = JPanel(BorderLayout(0, 4)).apply {
        isVisible = false
        border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.ORANGE, 1), JBUI.Borders.empty(6))
        add(permText, BorderLayout.NORTH)
        add(permBodyScroll, BorderLayout.CENTER)
        add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(permFreeRow); add(permButtons)
        }, BorderLayout.SOUTH)
    }

    init {
        val group = DefaultActionGroup().apply {
            add(action("Recommencer à zéro dans cet onglet", AllIcons.Actions.Restart) { newSession() })
            add(action("Renommer cet onglet", AllIcons.Actions.Edit) { renameTab() })
            add(action("Sessions (reprendre, renommer, archiver, supprimer)", AllIcons.Vcs.History) { showSessions() })
            add(action("Interrompre", AllIcons.Actions.Suspend, { streaming }) { stop() })
            add(action("Fichiers modifiés par Claude (comparer avec l'état avant)", AllIcons.Actions.Diff, { changedFiles.isNotEmpty() }) { showChangedFiles() })
            add(action("Rechercher dans la conversation", AllIcons.Actions.Find) { searchInChat() })
            add(action("Dupliquer la conversation (fork au prochain message)", AllIcons.Actions.Copy, { session.id != null && !streaming }) {
                forkNext = true
                session.entries.add(Entry(Kind.NOTICE, "Fork : le prochain message démarre une nouvelle branche de cette conversation."))
                render(forceBottom = true)
            })
            add(toggle("Afficher la réflexion", AllIcons.Actions.Preview, { showThinking }) { showThinking = it; render() })
            add(toggle("Afficher les outils", AllIcons.Toolwindows.ToolWindowHierarchy, { showTools }) { showTools = it; render() })
            add(toggle("Reprendre automatiquement quand le quota est rempli (cet onglet)", AllIcons.Actions.Resume, { autoResumeOn }) {
                autoResumeOn = it
                if (!it) cancelResume()
                else if (sessionLocked && resumeAt == 0L) scheduleLockedResume()
                render()
            })
            add(toggle("Verrouiller automatiquement quand le quota est épuisé", AllIcons.Actions.InlaySecuredShield, { quotaGuardOn }) { setQuotaGuard(it) })
            add(toggle("Débloquer à distance depuis le téléphone (cette conversation)", AllIcons.Actions.Share, { remoteOn }) { setRemote(it) })
            add(action("Serveurs MCP", AllIcons.Nodes.Plugin) { showMcpPopup() })
            add(action("Réglages", AllIcons.General.GearPlain) { openSettings() })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("ClaudeChat", group, true)
        toolbar.targetComponent = this

        val north = JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.WEST)
            add(titleLabel, BorderLayout.CENTER)
        }
        val inputScroll = JBScrollPane(input).apply { border = JBUI.Borders.empty(); viewportBorder = JBUI.Borders.empty() }
        val topRows = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(extrasRow); add(queueRow)
        }
        val bottom = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(2, 6, 6, 6)
            add(hintsStrip, BorderLayout.NORTH)
            add(composerCard(inputScroll, topRows, input, listOf(plusButton, modeButton, contextChip), listOf(modelButton, ring, sendControl)), BorderLayout.CENTER)
        }
        val splitter = JBSplitter(true, 0.78f).apply {
            firstComponent = JPanel(BorderLayout()).apply {
                add(JPanel(BorderLayout()).apply { add(JPanel(BorderLayout()).apply { add(searchBar, BorderLayout.NORTH); add(stickyBar, BorderLayout.CENTER) }, BorderLayout.NORTH); add(transcriptCards, BorderLayout.CENTER) }, BorderLayout.CENTER)
                add(JPanel(BorderLayout()).apply { add(JPanel(BorderLayout()).apply {
                    add(statusLabel, BorderLayout.CENTER)
                    add(JPanel(FlowLayout(FlowLayout.RIGHT, 2, 0)).apply { add(cancelResumeLink); add(usageLabel); add(batteryLabel) }, BorderLayout.EAST)
                }, BorderLayout.NORTH)
                add(permPanel, BorderLayout.CENTER)
            }, BorderLayout.SOUTH)
            }
            secondComponent = bottom
        }
        add(north, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
        ring.onClick = { showContextDetails() }
        syncSend(); refreshModelButton(); refreshContextChip()
        project.messageBus.connect(parent).subscribe(
            com.intellij.openapi.fileEditor.FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : com.intellij.openapi.fileEditor.FileEditorManagerListener {
                override fun selectionChanged(event: com.intellij.openapi.fileEditor.FileEditorManagerEvent) { SwingUtilities.invokeLater { refreshContextChip() } }
            },
        )
        render(forceBottom = true)
        updateUsage()
        updateQuota(); updateStatus()
        if (remoteOn) RemoteBridge.register(phoneSink)
        if (System.currentTimeMillis() - settings.state.rlAt > Constants.quotaStaleMs) probeQuota()
        ApplicationManager.getApplication().executeOnPooledThread { RemoteBridge.ensureStarted() }
        loadProjectFiles()
        installPasteInterceptor(parent)
        object : com.intellij.openapi.project.DumbAwareAction() {
            override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) = searchInChat()
        }.registerCustomShortcutSet(com.intellij.openapi.actionSystem.CommonShortcuts.getFind(), this)
        // commandes slash de la CLI, chargées dès l'ouverture pour être proposées dès la première saisie
        ApplicationManager.getApplication().executeOnPooledThread {
            val info = CliTurn.fetchInit(settings.cliPath(), cwd)
            if (info.commands.isNotEmpty()) cliCommands = info.commands
            if (info.models.isNotEmpty()) {
                ModelCatalog.update(info.models)
                ApplicationManager.getApplication().invokeLater({ refreshModelButton() }, ModalityState.any())
            }
        }
    }
    @Volatile private var cliCommands: List<CliCommand> = emptyList()

    fun shutdown() { idleTurn?.kill(); idleTurn = null; resumeAt = 0; RemoteBridge.unregister(phoneSink); abandonTurn(); changeExec.shutdownNow() }

    // ---------- Barre d'outils ----------

    private fun action(text: String, icon: Icon, enabled: () -> Boolean = { true }, run: () -> Unit) = panelAction(text, icon, enabled, run)

    private fun toggle(text: String, icon: Icon, get: () -> Boolean, set: (Boolean) -> Unit) = panelToggle(text, icon, get, set)

    /**
     * Demande confirmation si Claude répond encore : [consequence] décrit ce qui sera interrompu. Renvoie true s'il
     * n'y a rien d'en cours ou si l'utilisateur confirme. Utilisé aussi à la fermeture de l'onglet (voir la fenêtre d'outils).
     */
    fun confirmDiscard(consequence: String, yes: String): Boolean {
        val msg = busyWarning(streaming, queue.size, consequence) ?: return true
        return Messages.showYesNoDialog(project, msg, "Réponse en cours", yes, "Annuler", Messages.getWarningIcon()) == Messages.YES
    }

    private fun newSession() {
        if (!confirmDiscard("Démarrer une nouvelle conversation interrompt la réponse en cours (la conversation actuelle reste dans l'historique des sessions).", "Interrompre et recommencer")) return
        abandonTurn()
        suggestion = null; clearChangedFiles(); cancelResume(); session = Session(); customTitle = null; welcome.shuffle(); resetUsage(); allowAll = false; quotaGuardOn = false; sessionLocked = false; applyRemote(settings.state.remoteDefault)
        render(forceBottom = true)
        input.requestFocusInWindow()
    }

    fun loadSession(s: Session) {
        if (!confirmDiscard("Charger une autre session interrompt la réponse en cours.", "Interrompre et charger")) return
        abandonTurn()
        suggestion = null; clearChangedFiles(); cancelResume(); session = s; customTitle = null; allowAll = false; quotaGuardOn = false; sessionLocked = false; applyRemote(settings.state.remoteDefault)
        resetUsage()
        render(forceBottom = true)
    }

    // ---------- Bouton « copier » au survol d'une réponse ----------

    private val copyButton = JBLabel(AllIcons.Actions.Copy).apply {
        toolTipText = "Copier la réponse"
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        border = JBUI.Borders.empty(3)
        isOpaque = true
        background = UIUtil.getPanelBackground()
        isVisible = false
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                copyPayload?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) }
                icon = AllIcons.Actions.Checked
                javax.swing.Timer(1200) { icon = AllIcons.Actions.Copy }.apply { isRepeats = false; start() }
            }
            override fun mouseExited(e: java.awt.event.MouseEvent) { hideCopyIfOutside(SwingUtilities.convertPoint(this@apply, e.point, view)) }
        })
    }

    init {
        view.add(copyButton)
        view.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: java.awt.event.MouseEvent) { updateCopyHover(e.point) }
        })
        view.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseExited(e: java.awt.event.MouseEvent) { hideCopyIfOutside(e.point) }
        })
    }
    private fun hideCopyIfOutside(p: java.awt.Point) {
        if (!copyButton.bounds.contains(p) && !view.bounds.let { java.awt.Rectangle(0, 0, it.width, it.height) }.contains(p)) {
            copyButton.isVisible = false; copyPayload = null
        }
    }

    /** Copiable au survol : les blocs de code et les citations (pas les phrases de commentaire de Claude). */
    private fun updateCopyHover(p: java.awt.Point) {
        val doc = view.document as? javax.swing.text.html.HTMLDocument ?: return
        val off = view.viewToModel2D(p)
        fun find(prefix: String, n: Int): Int = (0 until n).firstOrNull { i ->
            doc.getElement("$prefix$i")?.let { off >= it.startOffset && off < it.endOffset } == true
        } ?: -1
        var el: javax.swing.text.Element? = null
        var payload: String? = null
        val c = find("code", codeTexts.size)
        if (c >= 0) { el = doc.getElement("code$c"); payload = codeTexts[c] }

        if (el == null || payload == null) {
            if (!copyButton.bounds.contains(p)) { copyButton.isVisible = false; copyPayload = null }
            return
        }
        val top = runCatching { view.modelToView2D(el.startOffset)?.bounds?.y }.getOrNull() ?: return
        val bottom = runCatching { view.modelToView2D(maxOf(el.startOffset, el.endOffset - 1))?.bounds?.let { it.y + it.height } }.getOrNull() ?: return
        val size = copyButton.preferredSize
        val vis = view.visibleRect
        val y = maxOf(top, minOf(vis.y + 4, bottom - size.height))
        copyPayload = payload
        copyButton.toolTipText = "Copier"
        copyButton.setBounds(maxOf(0, vis.x + vis.width - size.width - 14), y, size.width, size.height)
        copyButton.isVisible = true
    }

    private fun openSettings() {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, ClaudeConfigurable::class.java)
    }

    private fun showSessions() {
        SessionsDialog(project, cwd, session.id) { s, newTab -> if (newTab) ChatToolWindowFactory.openTab(project, s) else loadSession(s) }.show()
    }

    /** Appelé par l'action « Envoyer la sélection ». */
    fun insertSnippet(fileName: String, lang: String, code: String) {
        val prefix = if (input.text.isBlank()) "" else "\n"
        input.append("$prefix${if (fileName.isNotBlank()) "Fichier : $fileName\n" else ""}```$lang\n$code\n```\n")
        input.requestFocusInWindow()
        input.caretPosition = input.document.length
    }

    /** Raccourci des actions « clic droit » : commande + sélection, envoi immédiat. */
    fun ask(command: String, fileName: String, lang: String, code: String) {
        if (streaming) return
        input.text = "/$command\n\n" + (if (fileName.isNotBlank()) "Fichier : $fileName\n" else "") + "```$lang\n$code\n```"
        skipAttachOnce = true
        send()
    }

    // ---------- Envoi ----------

    private fun expandSlash(t: String): String {
        val m = Regex("""^/(\w+)[ \t]*(.*)$""", RegexOption.DOT_MATCHES_ALL).find(t) ?: return t
        val base = slashCommands[m.groupValues[1].lowercase()] ?: return t
        val rest = m.groupValues[2].trim()
        return if (rest.isEmpty()) base else "$base\n\n$rest"
    }

    private fun send(mode: SendMode = busyMode) {
        if (sessionLocked) return
        val original = input.text.trim()
        if (original.isEmpty() && extraFiles.isEmpty() && extraImages.isEmpty()) return
        history.add(original)
        input.text = ""
        if (original.equals("/mcp", ignoreCase = true)) { showMcpPopup(); return }   // écran du plugin : la CLI ne peut pas l'afficher
        if (original.equals("/clear", ignoreCase = true)) { newSession(); return }       // la CLI ne répond que par un événement de remise à zéro, ignoré ici
        if (slashChoice(original)) return
        Regex("""^/mcp[ \t]+(reconnect|enable|disable)[ \t]+(\S+)$""", RegexOption.IGNORE_CASE).find(original)?.let { mcpAction(it.groupValues[1].lowercase(), it.groupValues[2]); return }
        if (streaming) {
            if (mode == SendMode.REFINE) refine(original) else { queue.add(original); updateQueue() }
            return
        }
        dispatch(original)
    }

    private val refinedOriginals = HashMap<String, String>()

    /** Précise la consigne en cours : injecté au prochain point d'arrêt de Claude, sans interruption. */
    private fun refine(original: String) {
        val t = turn
        if (t == null || !streaming) { if (streaming) { queue.add(original); updateQueue() } else dispatch(original); return }
        val text = expandSlash(original)
        val body = (mentionAttachments(original).map { it.second } + text).joinToString("\n\n")
        val entry = Entry(Kind.USER, text, note = "⚡ précision envoyée pendant la réponse")
        session.entries.add(entry)
        refinedOriginals[body.trim()] = original
        if (!t.refine(body)) {                       // le tour vient de se terminer : on retombe sur la file
            session.entries.remove(entry); refinedOriginals.remove(body.trim())
            if (streaming) { queue.add(original); updateQueue() } else dispatch(original)
            return
        }
        render(forceBottom = true)
    }

    private fun dispatch(original: String, fromPhone: Boolean = false, allowLocked: Boolean = false) {
        if (sessionLocked && !allowLocked) return
        val text = expandSlash(original)
        val noAttach = skipAttachOnce
        skipAttachOnce = false
        val blocks = mutableListOf<Pair<String, String>>()
        if (contextOn && !noAttach) currentFileAttachment()?.let { blocks.add(it) }
        blocks.addAll(extraFiles)
        blocks.addAll(mentionAttachments(original, projectOnly = fromPhone))
        val files = blocks.distinctBy { it.first }
        val images = extraImages.toList()
        extraFiles.clear(); extraImages.clear(); updateExtras()

        val content = JsonArray()
        images.forEach { (_, media, b64) ->
            content.add(JsonObject().apply {
                addProperty("type", "image")
                add("source", JsonObject().apply { addProperty("type", "base64"); addProperty("media_type", media); addProperty("data", b64) })
            })
        }
        val body = (files.map { it.second } + text).filter { it.isNotBlank() }.joinToString("\n\n")
        content.add(JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", body.ifBlank { "(pièce jointe)" })
        })
        // les images jointes s'affichent en miniatures dans le message ; seules celles qu'on n'a pu réduire restent nommées
        val thumbs = images.map { Images.thumb(it.third) }
        val attached = (files.map { it.first } + images.filterIndexed { i, _ -> thumbs[i] == null }.map { it.first }).distinct()
            .takeIf { it.isNotEmpty() }?.joinToString(", ")
        session.entries.add(Entry(Kind.USER, text, attached = attached, thumbs = thumbs.filterNotNull()))
        if (session.entries.count { it.kind == Kind.USER } == 1) {
            session.title = (original.lineSequence().firstOrNull { it.isNotBlank() } ?: attached ?: "Pièce jointe").take(60)
        }
        startTurn(content)
    }

    private fun currentMode() = selectedMode

    private fun startTurn(content: JsonArray) {
        streaming = true
        interrupted = false
        openKind = null
        val gen = ++generation
        idleTurn?.kill(); idleTurn = null // le nouveau message ouvre son propre processus
        turnStart = System.currentTimeMillis(); lastDurationMs = 0L; liveOut = 0; lastLimits = null
        suggestion = null
        // photo du projet avant que Claude agisse (hors EDT) ; les fichiers que l'utilisateur a modifiés depuis la réponse précédente repartent de zéro
        changeExec.execute { runCatching { changeTracker.startTurn(); fsBaseline.capture() }.onFailure { LOG.warn("Photo du projet impossible : $it") } }
        tick()
        val model = selectedModel.ifBlank { settings.state.model }
        settings.state.model = model
        settings.state.effort = selectedEffort
        settings.state.permissionMode = currentMode()
        render(forceBottom = true)

        val fork = forkNext
        forkNext = false
        val opts = TurnOptions(
            settings.cliPath(), cwd, model, effortChoices(model).let { if (selectedEffort in it) selectedEffort else "auto" }, currentMode(),
            session.id, settings.state.system, emptyList(), fork, waitForMcp = true, suggestions = settings.state.promptSuggestions,
        )
        ApplicationManager.getApplication().executeOnPooledThread {
            val t = CliTurn(opts, content, listener(gen))
            ApplicationManager.getApplication().invokeLater({ if (gen == generation) turn = t else t.kill() }, ModalityState.any())
            t.start()
        }
    }

    private fun ui(gen: Int, run: () -> Unit) =
        ApplicationManager.getApplication().invokeLater({ if (gen == generation) run() }, ModalityState.any())

    private fun listener(gen: Int) = object : TurnListener {
        override fun onInit(sessionId: String, model: String?) = ui(gen) { session.id = sessionId; activeModel = model ?: activeModel; updateStatus() }
        override fun onLiveUsage(contextTokens: Int, outputTokens: Int) = ui(gen) { liveCtx = contextTokens; liveOut = outputTokens; updateStatus() }
        override fun onRateLimits(limits: RateLimits) = ui(gen) { lastLimits = limits; applyLimits(limits) }
        override fun onSuggestion(text: String) = ui(gen) { setSuggestion(text) }
        override fun onTitle(title: String) = ui(gen) { applyCliTitle(title) }
        override fun onContextWindow(model: String, tokens: Int) = ui(gen) { contextWindows[model] = tokens; updateRing() }
        override fun onRefineLost(texts: List<String>) = ui(gen) {
            texts.forEach { body ->
                val i = session.entries.indexOfLast { it.kind == Kind.USER && it.note != null }
                if (i >= 0) session.entries.removeAt(i)
                queue.add(0, refinedOriginals.remove(body.trim()) ?: body)
            }
            session.entries.add(Entry(Kind.NOTICE, "Précision arrivée trop tard (réponse presque terminée) : elle est envoyée juste après, comme message empilé."))
            updateQueue()
        }
        override fun onText(delta: String) = ui(gen) { append(Kind.TEXT, delta) }
        override fun onThinking(delta: String) = ui(gen) { append(Kind.THINKING, delta) }
        override fun onToolUse(id: String, name: String, input: JsonObject) {
            // état du fichier avant que l'outil s'exécute : lu tout de suite, sans attendre le passage sur l'EDT
            changeTracker.beforeEdit(name, input)
            if (isCommandTool(name)) commandStarts[id] = System.currentTimeMillis()
            if (rewritesWorkingTree(name, input)) gitTreeCommands.add(id)
            onToolUseUi(gen, id, name, input)
        }
        private fun onToolUseUi(gen: Int, id: String, name: String, input: JsonObject) = ui(gen) {
            openKind = null
            if (session.entries.none { it.toolId == id }) session.entries.add(Entry(Kind.TOOL, toolId = id, toolName = name, input = input, model = activeModel))
            scheduleRender()
        }
        override fun onToolResult(id: String, text: String, isError: Boolean) {
            // une commande vient de se terminer : on cherche ce qu'elle a changé (fenêtre = durée de son exécution)
            commandStarts.remove(id)?.let {
                if (gitTreeCommands.remove(id)) changeExec.execute { runCatching { fsBaseline.capture() }.onFailure { LOG.warn("Photo du projet impossible : $it") } }
                else requestCommandScan(it, System.currentTimeMillis())
            }
            onToolResultUi(gen, id, text, isError)
        }
        private fun onToolResultUi(gen: Int, id: String, text: String, isError: Boolean) = ui(gen) {
            val e = session.entries.firstOrNull { it.toolId == id }
            e?.result = text; e?.isError = isError
            if (e?.toolName?.let { it in WRITE_TOOLS } == true) { renderer.linker.invalidate(); scheduleRefresh(e); scheduleChangedFilesRefresh() }
            scheduleRender()
        }
        override fun onPermission(req: PermissionRequest) = ui(gen) {
            if (allowAll && req.tool != "AskUserQuestion" && req.tool != "ExitPlanMode") turn?.allow(req.requestId, req.input)
            else enqueue(req, gen)
        }
        override fun onUsage(input: Int, output: Int, costUsd: Double) = ui(gen) {
            usageIn += input; usageOut += output; this@ChatPanel.costUsd += costUsd; updateUsage()
        }
        override fun onDone(isError: Boolean, message: String?) = ui(gen) { finish(isError, message) }
        override fun onMcpProblem(servers: List<String>) = ui(gen) {
            session.entries.add(Entry(Kind.NOTICE, "Serveur MCP non connecté : ${servers.joinToString(", ")}. Ses outils sont indisponibles pour cette réponse (voir la fenêtre MCP)."))
            scheduleRender()
        }
        override fun onResumed() = ui(gen) {
            if (streaming) return@ui
            streaming = true; interrupted = false; openKind = null
            turn = idleTurn
            turnStart = System.currentTimeMillis(); lastDurationMs = 0L; liveOut = 0
            tick(); syncSend()
        }
    }

    private fun scheduleResume(atMs: Long, fromLock: Boolean = sessionLocked) {
        resumeAt = atMs; resumeAttempts++
        lockResume = fromLock
        pollResume()
    }

    /** Vérifie toutes les 30 s (robuste à la mise en veille) si l'heure de reprise est passée. */
    private fun pollResume() {
        if (resumeAt == 0L) return
        if (!streaming && System.currentTimeMillis() >= resumeAt) {
            val resumeFromLock = lockResume
            resumeAt = 0
            lockResume = false
            if (resumeFromLock && sessionLocked) {
                sessionLocked = false
                updateStatus()
                syncSend()
            }
            val extra = queue.joinToString("\n\n").also { queue.clear(); updateQueue() }
            session.entries.add(Entry(Kind.NOTICE, "Reprise automatique après réinitialisation du quota…"))
            if (remoteOn) RemoteBridge.notifyPhone("▶ [${project.name}] Reprise automatique de la conversation.")
            skipAttachOnce = true
            dispatch("Le quota est réinitialisé : reprends ta tâche là où tu t'étais arrêté." + if (extra.isNotEmpty()) "\n\n$extra" else "", allowLocked = true)
            return
        }
        updateStatus()
        val wait = if (streaming) 30_000L else minOf(30_000L, (resumeAt - System.currentTimeMillis()).coerceAtLeast(1))
        alarm.addRequest({ pollResume() }, wait)
    }

    // ---------- Fichiers modifiés par Claude ----------

    /** Outils qui peuvent toucher n'importe quel fichier sans le déclarer : commandes, sous-agents, outils MCP. */
    private fun isCommandTool(name: String) = name == "Bash" || name == "Task" || name == "Agent" || name.startsWith("mcp__")

    /**
     * Demande l'analyse de ce que la commande a changé. Les demandes qui arrivent pendant qu'une analyse est en cours sont
     * regroupées en une seule, sur la réunion de leurs fenêtres (un outil MCP rapide ne déclenche pas un parcours du disque chacun).
     */
    private fun requestCommandScan(start: Long, end: Long) {
        val prev = pendingScan.getAndUpdate { cur -> if (cur == null) start to end else minOf(cur.first, start) to maxOf(cur.second, end) }
        if (prev != null) return                              // une analyse est déjà prévue : elle prendra cette fenêtre aussi
        changeExec.execute {
            val w = pendingScan.getAndSet(null) ?: return@execute
            runCatching { changeTracker.afterCommand(fsBaseline, w.first, w.second) }.onFailure { LOG.warn("Analyse des changements impossible : $it") }
            ApplicationManager.getApplication().invokeLater({ scheduleChangedFilesRefresh() }, ModalityState.any())
        }
    }

    private fun scheduleChangedFilesRefresh() { alarm.cancelRequest(changesTask); alarm.addRequest(changesTask, 300) }

    /** Relit l'état des fichiers suivis (hors EDT : accès disque et calcul des différences) puis met la ligne à jour. */
    private fun refreshChangedFiles() {
        if (changeTracker.isEmpty) { changedFiles = emptyList(); updateHints(); return }
        ApplicationManager.getApplication().executeOnPooledThread {
            val list = changeTracker.changes()
            ApplicationManager.getApplication().invokeLater({ changedFiles = list; updateHints() }, ModalityState.any())
        }
    }

    private fun clearChangedFiles() { changeTracker.clear(); changedFiles = emptyList(); updateHints() }

    private fun showChangedFiles() {
        val files = changedFiles
        if (files.isEmpty()) return
        ChangedFilesView.show(project, files) { rolledBack ->
            changeTracker.forget(rolledBack.map { it.path })
            changeTracker.changes().also { changedFiles = it; updateHints() }
        }
    }

    /** Titre de la conversation proposé par la CLI, sauf si l'utilisateur a renommé l'onglet lui-même. */
    private fun applyCliTitle(title: String) {
        if (customTitle != null || title.isBlank() || title == session.title) return
        session.title = title
        render()
    }

    private val titleTask = Runnable { refreshCliTitle() }
    private var titleChecks = 0

    /**
     * La CLI génère le titre de la session après la réponse, en l'écrivant dans le fichier de session : on le relit
     * quelques fois (2,5 s, 7,5 s, 12,5 s après la fin) pour que l'onglet ne garde pas le début du premier message.
     */
    private fun scheduleTitleRefresh() {
        if (customTitle != null || session.id == null) return
        titleChecks = 0
        alarm.cancelRequest(titleTask); alarm.addRequest(titleTask, 2_500)
    }

    private fun refreshCliTitle() {
        val sid = session.id ?: return
        if (customTitle != null) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val t = SessionStore.liveTitle(cwd, sid)
            ApplicationManager.getApplication().invokeLater({
                if (session.id == sid && t != null) applyCliTitle(t)
                if (session.id == sid && ++titleChecks < 3) alarm.addRequest(titleTask, 5_000)
            }, ModalityState.any())
        }
    }

    private fun cancelResume() { resumeAt = 0; resumeAttempts = 0; lockResume = false; updateStatus() }

    private fun scheduleLockedResume() {
        val now = System.currentTimeMillis() / 1000
        val windows = listOfNotNull(fiveHourWindow(), weekWindow())
        val exhaustedResets = windows
            .filter { Quota.remainingPercent(it, now) == 0 }
            .map { it.resetsAt }
            .filter { it > now }
        val next = exhaustedResets.maxOrNull() ?: windows.firstOrNull { it.resetsAt > now }?.resetsAt
        val delay = settings.state.autoResumeDelayMin.coerceAtLeast(0) * 60L
        val at = if (next != null) (next + delay) * 1000 else System.currentTimeMillis() + QuotaGuard.FALLBACK_SEC * 1000
        scheduleResume(at, fromLock = true)
    }

    private var hourglassFrame = 0

    private fun tick() {
        // dernier passage après la fin : sans ce rafraîchissement, « Réponse en cours » resterait affiché, sablier figé
        if (!streaming) { updateStatus(); return }
        updateStatus()
        hourglassFrame++
        alarm.addRequest({ tick() }, 500)
    }

    private fun updateRing() {
        val window = contextWindows[activeModel ?: selectedModel] ?: 200_000
        ring.percent = (liveCtx.toLong() * 100 / window).toInt()
        ring.toolTipText = "Contexte : ${"%,d".format(liveCtx)} / ${"%,d".format(window)} tokens (${ring.percent} %) — cliquer pour le détail"
    }

    private fun updateStatus() {
        updateRing()
        val model = activeModel?.let { ModelCatalog.label(it) }
        cancelResumeLink.isVisible = resumeAt > 0
        if (resumeAt > 0) {
            val at = java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(resumeAt), java.time.ZoneId.systemDefault())
            val left = Quota.remaining(resumeAt / 1000, System.currentTimeMillis() / 1000)
            statusLabel.text = (if (sessionLocked) "🔒 Session verrouillée · " else "") +
                "⏸ Quota atteint — reprise automatique à ${java.time.format.DateTimeFormatter.ofPattern("HH:mm").format(at)} (dans $left)"
            return
        }
        statusLabel.text = if (streaming) {
            val sec = (System.currentTimeMillis() - turnStart) / 1000
            "%s Réponse en cours · %d:%02d · contexte %s · sortie %s tokens".format(if (hourglassFrame % 2 == 0) "⏳" else "⌛", sec / 60, sec % 60, fmt(liveCtx), fmt(liveOut)) +
                (model?.let { " · $it" } ?: "")
        } else listOfNotNull(
            model?.let { "$it · contexte ${fmt(liveCtx)} tokens" },
            lastDurationMs.takeIf { it > 0 }?.let { "réponse en ${formatDuration(it)}" },
        ).joinToString(" · ")
        if (sessionLocked) statusLabel.text = "🔒 Session verrouillée — nouveaux envois bloqués · ${statusLabel.text}"
        else if (quotaGuardOn) statusLabel.text = "🛡 Protection de quota active · ${statusLabel.text}"
        statusLabel.toolTipText = activeModel?.let { "Modèle utilisé : $it" }
    }

    private fun applyLimits(limits: RateLimits) {
        limits.fiveHour?.let { settings.state.rlFiveUtil = it.utilization; settings.state.rlFiveReset = it.resetsAt }
        limits.sevenDay?.let { settings.state.rlWeekUtil = it.utilization; settings.state.rlWeekReset = it.resetsAt }
        settings.state.rlAt = System.currentTimeMillis()
        quotaError = null
        updateQuota()
        if (quotaGuardOn && quotaExhausted()) lockForQuota()
    }

    /** Mesure les quotas hors conversation (au démarrage, ou via « Actualiser »). */
    private fun probeQuota(onDone: () -> Unit = {}) {
        if (!QuotaProbeGate.tryStart()) return
        quotaError = null
        ApplicationManager.getApplication().executeOnPooledThread {
            val r = CliTurn.probeQuota(settings.cliPath(), cwd)
            QuotaProbeGate.finish()
            ApplicationManager.getApplication().invokeLater({
                r.limits?.let { applyLimits(it) } ?: run { quotaError = r.error; LOG.warn("Mesure des quotas impossible : ${r.error}") }
                updateQuota(); onDone()
            }, ModalityState.any())
        }
    }

    private fun fiveHourWindow() = settings.state.takeIf { it.rlFiveUtil >= 0 }?.let { QuotaWindow(it.rlFiveUtil, it.rlFiveReset) }
    private fun weekWindow() = settings.state.takeIf { it.rlWeekUtil >= 0 }?.let { QuotaWindow(it.rlWeekUtil, it.rlWeekReset) }
    private fun quotaExhausted(): Boolean {
        val now = System.currentTimeMillis() / 1000
        return listOfNotNull(fiveHourWindow(), weekWindow()).any { Quota.remainingPercent(it, now) == 0 }
    }

    private fun setQuotaGuard(armed: Boolean) {
        quotaGuardOn = armed
        if (armed && quotaExhausted()) lockForQuota()
        else if (!armed && sessionLocked) {
            unlockSession()
            return
        } else {
            updateStatus()
            if (armed) probeQuota()
        }
    }

    private fun lockForQuota() {
        if (!sessionLocked) {
            sessionLocked = true
            updateStatus()
            syncSend()
        }
        if (streaming) stop()
        if (autoResumeOn && resumeAt == 0L) scheduleLockedResume()
    }

    private fun unlockSession() {
        sessionLocked = false
        if (lockResume) cancelResume()
        updateStatus()
        syncSend()
        if (streaming) return
        if (resumeAt > 0L) { pollResume(); return }
        if (queue.isNotEmpty()) {
            val merged = queue.joinToString("\n\n")
            queue.clear(); updateQueue()
            dispatch(merged)
        }
    }

    /** Batterie = part restante de la fenêtre de 5 h ; même icône sur l'onglet. */
    private fun updateQuota() {
        val now = System.currentTimeMillis() / 1000
        val remaining = Quota.remainingPercent(fiveHourWindow(), now)
        val icon = BatteryIcon(remaining)
        batteryLabel.icon = icon
        batteryLabel.text = remaining?.let { "$it %" } ?: "?"
        batteryLabel.toolTipText = (remaining?.let { "Session de 5 h : $it % restant" } ?: "Session de 5 h : pas encore mesurée") + " — cliquer pour le détail"
        content?.icon = icon
    }

    /** Une fenêtre de quota : titre et pourcentages, jauge colorée, puis moment de la réinitialisation. */
    private fun quotaBlock(title: String, w: QuotaWindow?, now: Long): JComponent {
        val used = Quota.percent(w, now)
        val col = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false; alignmentX = java.awt.Component.LEFT_ALIGNMENT }
        if (used == null) {
            col.add(JBLabel("<html><b>$title</b> : pas encore mesuré</html>"))
            return col
        }
        val reset = w!!.resetsAt
        val whenTxt = if (reset > now) {
            val at = java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochSecond(reset), java.time.ZoneId.systemDefault())
            "réinitialisation dans ${Quota.remaining(reset, now)} (${java.time.format.DateTimeFormatter.ofPattern("EEE HH:mm").format(at)})"
        } else "fenêtre réinitialisée"
        col.add(JBLabel("<html><b>$title</b> : $used % utilisé · ${100 - used} % restant</html>"))
        col.add(Box.createVerticalStrut(JBUI.scale(3)))
        col.add(QuotaBar(used).apply { alignmentX = java.awt.Component.LEFT_ALIGNMENT })
        col.add(Box.createVerticalStrut(JBUI.scale(3)))
        col.add(JBLabel(whenTxt).apply { foreground = UIUtil.getContextHelpForeground() })
        return col
    }

    /**
     * Détail du contexte au clic sur l'anneau. Mesuré par le processus vivant de la conversation s'il y en a un
     * (exact) ; sinon la session est rechargée à part, sans serveurs MCP (approximatif).
     */
    private fun showContextDetails() {
        val live = turn ?: idleTurn
        val sid = session.id
        val waiting = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(JBLabel("Mesure du contexte…").apply { border = JBUI.Borders.empty(8, 12) }, null)
            .setCancelOnClickOutside(true).createPopup()
        showAbove(waiting, ring, true)
        ApplicationManager.getApplication().executeOnPooledThread {
            val usage = live?.contextUsage() ?: CliTurn.contextUsage(settings.cliPath(), cwd, sid)
            ApplicationManager.getApplication().invokeLater({
                waiting.cancel()
                if (usage == null) { Notifier.warn(project, "Contexte non mesuré : la CLI n'a pas répondu."); return@invokeLater }
                val panel = JPanel(BorderLayout()).apply { border = JBUI.Borders.empty(10); add(JBLabel(contextReportHtml(usage)), BorderLayout.CENTER) }
                val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, null)
                    .setTitle("Contexte de la conversation").setResizable(false).setMovable(true).setCancelOnClickOutside(true).createPopup()
                showAbove(popup, ring, true)
            }, ModalityState.any())
        }
    }

    /** Détail de l'utilisation, au clic sur la batterie. */
    private fun showUsageDetails() {
        val now = System.currentTimeMillis() / 1000
        val st = settings.state
        val measured = if (st.rlAt > 0) "Dernière mesure il y a ${Quota.remaining(now, st.rlAt / 1000)}" else "Aucune mesure pour l'instant"
        val html = "<html><body style='width:340px'>" +
            "<b>Cette conversation</b><br/>" +
            "Modèle : ${activeModel?.let { ModelCatalog.display(it) } ?: ModelCatalog.display(selectedModel)}<br/>" +
            "Contexte : ${fmt(liveCtx)} tokens<br/>" +
            "Tokens cumulés : ↑ ${fmt(usageIn)} entrée · ↓ ${fmt(usageOut)} sortie<br/>" +
            (if (costUsd > 0) "Coût estimé : %.2f $<br/>".format(costUsd) else "") +
            (quotaError?.let { "<br/><font color='red'>Mesure impossible : ${StringUtil.escapeXmlEntities(it)}</font>" } ?: "") +
            (if (noQuotaLastTurn) "<br/><font color='red'>La CLI n'a envoyé aucun quota pendant la dernière réponse.</font>" else "") +
            "<br/><font color='gray'>$measured. Les quotas sont fournis par la CLI après chaque réponse.</font></body></html>"
        val quotas = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false
            add(quotaBlock("Session de 5 h", fiveHourWindow(), now))
            add(Box.createVerticalStrut(JBUI.scale(10)))
            add(quotaBlock("Semaine (7 jours)", weekWindow(), now))
            add(Box.createVerticalStrut(JBUI.scale(10)))
        }
        val panel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(10)
            add(quotas, BorderLayout.NORTH)
            add(JBLabel(html), BorderLayout.CENTER)
            add(JButton("Actualiser").apply {
                toolTipText = "Mesure les quotas maintenant (requête minimale, quelques millièmes de dollar)"
                addActionListener { isEnabled = false; text = "Mesure…"; probeQuota { popupRef?.cancel(); showUsageDetails() } }
            }, BorderLayout.SOUTH)
        }
        popupRef = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, null)
            .setTitle("Utilisation de Claude").setRequestFocus(true).setResizable(false).setMovable(true).setCancelOnClickOutside(true)
            .createPopup().also { it.showUnderneathOf(batteryLabel) }
    }

    private fun append(kind: Kind, delta: String) {
        val last = session.entries.lastOrNull()
        if (openKind == kind && last != null && last.kind == kind) last.text += delta
        else { session.entries.add(Entry(kind, delta, model = activeModel)); openKind = kind }
        scheduleRender()
    }

    private fun finish(isError: Boolean, message: String?) {
        streaming = false
        lastDurationMs = if (!isError && !interrupted) System.currentTimeMillis() - turnStart else 0L
        idleTurn = turn // process gardé ouvert un moment : la CLI peut reprendre (tâche de fond), voir onResumed
        turn = null
        updateStatus()
        clearInteractions("Réponse terminée", deny = false)
        refinedOriginals.clear()
        val nowSec = System.currentTimeMillis() / 1000
        val quotaReached = QuotaGuard.blockedUntil(lastLimits, message, nowSec, 0L) != null || quotaExhausted()
        if (quotaGuardOn && quotaReached) lockForQuota()
        val until = if (isError && !interrupted && autoResumeOn && resumeAttempts < MAX_RESUMES)
            QuotaGuard.blockedUntil(lastLimits, message, nowSec, settings.state.autoResumeDelayMin * 60L) else null
        if (!isError) resumeAttempts = 0
        noQuotaLastTurn = !isError && !interrupted && lastLimits == null
        if (noQuotaLastTurn) LOG.info("Aucun rate_limit_event reçu pendant cette réponse")
        if (isError) {
            if (interrupted) session.entries.add(Entry(Kind.NOTICE, "Réponse interrompue."))
            else if (until != null) session.entries.add(Entry(Kind.NOTICE, "Quota atteint : la conversation reprendra automatiquement ${settings.state.autoResumeDelayMin} min après le début de la prochaine session."))
            else session.entries.add(Entry(Kind.ERROR, message ?: "Erreur"))
        }
        if (until != null) {
            scheduleResume(until * 1000)
            if (remoteOn) RemoteBridge.notifyPhone("⏸ [${project.name}] Quota atteint, reprise automatique prévue.")
        }
        changeExec.execute { runCatching { changeTracker.endTurn() } }
        scheduleChangedFilesRefresh()
        if (!isError && !interrupted) scheduleTitleRefresh()
        if (settings.state.notify && !interrupted) Notifier.info(project, "Claude a terminé : ${session.title}")
        if (remoteOn && !interrupted && !isError) {
            val answer = finalAnswer().ifEmpty { "(aucune réponse textuelle)" }
            RemoteBridge.say(phoneSink, "✔ [${project.name} · ${session.title.take(40)}] Claude a terminé :\n\n$answer\n\n↩ Réponds à ce message pour continuer la conversation.")
        } else if (remoteOn && !interrupted && until == null) {
            RemoteBridge.say(phoneSink, "⚠ [${project.name}] Erreur : ${message ?: "inconnue"}")
        }
        render()
        if (queue.isNotEmpty() && resumeAt == 0L && !sessionLocked) {
            val merged = queue.joinToString("\n\n"); queue.clear(); updateQueue()
            dispatch(merged)
        }
    }

    private fun stop() {
        interrupted = true
        clearInteractions("Interrompu depuis l'IDE", deny = true)
        turn?.interrupt()
    }

    private fun abandonTurn() {
        if (streaming) { generation++; turn?.kill(); turn = null; streaming = false; clearInteractions("Conversation fermée", deny = false); updateStatus() }
    }

    // ---------- Permissions, plans, questions ----------

    private fun enqueue(req: PermissionRequest, gen: Int) {
        val i = when (req.tool) {
            "AskUserQuestion" -> { enqueueQuestions(req, gen); return }
            "ExitPlanMode" -> Interaction(req, "Plan proposé par Claude", req.input["plan"]?.asString ?: "",
                listOf("Accepter le plan", "Refuser"), false) { c ->
                if (c == "Accepter le plan") turn?.allow(req.requestId, req.input) else turn?.deny(req.requestId, "L'utilisateur a refusé le plan.")
            }
            else -> Interaction(req, "${req.tool} — ${toolSummary(req.tool, req.input).take(120)}", describeTool(req.tool, req.input),
                listOf("Autoriser", "Refuser", "Tout autoriser (session)"), false) { c -> decide(req, c) }
        }
        offer(i, gen)
    }

    private fun offer(i: Interaction, gen: Int) {
        pending.add(i)
        if (settings.state.notify) Notifier.info(project, "Claude attend une réponse : ${i.title}")
        if (remoteOn) attachRemote(i, gen)
        nextInteraction()
    }

    private fun attachRemote(i: Interaction, gen: Int) {
        if (i.done || i.handle != null) return
        i.handle = RemoteBridge.offer("[${project.name}] ${i.title}", i.body, i.options, i.freeText) { choice ->
            ui(gen) { finishInteraction(i, choice) }
        }
    }

    private fun applyRemote(on: Boolean) {
        remoteOn = on
        if (on) RemoteBridge.register(phoneSink) else RemoteBridge.unregister(phoneSink)
    }

    /** Message libre reçu du téléphone : devient un message de l'utilisateur (ou attend la fin de la réponse). */
    private fun receivePhone(text: String) {
        if (!remoteOn) return
        if (sessionLocked) {
            RemoteBridge.notifyPhone("🔒 Cette session est verrouillée ; le message n’a pas été envoyé.")
            return
        }
        if (streaming) {
            queue.add(text); updateQueue()
            RemoteBridge.say(phoneSink, "📨 Claude est encore au travail : ton message est en file d'attente.")
        } else {
            session.entries.add(Entry(Kind.NOTICE, "📱 Message reçu du téléphone."))
            RemoteBridge.say(phoneSink, "▶ Envoyé à Claude.")
            skipAttachOnce = true
            dispatch(text, fromPhone = true)
        }
    }

    /** Réponse finale à renvoyer au téléphone : le texte après le dernier outil, sinon le dernier texte. */
    private fun finalAnswer(): String {
        val tail = session.entries.takeLastWhile { it.kind != Kind.USER }
        val afterTool = tail.takeLastWhile { it.kind != Kind.TOOL }.filter { it.kind == Kind.TEXT }
        return (afterTool.ifEmpty { tail.filter { it.kind == Kind.TEXT }.takeLast(1) }).joinToString("\n\n") { it.text }.trim()
    }

    /** Active ou coupe l'envoi des demandes de cette conversation vers le téléphone. */
    private fun setRemote(on: Boolean) {
        if (on && !RemoteBridge.isPaired()) {
            Notifier.warn(project, "Accès à distance non prêt : active-le et appaire ton téléphone dans Réglages > Claude Chat.")
            if (ShowSettingsUtil.getInstance().editConfigurable(project, ClaudeConfigurable())) { /* réglages fermés */ }
            if (!RemoteBridge.isPaired()) return
        }
        applyRemote(on)
        val all = listOfNotNull(current) + pending
        if (on) all.forEach { attachRemote(it, generation) }
        else all.forEach { it.handle?.cancel("Accès à distance désactivé pour cette conversation"); it.handle = null }
        updateUsage()
    }

    /** FR-43 : une interaction par question, dans le panneau (et sur le téléphone). */
    private fun enqueueQuestions(req: PermissionRequest, gen: Int) {
        val qs = req.input["questions"]?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
        val answers = JsonObject()
        fun step(idx: Int) {
            if (idx >= qs.size()) {
                turn?.allow(req.requestId, req.input.deepCopy().apply { add("answers", answers) })
                return
            }
            val qo = qs[idx].asJsonObject
            val question = qo["question"]?.asString ?: return step(idx + 1)
            val opts = qo["options"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asJsonObject["label"]?.asString ?: "" } ?: emptyList()
            offer(Interaction(req, qo["header"]?.asString ?: "Question de Claude", question, opts, true) { c ->
                answers.addProperty(question, c); step(idx + 1)
            }, gen)
        }
        step(0)
    }

    private fun nextInteraction() {
        if (current != null) return
        val i = pending.removeFirstOrNull() ?: run { permPanel.isVisible = false; return }
        current = i
        permText.text = "<html><b>${StringUtil.escapeXmlEntities(i.title)}</b></html>"
        permBody.text = i.body; permBody.caretPosition = 0
        permBodyScroll.isVisible = i.body.isNotBlank()
        permButtons.removeAll()
        val canDiff = i.req.tool in EDIT_TOOLS && filePathOf(i.req.input) != null
        if (canDiff) permButtons.add(JButton("Voir le diff").apply { addActionListener { showDiff(i.req) } })
        i.options.forEach { o -> permButtons.add(JButton(o).apply { addActionListener { resolveLocal(i, o) } }) }
        permFreeRow.isVisible = i.freeText
        permFree.text = ""
        permPanel.isVisible = true
        permPanel.revalidate(); permPanel.repaint()
        if (canDiff && settings.state.autoDiff) showDiff(i.req)
    }

    private fun sendFree() { val i = current ?: return; permFree.text.trim().takeIf { it.isNotEmpty() }?.let { resolveLocal(i, it) } }

    private fun resolveLocal(i: Interaction, choice: String) {
        if (i.done) return
        i.handle?.let { if (!it.tryClaim()) return; it.done("l'IDE", choice) }
        finishInteraction(i, choice)
    }

    private fun finishInteraction(i: Interaction, choice: String) {
        if (i.done) return
        i.done = true
        if (current === i) { current = null; permPanel.isVisible = false }
        pending.remove(i)
        i.resolve(choice)
        nextInteraction()
    }

    private fun clearInteractions(reason: String, deny: Boolean) {
        val all = listOfNotNull(current) + pending
        pending.clear(); current = null; permPanel.isVisible = false
        for (i in all) {
            i.done = true
            i.handle?.cancel(reason)
            if (deny) turn?.deny(i.req.requestId, "Interrompu par l'utilisateur")
        }
    }

    /** Applique le choix sur une demande de permission (FR-32 : diff corrigé par l'utilisateur). */
    private fun decide(req: PermissionRequest, choice: String) {
        val edited = editedDocs.remove(req.requestId)?.text
        val prop = proposed.remove(req.requestId)
        val allow = choice != "Refuser"
        if (choice.startsWith("Tout autoriser")) allowAll = true
        if (allow && edited != null && prop != null && edited != prop) {
            val path = filePathOf(req.input)!!
            applyText(path, edited)
            turn?.deny(req.requestId, "L'utilisateur a modifié ta proposition et appliqué lui-même cette version finale du fichier $path. " +
                "Ne refais pas la modification ; relis le fichier si nécessaire.")
        } else if (allow) turn?.allow(req.requestId, req.input)
        else turn?.deny(req.requestId, "L'utilisateur a refusé cette action.")
    }

    // ---------- Diff (FR-30..32) ----------

    private fun showDiff(req: PermissionRequest) {
        val path = filePathOf(req.input) ?: return
        val orig = runCatching { Files.readString(Path.of(path)) }.getOrDefault("")
        val prop = proposedText(req, orig) ?: return
        proposed[req.requestId] = prop
        val ft = FileTypeManager.getInstance().getFileTypeByFileName(Path.of(path).fileName.toString())
        val doc = editedDocs.getOrPut(req.requestId) { EditorFactory.getInstance().createDocument(prop) }
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(
            "Claude : $path (la partie droite est modifiable)",
            factory.create(project, orig, ft), factory.create(project, doc, ft),
            "Actuel", "Proposé par Claude",
        )
        DiffManager.getInstance().showDiff(project, request)
    }

    private fun proposedText(req: PermissionRequest, orig: String): String? {
        val i = req.input
        return when (req.tool) {
            "Write" -> i["content"]?.asString
            "Edit" -> applyEdit(orig, i)
            "MultiEdit" -> i["edits"]?.asJsonArray?.fold(orig) { acc, e -> applyEdit(acc, e.asJsonObject) }
            else -> null
        }
    }

    private fun applyEdit(text: String, e: JsonObject): String {
        val old = e["old_string"]?.asString ?: return text
        val new = e["new_string"]?.asString ?: ""
        return if (e["replace_all"]?.asBoolean == true) text.replace(old, new) else text.replaceFirst(old, new)
    }

    private fun applyText(path: String, text: String) {
        ApplicationManager.getApplication().invokeAndWait {
            WriteCommandAction.runWriteCommandAction(project) {
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
                if (vf != null) {
                    FileDocumentManager.getInstance().getDocument(vf)?.let { it.setText(text); FileDocumentManager.getInstance().saveDocument(it) }
                } else {
                    val p = Path.of(path); Files.createDirectories(p.parent); Files.writeString(p, text)
                    LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
                }
            }
        }
    }

    /** FR-34 : les fichiers modifiés par Claude sont rechargés dans l'éditeur. */
    private val dirtyPaths = LinkedHashSet<String>()
    private var dirtyAll = false
    private val refreshTask = Runnable { refreshFiles() }

    /**
     * Regroupe les rafraîchissements : une rafale d'outils (Bash, Edit…) ne déclenche qu'un seul passage.
     * Édition d'un fichier connu : seul ce fichier est rechargé ; Bash et le reste : tout le projet.
     */
    private fun scheduleRefresh(e: Entry) {
        val path = if (e.toolName in EDIT_TOOLS) e.input?.let { filePathOf(it) } else null
        if (path != null) dirtyPaths.add(path) else dirtyAll = true
        alarm.cancelRequest(refreshTask)
        alarm.addRequest(refreshTask, 700)
    }

    private fun refreshFiles() {
        val all = dirtyAll
        val paths = dirtyPaths.toList()
        dirtyAll = false; dirtyPaths.clear()
        if (!all && paths.isEmpty()) return
        val base = project.basePath
        // hors EDT : refreshAndFindFileByPath y est refusé par les IDE récents (exception « write-intent lock »)
        ApplicationManager.getApplication().executeOnPooledThread {
            val fs = LocalFileSystem.getInstance()
            if (all) {
                val root = base?.let { fs.findFileByPath(it) } ?: return@executeOnPooledThread
                VfsUtil.markDirtyAndRefresh(true, true, true, root)
            } else {
                // le fichier peut être nouveau : refreshAndFind le découvre
                val files = paths.mapNotNull { fs.refreshAndFindFileByPath(it) }
                if (files.isNotEmpty()) VfsUtil.markDirtyAndRefresh(true, false, false, *files.toTypedArray())
            }
        }
    }

    // ---------- Contexte ----------

    private fun updateExtras() {
        extrasRow.isVisible = extraFiles.isNotEmpty() || extraImages.isNotEmpty()
        thumbCache.keys.removeIf { k -> extraImages.none { it === k } }
        extrasStrip.removeAll()
        // une vidéo apparaît une seule fois (miniature de sa 1re image, « clip.mp4 ×6 »)
        val groups = extraImages.groupBy { it.first }
        extraFiles.map { it.first }.distinct().filter { it.substringAfterLast('/') !in groups }.forEach { rel ->
            extrasStrip.add(attachmentChip(AllIcons.FileTypes.Any_type, rel.substringAfterLast('/'), rel, null) { extraFiles.removeAll { it.first == rel }; updateExtras() })
        }
        groups.forEach { (name, list) ->
            extrasStrip.add(attachmentChip(thumbnail(list.first()), if (list.size > 1) "$name ×${list.size}" else name, "$name — cliquer pour agrandir",
                { showImagePreview(list.first()) }) {
                extraImages.removeAll { it.first == name }
                extraFiles.removeAll { it.first.substringAfterLast('/') == name }
                updateExtras()
            })
        }
        extrasStrip.revalidate(); extrasStrip.repaint(); extrasRow.revalidate()
        syncSend()
    }

    private fun attachmentChip(icon: Icon?, text: String, tip: String, onClick: (() -> Unit)?, onRemove: () -> Unit): JComponent =
        chip(icon, text, tip, onClick, "Retirer", onRemove)

    /** Pastille : icône, texte (cliquable si [onClick]), croix de retrait. Sert aux pièces jointes et aux indices du haut de la saisie. */
    private fun chip(icon: Icon?, text: String, tip: String, onClick: (() -> Unit)?, removeTip: String, onRemove: () -> Unit): JComponent {
        val hand = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        val label = JBLabel(text, icon, SwingConstants.LEFT).apply {
            toolTipText = tip; iconTextGap = JBUI.scale(5)
            if (onClick != null) {
                cursor = hand
                addMouseListener(object : java.awt.event.MouseAdapter() { override fun mouseClicked(e: java.awt.event.MouseEvent) { onClick() } })
            }
        }
        val remove = JBLabel(AllIcons.Actions.Close).apply {
            toolTipText = removeTip; cursor = hand
            addMouseListener(object : java.awt.event.MouseAdapter() { override fun mouseClicked(e: java.awt.event.MouseEvent) { onRemove() } })
        }
        return JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            isOpaque = false
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(JBColor.border(), 1, true), JBUI.Borders.empty(2, 4))
            add(label, BorderLayout.CENTER); add(remove, BorderLayout.EAST)
        }
    }

    private fun thumbnail(img: Triple<String, String, String>): Icon? =
        thumbCache[img] ?: Images.decode(img.third)?.let { Images.scaledIcon(it, JBUI.scale(56), JBUI.scale(40)) }?.also { thumbCache[img] = it }

    private fun showImagePreview(img: Triple<String, String, String>) {
        val bi = Images.decode(img.third) ?: return
        val label = JBLabel(Images.scaledIcon(bi, JBUI.scale(560), JBUI.scale(420))).apply { border = JBUI.Borders.empty(6) }
        JBPopupFactory.getInstance().createComponentPopupBuilder(label, null)
            .setTitle("${img.first} (${bi.width}×${bi.height})").setRequestFocus(true).setCancelOnClickOutside(true).setMovable(true)
            .createPopup().showInCenterOf(this)
    }

    private fun updateQueue() {
        queueRow.isVisible = queue.isNotEmpty()
        queueLabel.icon = AllIcons.Actions.MoveDown
        queueLabel.text = "<html>En attente : ${esc(queuePreview(queue)).replace("\n", "<br>")}</html>"
        queueLabel.toolTipText = if (queue.size > 1) "Cliquer pour voir et gérer les ${queue.size} messages en attente" else "Cliquer pour voir le message en attente"
        queueRow.revalidate(); queueRow.repaint()
    }

    /** Détail de tous les messages empilés : lecture, ordre, suppression, envoi immédiat en précision. */
    private fun showQueueDetails() {
        if (queue.isEmpty()) return
        val model = CollectionListModel<String>()
        val list = com.intellij.ui.components.JBList(model)
        val detail = JBTextArea(5, 50).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
        var popup: com.intellij.openapi.ui.popup.JBPopup? = null
        fun refresh(select: Int) {
            model.replaceAll(queue.mapIndexed { i, m ->
                "${i + 1}. " + m.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(110) + if (m.lines().size > 1) " …" else ""
            })
            if (queue.isEmpty()) { popup?.cancel(); updateQueue(); return }
            list.selectedIndex = select.coerceIn(0, queue.lastIndex)
            updateQueue()
        }
        list.addListSelectionListener { detail.text = queue.getOrNull(list.selectedIndex).orEmpty(); detail.caretPosition = 0 }
        fun btn(label: String, tip: String, run: (Int) -> Unit) = JButton(label).apply {
            toolTipText = tip
            addActionListener { val i = list.selectedIndex; if (i >= 0) run(i) }
        }
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            add(btn("↑ Monter", "Envoyer plus tôt") { i -> refresh(queue.moveItem(i, i - 1)) })
            add(btn("↓ Descendre", "Envoyer plus tard") { i -> refresh(queue.moveItem(i, i + 1)) })
            add(btn("Supprimer", "Retirer de la file") { i -> queue.removeAt(i); refresh(i) })
            add(btn("Préciser maintenant", "Injecter ce message dans la réponse en cours") { i -> val m = queue.removeAt(i); refresh(i); refine(m) })
        }
        val panel = JPanel(BorderLayout(0, 6)).apply {
            border = JBUI.Borders.empty(8)
            add(JBScrollPane(list).apply { preferredSize = java.awt.Dimension(JBUI.scale(520), JBUI.scale(130)) }, BorderLayout.NORTH)
            add(JBScrollPane(detail), BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                add(buttons, BorderLayout.NORTH)
                add(JBLabel("Les messages en attente sont fusionnés et envoyés à la fin de la réponse.").apply { foreground = UIUtil.getContextHelpForeground() }, BorderLayout.SOUTH)
            }, BorderLayout.SOUTH)
        }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, list)
            .setTitle("Messages en attente").setRequestFocus(true).setResizable(true).setMovable(true).setCancelOnClickOutside(true)
            .createPopup()
        refresh(queue.lastIndex)          // par défaut : le dernier empilé est sélectionné et détaillé
        popup.showInCenterOf(this)
    }

    private fun relPath(vf: com.intellij.openapi.vfs.VirtualFile): String {
        val base = project.basePath
        return if (base != null && vf.path.startsWith(base)) vf.path.removePrefix(base).trimStart('/') else vf.name
    }

    private fun addFiles() {
        FileChooser.chooseFiles(FileChooserDescriptorFactory.createMultipleFilesNoJarsDescriptor(), project, null) { files -> attachVirtualFiles(files) }
    }

    private fun attachVirtualFiles(files: Collection<com.intellij.openapi.vfs.VirtualFile>) {
        run {
            for (vf in files) {
                if (vf.isDirectory) continue
                if (VideoTools.isVideo(vf.name)) { attachVideo(vf.path, relPath(vf), vf.name); continue }
                val ext = vf.extension?.lowercase()
                val media = mapOf("png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp")[ext]
                if (media != null) {
                    extraImages.add(Triple(vf.name, media, Base64.getEncoder().encodeToString(vf.contentsToByteArray())))
                    continue
                }
                if (vf.fileType.isBinary) {
                    Notifier.warn(project, "${vf.name} : fichier binaire non joint (demande à Claude de le lire par son chemin).")
                    continue
                }
                val text = runCatching { VfsUtilCore.loadText(vf) }.getOrNull() ?: continue
                if (text.length > Constants.maxAttachChars) { Notifier.warn(project, "${vf.name} est trop volumineux : non joint."); continue }
                val rel = relPath(vf)
                extraFiles.add(rel to "<file path=\"$rel\">\n$text\n</file>")
            }
            updateExtras()
        }
    }

    /** Vidéo : quelques images extraites par ffmpeg, en arrière-plan (l'API n'accepte pas la vidéo). */
    private fun attachVideo(path: String, rel: String, name: String) {
        com.intellij.openapi.progress.ProgressManager.getInstance().run(object : com.intellij.openapi.progress.Task.Backgroundable(project, "Extraction des images de « $name »…", true) {
            override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                val (text, frames) = VideoTools.attach(path, rel) { i, n -> indicator.fraction = i.toDouble() / n }
                ApplicationManager.getApplication().invokeLater({
                    extraFiles.add(rel to text)
                    frames.forEach { extraImages.add(Triple(name, "image/jpeg", Base64.getEncoder().encodeToString(it))) }
                    if (frames.isEmpty()) Notifier.warn(project, "$name : images non extraites (ffmpeg requis). Le chemin est transmis à Claude.")
                    else Notifier.info(project, "$name : ${frames.size} image(s) extraite(s) et jointes.")
                    updateExtras()
                }, ModalityState.any())
            }
        })
    }

    /** Fichier ouvert, ou sélection s'il y en a une (FR-20). */
    private fun currentFileAttachment(): Pair<String, String>? {
        val ed = FileEditorManager.getInstance(project).selectedTextEditor ?: return null
        val vf = FileDocumentManager.getInstance().getFile(ed.document) ?: return null
        val rel = relPath(vf)
        val sel = ed.selectionModel
        if (sel.hasSelection()) {
            val l1 = ed.document.getLineNumber(sel.selectionStart) + 1
            val l2 = ed.document.getLineNumber(sel.selectionEnd) + 1
            return rel to "<selection path=\"$rel\" lines=\"$l1-$l2\">\n${sel.selectedText}\n</selection>"
        }
        val text = ed.document.text
        if (text.length > Constants.maxAttachChars) { Notifier.warn(project, "${vf.name} est trop volumineux : non joint."); return null }
        return rel to "<file path=\"$rel\">\n$text\n</file>"
    }

    private fun showMcpPopup() { McpDialog(project, cwd).show() }

    private fun fmt(n: Int) = if (n >= 1000) "%.1fk".format(n / 1000.0) else "$n"

    private fun updateUsage() {
        val parts = mutableListOf<String>()
        if (remoteOn) parts.add("📱")
        if (usageIn + usageOut > 0) parts.add("↑${fmt(usageIn)} ↓${fmt(usageOut)}")
        if (costUsd > 0) parts.add("%.2f $".format(costUsd))
        usageLabel.text = parts.joinToString("  ")
    }

    private fun resetUsage() { usageIn = 0; usageOut = 0; costUsd = 0.0; liveCtx = 0; liveOut = 0; updateUsage(); updateRing() }

    // ---------- Collage d'images, mentions @, recherche ----------

    private var pasteCount = 0

    /**
     * Intercepte Ctrl+V / Maj+Inser tant que le champ de saisie a le focus : l'IDE traite ces raccourcis avant le composant
     * (le collage d'une image ne passait ni par paste() ni par le TransferHandler). Journalise la touche et le focus.
     */
    private fun installPasteInterceptor(parent: Disposable) {
        com.intellij.ide.IdeEventQueue.getInstance().addDispatcher({ e ->
            if (e is java.awt.event.KeyEvent && e.id == java.awt.event.KeyEvent.KEY_PRESSED) {
                val ctrlV = e.keyCode == java.awt.event.KeyEvent.VK_V && (e.isControlDown || e.isMetaDown) && !e.isAltDown
                val shiftIns = e.keyCode == java.awt.event.KeyEvent.VK_INSERT && e.isShiftDown
                if (ctrlV || shiftIns) {
                    val owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                    LOG.info("Collage : touche de collage vue, focus = ${owner?.javaClass?.name}, dans le champ = ${owner === input}")
                    if (owner === input && pasteFromClipboard(null, "IdeEventQueue")) { e.consume(); return@addDispatcher true }
                }
            }
            false
        }, parent)
    }

    /**
     * FR-12 : colle une image ou des fichiers copiés comme pièces jointes. Renvoie false si le presse-papiers contient
     * du texte (collage normal) ou rien d'exploitable.
     */
    private fun pasteFromClipboard(t: java.awt.datatransfer.Transferable? = null, via: String = "?"): Boolean {
        val tr = t ?: runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.getContents(null) }.getOrNull() ?: return false
        val fileFlavor = java.awt.datatransfer.DataFlavor.javaFileListFlavor
        val textFlavor = java.awt.datatransfer.DataFlavor.stringFlavor
        LOG.info("Collage ($via) : formats du presse-papiers = ${tr.transferDataFlavors.joinToString { it.mimeType.substringBefore(';') + "/" + it.representationClass.simpleName }}")
        if (tr.isDataFlavorSupported(fileFlavor)) {
            val files = (runCatching { tr.getTransferData(fileFlavor) as? List<*> }.getOrNull() ?: emptyList<Any>())
                .filterIsInstance<java.io.File>()
                .mapNotNull { LocalFileSystem.getInstance().refreshAndFindFileByIoFile(it) }
            if (files.isNotEmpty()) { attachVirtualFiles(files); return true }
        }
        // du texte copié avec une image (tableur, page web) : c'est le texte qu'on veut coller
        if (tr.isDataFlavorSupported(textFlavor) &&
            runCatching { (tr.getTransferData(textFlavor) as? String).orEmpty().isNotBlank() }.getOrDefault(false)) return false
        val png = Images.clipboardPng(tr) ?: return false
        extraImages.add(Triple("image-${++pasteCount}.png", "image/png", Base64.getEncoder().encodeToString(png)))
        updateExtras()
        return true
    }

    private var projectFiles: List<String> = emptyList()
    private var mentionPopup: com.intellij.openapi.ui.popup.JBPopup? = null

    /** Recherche floue débouncée et hors EDT : jusqu'à 50 000 chemins à parcourir à chaque frappe. */
    private val searchAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, parent)

    private var filesLoadedAt = 0L
    @Volatile private var filesLoading = false

    private fun loadProjectFiles() {
        if (filesLoading) return
        filesLoading = true
        com.intellij.openapi.application.ReadAction.nonBlocking<List<String>> {
            val out = ArrayList<String>()
            val base = project.basePath ?: return@nonBlocking out
            // sous-modules inclus : le contenu du projet couvre tous les modules et dossiers de contenu
            // ignorés : dossiers cachés (.idea, .git…), fichiers ignorés par l'IDE ou le VCS (build, node_modules…)
            val types = com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
            val vcs = com.intellij.openapi.vcs.changes.ChangeListManager.getInstance(project)
            val filter = com.intellij.openapi.vfs.VirtualFileFilter { vf ->
                !(vf.name.startsWith(".") && vf.path != base) && !types.isFileIgnored(vf) && !vcs.isIgnoredFile(vf)
            }
            com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).iterateContent({ vf ->
                if (!vf.isDirectory && out.size < 50_000) out.add(vf.path.removePrefix(base).trimStart('/'))
                true
            }, filter)
            out
        }.finishOnUiThread(ModalityState.any()) {
            projectFiles = it; filesLoadedAt = System.currentTimeMillis(); filesLoading = false
            mentionChanged() // une saisie « @ » faite pendant le chargement obtient enfin ses résultats
        }.submit(com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService())
    }

    /** Fichiers ouverts puis récemment ouverts, en chemins relatifs au projet et présents dans la liste du projet. */
    private fun recentFiles(): List<String> {
        val base = project.basePath ?: return emptyList()
        val known = projectFiles.toHashSet()
        val fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
        val history = com.intellij.openapi.fileEditor.impl.EditorHistoryManager.getInstance(project).fileList.reversed()
        return (fem.selectedFiles.toList() + fem.openFiles.toList() + history)
            .map { it.path.removePrefix(base).trimStart('/') }
            .filter { it in known }.distinct().take(15)
    }

    private fun mentionChanged() {
        SwingUtilities.invokeLater {
            val arg = SlashToken.activeArg(input.text, input.caretPosition)
            val argOptions = arg?.let { SlashArgs.suggest(slashArgs()[it.command.lowercase()], it.index, it.query) }.orEmpty()
            if (arg != null && argOptions.isNotEmpty()) { searchAlarm.cancelAllRequests(); showSlashArgPopup(arg, argOptions); return@invokeLater }
            val slash = SlashToken.activeQuery(input.text, input.caretPosition)
            if (slash != null) { searchAlarm.cancelAllRequests(); showSlashPopup(slash); return@invokeLater }
            val tok = Mentions.activeToken(input.text, input.caretPosition)
            if (tok == null) { searchAlarm.cancelAllRequests(); mentionPopup?.cancel(); mentionPopup = null; return@invokeLater }
            // liste préchargée à l'ouverture ; rafraîchie en tâche de fond si elle date (fichiers créés depuis)
            if (projectFiles.isEmpty() || System.currentTimeMillis() - filesLoadedAt > 60_000) loadProjectFiles()
            val (start, query) = tok
            fun show(hits: List<String>) {
                mentionPopup?.cancel()
                if (hits.isEmpty()) return
                showCompletion(hits.map { CompletionRow(it) }) { path ->
                    val t = input.text
                    val end = input.caretPosition.coerceAtMost(t.length)
                    input.text = t.substring(0, start) + "@" + path + " " + t.substring(end)
                    input.caretPosition = (start + path.length + 2).coerceAtMost(input.document.length)
                }
            }
            searchAlarm.cancelAllRequests()
            // sans requête : fichiers ouverts puis récents (plus utile qu'un ordre alphabétique arbitraire), immédiat
            if (query.isEmpty()) { show(recentFiles().ifEmpty { Fuzzy.search("", projectFiles, 15) }); return@invokeLater }
            val files = projectFiles
            searchAlarm.addRequest({
                val hits = Fuzzy.search(query, files, 15)
                ApplicationManager.getApplication().invokeLater({
                    // la saisie a pu changer pendant la recherche : résultat périmé, on l'ignore
                    if (Mentions.activeToken(input.text, input.caretPosition) == tok) show(hits)
                }, ModalityState.any())
            }, 100)
        }
    }

    /** Ligne du popup de complétion : en-tête de groupe (non sélectionnable) ou choix. */
    private class CompletionRow(val text: String, val header: Boolean = false, val value: String = text)

    private var completionList: com.intellij.ui.components.JBList<CompletionRow>? = null
    private var completionChoose: ((String) -> Unit)? = null

    /** Popup flottant au niveau du curseur ; le focus reste dans le champ, ↑/↓/Entrée/Tab/Échap sont relayés (voir [completionKey]). */
    private fun showCompletion(rows: List<CompletionRow>, onChoose: (String) -> Unit) {
        if (rows.none { !it.header }) return
        val list = com.intellij.ui.components.JBList(rows).apply {
            selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
            selectedIndex = rows.indexOfFirst { !it.header }
            visibleRowCount = rows.size.coerceAtMost(10)
            cellRenderer = object : javax.swing.DefaultListCellRenderer() {
                override fun getListCellRendererComponent(l: javax.swing.JList<*>?, v: Any?, i: Int, sel: Boolean, foc: Boolean): java.awt.Component {
                    val row = v as CompletionRow
                    val c = super.getListCellRendererComponent(l, row.text, i, sel && !row.header, false) as javax.swing.JLabel
                    if (row.header) {
                        c.font = c.font.deriveFont(java.awt.Font.BOLD, c.font.size2D - 1f)
                        c.foreground = UIUtil.getContextHelpForeground()
                        c.border = JBUI.Borders.empty(4, 6, 1, 6)
                    } else c.border = JBUI.Borders.empty(1, 14, 1, 6)
                    return c
                }
            }
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) {
                    val i = locationToIndex(e.point)
                    if (i >= 0 && !rows[i].header) { selectedIndex = i; completionKey("accept") }
                }
            })
        }
        completionList = list
        completionChoose = onChoose
        val pane = JBScrollPane(list).apply { border = JBUI.Borders.empty() }
        val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(pane, null)
            .setRequestFocus(false).setFocusable(false).setResizable(false).setMovable(false)
            .setCancelOnClickOutside(true)
            .createPopup()
        mentionPopup = popup
        val r = runCatching { input.modelToView2D(input.caretPosition) }.getOrNull()
        val x = r?.x?.toInt() ?: 0
        val top = r?.y?.toInt() ?: 0
        val h = r?.height?.toInt() ?: input.height
        val size = pane.preferredSize
        val belowScreenY = input.locationOnScreen.y + top + h + size.height
        val screenBottom = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds.let { it.y + it.height }
        val y = if (belowScreenY > screenBottom) top - size.height - 2 else top + h + 2
        popup.show(com.intellij.ui.awt.RelativePoint(input, java.awt.Point(x, y)))
    }

    /** Relaie une touche au popup de complétion ; renvoie false s'il n'est pas affiché. */
    private fun completionKey(action: String): Boolean {
        val list = completionList
        val popup = mentionPopup
        if (list == null || popup == null || popup.isDisposed || !popup.isVisible) return false
        val n = list.model.size
        fun step(d: Int) {
            var i = list.selectedIndex
            for (k in 0 until n) {
                i = (i + d + n) % n
                if (!list.model.getElementAt(i).header) { list.selectedIndex = i; break }
            }
            // en remontant sur le premier choix, l'en-tête de son groupe reste visible
            list.ensureIndexIsVisible(if (i > 0 && list.model.getElementAt(i - 1).header) i - 1 else i)
        }
        when (action) {
            "up" -> step(-1)
            "down" -> step(1)
            "accept" -> {
                val item = list.selectedValue?.takeIf { !it.header }
                val choose = completionChoose
                popup.cancel(); mentionPopup = null
                if (item != null) choose?.invoke(item.value)
            }
            "close" -> { popup.cancel(); mentionPopup = null }
        }
        return true
    }

    /** Arguments proposés après `/commande ` : table commune, plus les modèles et efforts réellement disponibles. */
    private fun slashArgs(): Map<String, List<Map<String, String>>> {
        val cli = ModelCatalog.all()
        val models = if (cli.isNotEmpty()) cli.associate { it.alias.ifEmpty { it.id } to it.name } else Constants.fallbackModels.associate { it.second to it.third }
        val mcp = SlashCatalog.ARGS["mcp"].orEmpty() + listOf(mcpNames())
        return SlashCatalog.ARGS + mapOf("mcp" to mcp, "model" to listOf(models), "effort" to listOf(effortChoices(selectedModel).associateWith { "" }))
    }

    private var mcpCache: Triple<Long, String, Map<String, String>>? = null

    /** Serveurs MCP configurés (utilisateur, projet, local) pour `/mcp reconnect|enable|disable` ; relus au plus toutes les 5 s. */
    private fun mcpNames(): Map<String, String> {
        mcpCache?.takeIf { it.second == cwd && System.currentTimeMillis() - it.first < 5000 }?.let { return it.third }
        // un nom avec espace ne peut pas être saisi comme argument : on ne le propose pas
        val names = runCatching { McpServers.readConfigs(cwd) }.getOrDefault(emptyList())
            .filter { Regex("""\S+""").matches(it.name) }.distinctBy { it.name }.associate { it.name to it.scope.title }
        mcpCache = Triple(System.currentTimeMillis(), cwd, names)
        return names
    }

    private fun showSlashArgPopup(arg: SlashToken.Arg, options: List<Pair<String, String>>) {
        mentionPopup?.cancel(); mentionPopup = null
        // valeur déjà saisie en entier : inutile de la reproposer (Entrée doit envoyer, pas compléter)
        if (options.singleOrNull()?.first.equals(arg.query, ignoreCase = true)) return
        val rows = options.map { (v, d) -> CompletionRow(if (d.isBlank()) v else "$v — ${d.take(70)}", value = v) }
        showCompletion(rows) { value ->
            val t = input.text
            val end = input.caretPosition.coerceAtMost(t.length)
            input.text = t.substring(0, arg.start) + value + " " + t.substring(end)
            input.caretPosition = (arg.start + value.length + 1).coerceAtMost(input.document.length)
        }
    }

    private fun showSlashPopup(query: String) {
        mentionPopup?.cancel(); mentionPopup = null
        val groups = SlashCatalog.group(query, SlashCatalog.build(cliCommands))
        // commande déjà saisie en entier : inutile de la reproposer
        val only = groups.singleOrNull()?.second?.singleOrNull()
        if (groups.isEmpty() || only?.name.equals(query, ignoreCase = true)) return
        val rows = groups.flatMap { (cat, l) ->
            listOf(CompletionRow(cat, header = true)) +
                l.map { CompletionRow("/${it.name}" + if (it.description.isBlank()) "" else " — ${it.description.take(70)}", value = "/${it.name}") }
        }
        showCompletion(rows) { cmd ->
            val end = input.caretPosition.coerceAtMost(input.document.length)
            input.text = "$cmd " + input.text.substring(end)
            input.caretPosition = (cmd.length + 1).coerceAtMost(input.document.length)
        }
    }

    /** Joint les fichiers mentionnés par `@chemin` qui existent dans le projet (FR-13). */
    private fun mentionAttachments(text: String, projectOnly: Boolean = false): List<Pair<String, String>> =
        Mentions.find(text).mapNotNull { rel ->
            val abs = Mentions.resolve(rel, cwd, projectOnly) ?: return@mapNotNull null
            val vf = LocalFileSystem.getInstance().findFileByPath(abs) ?: return@mapNotNull null
            if (vf.isDirectory || vf.fileType.isBinary) return@mapNotNull null
            val t = runCatching { VfsUtilCore.loadText(vf) }.getOrNull()?.takeIf { it.length <= Constants.maxAttachChars } ?: return@mapNotNull null
            rel to "<file path=\"$rel\">\n$t\n</file>"
        }

    private fun searchInChat() {
        searchBar.isVisible = true
        searchBar.revalidate()
        val sel = view.selectedText?.trim()?.takeIf { it.isNotEmpty() && '\n' !in it }
        if (sel != null) searchField.text = sel
        searchField.textEditor.requestFocusInWindow()
        searchField.textEditor.selectAll()
    }

    private fun closeSearch() {
        searchBar.isVisible = false
        searchField.text = ""
        searchQuery = ""; searchTotal = 0; searchIndex = 0
        searchCount.text = ""
        render()
        input.requestFocusInWindow()
    }

    private fun gotoMatch(delta: Int) {
        if (searchTotal == 0) return
        searchIndex = Math.floorMod(searchIndex + delta, searchTotal)
        render()
        revealMatch()
    }

    /** Fait défiler jusqu'à l'occurrence courante (position cherchée dans le texte affiché). */
    private fun revealMatch() {
        if (searchQuery.isEmpty() || searchTotal == 0) return
        val text = view.document.getText(0, view.document.length)
        var idx = -1
        for (i in 0..searchIndex) {
            idx = text.indexOf(searchQuery, idx + 1, ignoreCase = !searchMatchCase)
            if (idx < 0) return
        }
        SwingUtilities.invokeLater {
            view.modelToView2D(idx)?.let { r ->
                val b = r.bounds
                b.grow(0, scroll.viewport.height / 3)
                view.scrollRectToVisible(b)
            }
        }
    }

    // ---------- Fichiers cliquables (FR-22) ----------

    private fun openFile(spec: String) {
        val m = Regex("""^(.*?)(?::(\d+))?$""").find(spec) ?: return
        val path = m.groupValues[1]
        val line = m.groupValues[2].toIntOrNull()?.minus(1) ?: 0
        val abs = if (path.startsWith("/")) path else "$cwd/$path"
        val fs = LocalFileSystem.getInstance()
        fun go(vf: com.intellij.openapi.vfs.VirtualFile) { OpenFileDescriptor(project, vf, line.coerceAtLeast(0), 0).navigate(true) }
        // fichier déjà connu de l'IDE : ouverture directe ; sinon (créé depuis) le rafraîchissement se fait hors EDT,
        // où il est autorisé (sur l'EDT, les IDE récents le refusent : exception « write-intent lock »)
        fs.findFileByPath(abs)?.let { go(it); return }
        ApplicationManager.getApplication().executeOnPooledThread {
            val vf = fs.refreshAndFindFileByPath(abs) ?: return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater({ go(vf) }, ModalityState.any())
        }
    }

    // ---------- Rendu ----------

    private fun scheduleRender() {
        if (renderPending) return
        renderPending = true
        alarm.addRequest({ renderPending = false; render() }, 80)
    }

    private fun render(forceBottom: Boolean = false) {
        val bar = scroll.verticalScrollBar
        val atBottom = forceBottom || bar.value + bar.visibleAmount >= bar.maximum - 40
        val oldValue = bar.value
        (transcriptCards.layout as java.awt.CardLayout).show(transcriptCards, if (session.entries.isEmpty()) "welcome" else "chat")
        titleLabel.text = customTitle ?: session.title
        updateSticky()
        content?.displayName = tabTitle()
        syncSend()
        view.background = UIUtil.getEditorPaneBackground()
        val built = renderer.build(session.entries, TranscriptRenderer.Options(showThinking, showTools, activeModel, streaming), theme())
        codeTexts = built.codeTexts
        searchTotal = Highlight.countInHtml(built.html, searchQuery, searchMatchCase)
        if (searchIndex >= searchTotal) searchIndex = 0
        searchCount.text = if (searchQuery.isEmpty()) "" else if (searchTotal == 0) "Aucun résultat" else "${searchIndex + 1} / $searchTotal"
        searchField.textEditor.putClientProperty("JComponent.outline", if (searchQuery.isNotEmpty() && searchTotal == 0) "error" else null)
        val html = Highlight.apply(built.html, searchQuery, current = searchIndex, matchCase = searchMatchCase)
        if (html != lastHtml) { view.text = html; lastHtml = html }
        // FR-08 : ne pas faire sauter le défilement si l'utilisateur est remonté.
        SwingUtilities.invokeLater { bar.value = if (atBottom) bar.maximum else oldValue; updateToBottomPill(); updateStickyVisibility() }
    }

    /** Épingle le dernier message de l'utilisateur, ou le précédent si le dernier ne fait que demander de reprendre. */
    private fun updateSticky() {
        // les précisions envoyées en cours de réponse (note) complètent un message, elles ne le remplacent pas
        val choice = StickyPrompt.pick(session.entries.filter { it.kind == Kind.USER && it.note == null }.map { it.text })
        if (choice == stickyChoice) return
        if (choice?.prompt != stickyChoice?.prompt) stickyOpen = false     // nouveau message : on revient à la ligne discrète
        stickyChoice = choice
        applySticky()
    }

    /**
     * Le message épinglé ne sert à rien tant qu'on le voit dans la conversation : la barre n'apparaît que lorsqu'il est
     * (au moins en partie) hors de la zone visible. Ancre `userN` posée par le rendu sur chaque message de l'utilisateur.
     */
    private fun updateStickyVisibility() {
        val c = stickyChoice ?: return        // rien d'épinglé (ou pas encore initialisé) : applySticky masque la barre
        val show = !isStickyMessageShown(c)
        if (stickyBar.isVisible != show) { stickyBar.isVisible = show; stickyBar.revalidate() }
    }

    private fun isStickyMessageShown(c: StickyPrompt.Choice): Boolean {
        if (session.entries.isEmpty()) return false
        val users = session.entries.filter { it.kind == Kind.USER }
        val n = users.indexOfLast { it.note == null && it.text == c.prompt }
        if (n < 0) return false
        val el = (view.document as? javax.swing.text.html.HTMLDocument)?.getElement("user$n") ?: return false
        return runCatching {
            val top = view.modelToView2D(el.startOffset)?.y ?: return false
            val bottom = view.modelToView2D(maxOf(el.startOffset, el.endOffset - 1))?.let { it.y + it.height } ?: return false
            val vp = scroll.viewport.viewRect
            bottom > vp.y && top < vp.y + vp.height
        }.getOrDefault(false)
    }

    private fun applySticky() {
        val c = stickyChoice
        if (c == null) { stickyBar.isVisible = false; return }
        updateStickyVisibility()
        stickyLabel.icon = if (stickyOpen) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
        stickyLabel.text = if (c.resumedWith != null) "↻ Votre message (reprise demandée)" else "Votre message"
        // replié : un aperçu des premières lignes, mise en page (retours à la ligne) conservée ; déplié : le message entier
        val full = c.prompt.trim() + (c.resumedWith?.let { "\n\n↻ Dernier message : ${it.trim()}" } ?: "")
        val allLines = full.lines()
        val text = if (stickyOpen || allLines.size <= STICKY_PREVIEW_LINES) full
        else allLines.take(STICKY_PREVIEW_LINES).joinToString("\n") + " …"
        stickyScroll.isVisible = true
        stickyText.text = text; stickyText.caretPosition = 0
        // hauteur selon la longueur (lignes estimées), plafonnée : au-delà, ascenseur
        val cap = if (stickyOpen) 9 else STICKY_PREVIEW_LINES
        val lines = text.lines().sumOf { 1 + it.length / 80 }.coerceIn(1, cap)
        stickyScroll.preferredSize = java.awt.Dimension(0, lines * stickyText.getFontMetrics(stickyText.font).height + JBUI.scale(8))
        stickyBar.revalidate(); stickyBar.repaint()
    }

    private fun tabTitle(): String =
        (customTitle ?: session.title).take(24) + (if (current != null) " ❗" else if (streaming) " ⏳" else "")

    private fun renameTab() {
        val t = Messages.showInputDialog(project, "Nom de l'onglet :", "Renommer", null, customTitle ?: session.title, null)?.trim() ?: return
        if (t.isEmpty()) return
        customTitle = t
        session.id?.let { runCatching { SessionStore.rename(it, t) } }
        // le processus de la conversation (s'il tourne) écrit aussi le titre : `claude --resume` affichera le même nom
        (turn ?: idleTurn)?.let { live -> ApplicationManager.getApplication().executeOnPooledThread { live.renameSession(t) } }
        render()
    }

    private fun esc(s: String) = StringUtil.escapeXmlEntities(s)

    private fun theme(): TranscriptRenderer.Theme {
        val font = UIUtil.getLabelFont()
        return TranscriptRenderer.Theme(
            font.family, font.size, EditorColorsManager.getInstance().globalScheme.editorFontName,
            UIUtil.getLabelForeground(), JBUI.CurrentTheme.Link.Foreground.ENABLED,
            USER_BG, JBColor(Color(0xF3F3F3), Color(0x2B2D30)),
            USER_ACCENT, ACCENT,
        )
    }

    companion object {
        private const val STICKY_PREVIEW_LINES = 3
        /** Couleurs des messages de l'utilisateur : la conversation et le message épinglé en haut doivent rester identiques. */
        val USER_BG = JBColor(Color(0xE8F0FE), Color(0x2D3748))
        val USER_ACCENT = JBColor(Color(0x2F6FDE), Color(0x6EA8FE))

        const val DEFAULT_PLACEHOLDER = "@ pour les fichiers, / pour les commandes, Entrée pour envoyer, Maj+Entrée pour une nouvelle ligne"
        val MAX_RESUMES = Constants.maxAutoResumes
        private val LOG = com.intellij.openapi.diagnostic.Logger.getInstance(ChatPanel::class.java)
        /** Dossiers générés ou internes : jamais parcourus pour retrouver les changements d'une commande. */
        /** Lignes ajoutées / retirées. */
        val ADDED = JBColor(Color(0x2E7D32), Color(0x6AAB73))
        val REMOVED = JBColor(Color(0xC62828), Color(0xE57373))
        val GENERATED_DIRS = Constants.generatedDirs
        val EDIT_TOOLS = setOf("Edit", "Write", "MultiEdit")
        val WRITE_TOOLS = setOf("Edit", "Write", "MultiEdit", "NotebookEdit", "Bash")
    }
}
