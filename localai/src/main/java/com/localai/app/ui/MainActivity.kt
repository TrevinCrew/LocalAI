package com.localai.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.localai.app.R
import com.localai.app.agent.AgentListener
import com.localai.app.agent.AttachmentManager
import com.localai.app.agent.PendingAttachment
import com.localai.app.agent.PhoneFileTools
import com.localai.app.agent.TimelineEntry
import com.localai.app.agent.TimelineRole
import com.localai.app.agent.VibeAgentOrchestrator
import com.localai.app.agent.WorkspaceManager
import com.localai.app.engine.AgentMode
import com.localai.app.engine.LocalAiConfig
import com.localai.app.engine.LocalInferenceEngine
import com.localai.app.engine.LocalModelManager
import com.localai.app.engine.LocalModelSpec
import com.localai.app.engine.LocalSettingsStore
import com.localai.app.engine.ModelTier
import com.localai.app.safety.SystemSafetyGuard
import com.localai.app.server.LocalApiServerService
import com.localai.app.voice.LocalVoiceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var store: LocalSettingsStore
    private lateinit var workspaceManager: WorkspaceManager
    private lateinit var orchestrator: VibeAgentOrchestrator
    private lateinit var voiceController: LocalVoiceController
    private lateinit var timelineAdapter: TimelineAdapter

    // Drawer & Permissions
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var btnOpenPermissions: Button
    private lateinit var cbPermInternet: CheckBox
    private lateinit var cbPermPhoneFiles: CheckBox
    private lateinit var cbPermAttachments: CheckBox
    private lateinit var tvPhoneFilesPermStatus: TextView
    private lateinit var btnGrantPhoneFiles: Button
    private lateinit var btnDrawerOpenBrowser: Button

    // Header & Bottom Nav
    private lateinit var tvHeaderModelPill: TextView
    private lateinit var tvSafetyShield: TextView
    private lateinit var btnHeaderKill: Button
    private lateinit var btnHeaderClear: Button
    private lateinit var tabAgent: View
    private lateinit var tabWorkspace: View
    private lateinit var tabModels: View
    private lateinit var tabEngine: View
    private lateinit var navAgent: Button
    private lateinit var navWorkspace: Button
    private lateinit var navModels: Button
    private lateinit var navEngine: Button

    // Tab 1: Agent
    private lateinit var btnModeVibe: Button
    private lateinit var btnModeVoice: Button
    private lateinit var btnModeChat: Button
    private lateinit var tvAgentStatus: TextView
    private lateinit var tvAccessBadges: TextView
    private lateinit var btnQuickPreview: Button
    private lateinit var rvTimeline: RecyclerView
    private lateinit var hsvAttachments: View
    private lateinit var llAttachments: LinearLayout
    private lateinit var btnAttachPlus: Button
    private lateinit var btnMicTalk: Button
    private lateinit var etAgentPrompt: EditText
    private lateinit var btnSendPrompt: Button

    // Tab 2: Workspace & Built-in Browser
    private lateinit var btnSwitchProject: Button
    private lateinit var btnNewProject: Button
    private lateinit var btnTogglePreview: Button
    private lateinit var paneCodeEditor: View
    private lateinit var paneWebPreview: View
    private lateinit var llWorkspaceFiles: LinearLayout
    private lateinit var tvActiveFilePath: TextView
    private lateinit var btnExportWorkspaceFile: Button
    private lateinit var btnShareWorkspaceFile: Button
    private lateinit var btnSaveFile: Button
    private lateinit var etCodeEditor: EditText
    private lateinit var btnBrowserBack: Button
    private lateinit var etBrowserUrl: EditText
    private lateinit var btnBrowserGo: Button
    private lateinit var btnBrowserExternal: Button
    private lateinit var wvPreviewHost: FrameLayout
    private var wvLivePreview: WebView? = null
    private lateinit var tvPreviewConsole: TextView

    // Tab 3: Models
    private lateinit var tvRamTelemetry: TextView
    private lateinit var tvActiveModelSummary: TextView
    private lateinit var btnImportGguf: Button
    private lateinit var btnCustomUrl: Button
    private lateinit var btnUnloadModel: Button
    private lateinit var btnViewEngineLogs: Button
    private lateinit var cardDownloadProgress: View
    private lateinit var tvDownloadTitle: TextView
    private lateinit var btnCancelDownload: Button
    private lateinit var pbModelDownload: ProgressBar
    private lateinit var tvDownloadDetails: TextView
    private lateinit var llModelCatalog: LinearLayout

    // Tab 4: Engine & Server
    private lateinit var btnPickCtx: Button
    private lateinit var btnPickKv: Button
    private lateinit var btnPickThreads: Button
    private lateinit var btnPickTemp: Button
    private lateinit var cbEnableThinking: CheckBox
    private lateinit var btnApplyReloadEngine: Button
    private lateinit var cbAutoSpeak: CheckBox
    private lateinit var cbHandsFreeLoop: CheckBox
    private lateinit var etSystemPrompt: EditText
    private lateinit var btnResetPrompt: Button
    private lateinit var btnSavePrompt: Button
    private lateinit var btnToggleServer: Button
    private lateinit var tvServerStatus: TextView
    private lateinit var etLocalKey: EditText
    private lateinit var btnCopyKey: Button
    private lateinit var btnRegenKey: Button

    private var activeTabIndex: Int = 0
    private var isPreviewVisible: Boolean = false
    private var activeEditorFile: String = ""
    private var activeAgentJob: Job? = null
    private var downloadJob: Job? = null
    private val pendingAttachments = mutableListOf<PendingAttachment>()

    @Volatile
    private var downloadCancelled: Boolean = false
    private var activeDownloadId: String? = null
    private var lastStreamUiUpdate: Long = 0L
    private var suppressDrawerCheckEvents: Boolean = false

    private val pickGgufLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val name = queryDisplayName(uri) ?: "imported_model.gguf"
        Toast.makeText(this, "Importing $name...", Toast.LENGTH_SHORT).show()
        uiScope.launch(Dispatchers.IO) {
            try {
                val imported = LocalModelManager.importFromUri(this@MainActivity, uri, name)
                val cfg = store.load().copy(modelPath = imported.absolutePath)
                store.save(cfg)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Imported ${imported.name}!", Toast.LENGTH_LONG).show()
                    refreshAllUi()
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Import failed: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val pickAttachmentsLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        val cfg = store.load()
        Toast.makeText(this, "Attaching ${uris.size} item(s)...", Toast.LENGTH_SHORT).show()
        uiScope.launch(Dispatchers.IO) {
            val added = mutableListOf<PendingAttachment>()
            val errors = mutableListOf<String>()
            for (uri in uris) {
                runCatching {
                    AttachmentManager.stageAttachment(
                        context = this@MainActivity,
                        workspaceManager = workspaceManager,
                        workspaceName = cfg.activeWorkspace,
                        uri = uri
                    )
                }.onSuccess { added.add(it) }
                    .onFailure { errors.add(it.message ?: "Failed to attach") }
            }
            withContext(Dispatchers.Main) {
                pendingAttachments.addAll(added)
                renderAttachmentChips()
                if (activeTabIndex == 1) refreshWorkspaceTab()
                if (errors.isNotEmpty()) {
                    Toast.makeText(this@MainActivity, errors.first(), Toast.LENGTH_LONG).show()
                } else if (added.isNotEmpty()) {
                    val imgCount = added.count { it.isImage }
                    val msg = if (imgCount > 0 && !LocalInferenceEngine.isVisionLoaded()) {
                        "Attached ${added.size} item(s). Note: load Qwen3.5 4B + Vision in Models to inspect pictures visually!"
                    } else {
                        "Attached ${added.size} item(s)!"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissionsDrawer()
        if (granted) {
            Toast.makeText(this, "Phone file access granted!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Permission denied — outputs can still save to Downloads/LocalAI.", Toast.LENGTH_LONG).show()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceController.startListening()
        } else {
            Toast.makeText(this, "Microphone permission is needed for Voice Talk.", Toast.LENGTH_LONG).show()
        }
    }

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = LocalSettingsStore(this)
        workspaceManager = WorkspaceManager(this)
        orchestrator = VibeAgentOrchestrator(applicationContext, workspaceManager)

        bindViews()
        setupTimeline()
        setupVoiceController()
        wireFailSafeHooks()
        loadInitialState()
        wireListeners()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAllUi()
    }

    override fun onDestroy() {
        LocalInferenceEngine.setFailSafeListener(null)
        voiceController.release()
        runCatching {
            wvLivePreview?.stopLoading()
            wvLivePreview?.destroy()
            wvLivePreview = null
        }
        if (!LocalApiServerService.isRunning && LocalInferenceEngine.isModelLoaded()) {
            LocalInferenceEngine.emergencyKillSync(
                this,
                "App closed — unloaded model cleanly to free RAM.",
                recordBanner = false
            )
        }
        uiScope.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        drawerLayout = findViewById(R.id.drawerLayout)
        btnOpenPermissions = findViewById(R.id.btnOpenPermissions)
        cbPermInternet = findViewById(R.id.cbPermInternet)
        cbPermPhoneFiles = findViewById(R.id.cbPermPhoneFiles)
        cbPermAttachments = findViewById(R.id.cbPermAttachments)
        tvPhoneFilesPermStatus = findViewById(R.id.tvPhoneFilesPermStatus)
        btnGrantPhoneFiles = findViewById(R.id.btnGrantPhoneFiles)
        btnDrawerOpenBrowser = findViewById(R.id.btnDrawerOpenBrowser)

        tvHeaderModelPill = findViewById(R.id.tvHeaderModelPill)
        tvSafetyShield = findViewById(R.id.tvSafetyShield)
        btnHeaderKill = findViewById(R.id.btnHeaderKill)
        btnHeaderClear = findViewById(R.id.btnHeaderClear)
        tabAgent = findViewById(R.id.tabAgent)
        tabWorkspace = findViewById(R.id.tabWorkspace)
        tabModels = findViewById(R.id.tabModels)
        tabEngine = findViewById(R.id.tabEngine)
        navAgent = findViewById(R.id.navAgent)
        navWorkspace = findViewById(R.id.navWorkspace)
        navModels = findViewById(R.id.navModels)
        navEngine = findViewById(R.id.navEngine)

        btnModeVibe = findViewById(R.id.btnModeVibe)
        btnModeVoice = findViewById(R.id.btnModeVoice)
        btnModeChat = findViewById(R.id.btnModeChat)
        tvAgentStatus = findViewById(R.id.tvAgentStatus)
        tvAccessBadges = findViewById(R.id.tvAccessBadges)
        btnQuickPreview = findViewById(R.id.btnQuickPreview)
        rvTimeline = findViewById(R.id.rvTimeline)
        hsvAttachments = findViewById(R.id.hsvAttachments)
        llAttachments = findViewById(R.id.llAttachments)
        btnAttachPlus = findViewById(R.id.btnAttachPlus)
        btnMicTalk = findViewById(R.id.btnMicTalk)
        etAgentPrompt = findViewById(R.id.etAgentPrompt)
        btnSendPrompt = findViewById(R.id.btnSendPrompt)

        btnSwitchProject = findViewById(R.id.btnSwitchProject)
        btnNewProject = findViewById(R.id.btnNewProject)
        btnTogglePreview = findViewById(R.id.btnTogglePreview)
        paneCodeEditor = findViewById(R.id.paneCodeEditor)
        paneWebPreview = findViewById(R.id.paneWebPreview)
        llWorkspaceFiles = findViewById(R.id.llWorkspaceFiles)
        tvActiveFilePath = findViewById(R.id.tvActiveFilePath)
        btnExportWorkspaceFile = findViewById(R.id.btnExportWorkspaceFile)
        btnShareWorkspaceFile = findViewById(R.id.btnShareWorkspaceFile)
        btnSaveFile = findViewById(R.id.btnSaveFile)
        etCodeEditor = findViewById(R.id.etCodeEditor)
        btnBrowserBack = findViewById(R.id.btnBrowserBack)
        etBrowserUrl = findViewById(R.id.etBrowserUrl)
        btnBrowserGo = findViewById(R.id.btnBrowserGo)
        btnBrowserExternal = findViewById(R.id.btnBrowserExternal)
        wvPreviewHost = findViewById(R.id.wvPreviewHost)
        tvPreviewConsole = findViewById(R.id.tvPreviewConsole)

        tvRamTelemetry = findViewById(R.id.tvRamTelemetry)
        tvActiveModelSummary = findViewById(R.id.tvActiveModelSummary)
        btnImportGguf = findViewById(R.id.btnImportGguf)
        btnCustomUrl = findViewById(R.id.btnCustomUrl)
        btnUnloadModel = findViewById(R.id.btnUnloadModel)
        btnViewEngineLogs = findViewById(R.id.btnViewEngineLogs)
        cardDownloadProgress = findViewById(R.id.cardDownloadProgress)
        tvDownloadTitle = findViewById(R.id.tvDownloadTitle)
        btnCancelDownload = findViewById(R.id.btnCancelDownload)
        pbModelDownload = findViewById(R.id.pbModelDownload)
        tvDownloadDetails = findViewById(R.id.tvDownloadDetails)
        llModelCatalog = findViewById(R.id.llModelCatalog)

        btnPickCtx = findViewById(R.id.btnPickCtx)
        btnPickKv = findViewById(R.id.btnPickKv)
        btnPickThreads = findViewById(R.id.btnPickThreads)
        btnPickTemp = findViewById(R.id.btnPickTemp)
        cbEnableThinking = findViewById(R.id.cbEnableThinking)
        btnApplyReloadEngine = findViewById(R.id.btnApplyReloadEngine)
        cbAutoSpeak = findViewById(R.id.cbAutoSpeak)
        cbHandsFreeLoop = findViewById(R.id.cbHandsFreeLoop)
        etSystemPrompt = findViewById(R.id.etSystemPrompt)
        btnResetPrompt = findViewById(R.id.btnResetPrompt)
        btnSavePrompt = findViewById(R.id.btnSavePrompt)
        btnToggleServer = findViewById(R.id.btnToggleServer)
        tvServerStatus = findViewById(R.id.tvServerStatus)
        etLocalKey = findViewById(R.id.etLocalKey)
        btnCopyKey = findViewById(R.id.btnCopyKey)
        btnRegenKey = findViewById(R.id.btnRegenKey)
    }

    private fun wireFailSafeHooks() {
        val unclean = SystemSafetyGuard.consumeUncleanShutdownFlag(this)
        val lastFailSafe = SystemSafetyGuard.consumeLastFailSafeEvent(this)
        if (unclean) {
            store.applySafeDefaults()
            timelineAdapter.submitAppend(
                TimelineEntry(
                    role = TimelineRole.SYSTEM,
                    title = "🛡 Safe Mode Recovery Active",
                    body = "LocalAI detected an unexpected exit during a previous model session. " +
                        "Settings were reset to low-RAM defaults (ctx 4096, KV q4_0, 4 threads). " +
                        "Tip: Try a 3B/4B abliterated model in the Models tab for fast, crash-free replies!",
                    meta = "Crash-Loop Fail-Safe"
                )
            )
        } else if (!lastFailSafe.isNullOrBlank()) {
            timelineAdapter.submitAppend(
                TimelineEntry(
                    role = TimelineRole.SYSTEM,
                    title = "🛡 Previous Fail-Safe Notice",
                    body = lastFailSafe,
                    meta = "Hardware Protection"
                )
            )
        }

        LocalInferenceEngine.setFailSafeListener { reason ->
            runOnUiThread {
                btnSendPrompt.text = "Run"
                btnSendPrompt.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.accent_primary)
                )
                timelineAdapter.submitAppend(
                    TimelineEntry(
                        role = TimelineRole.SYSTEM,
                        title = "🛡 Hardware Fail-Safe Triggered",
                        body = reason,
                        meta = "Phone Protected"
                    )
                )
                rvTimeline.scrollToPosition(timelineAdapter.lastIndex())
                Toast.makeText(this, "🛡 Fail-safe: $reason", Toast.LENGTH_LONG).show()
                refreshAllUi()
            }
        }
    }

    private fun setupTimeline() {
        timelineAdapter = TimelineAdapter(
            onCopy = { text ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("LocalAI Output", text))
                Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            },
            onPreviewApp = {
                openLivePreview()
            },
            onOpenFile = { entry ->
                val path = entry.outputFilePath ?: return@TimelineAdapter
                openFileInWorkspace(File(path))
            },
            onSaveToDownloads = { entry ->
                saveEntryToDownloads(entry)
            },
            onShare = { entry ->
                shareEntry(entry)
            }
        )
        rvTimeline.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = false }
        rvTimeline.adapter = timelineAdapter
        rvTimeline.itemAnimator = null

        timelineAdapter.submitAppend(
            TimelineEntry(
                role = TimelineRole.SYSTEM,
                title = "LocalAI v2.2 • Low-RAM + Internet + Files + Vision",
                body = "• Low-RAM abliterated 3B/4B models added in Models tab (start with Qwen3.5 4B + Vision or Qwen3 4B Instruct!).\n" +
                    "• Fixed blank '(Done)' replies — outputs text, code, files, and reasoning reliably.\n" +
                    "• Tap ☑ Access (top-right) to control Internet/Browser, Phone Files, and Attachments.\n" +
                    "• Tap '+' next to the mic to attach pictures, code, or documents directly to chat.",
                meta = "100% On-Device Engine"
            )
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun getOrCreatePreviewWebView(): WebView {
        wvLivePreview?.let { return it }
        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank() && !url.startsWith("about:")) {
                        runOnUiThread { etBrowserUrl.setText(url) }
                    }
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                    val isLocal = scheme == "file" || scheme == "data" || scheme == "blob" || scheme == "about"
                    if (!isLocal && !store.load().allowInternet) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            ByteArrayInputStream("Blocked: enable 'Allow Internet & Browser' in the Access drawer.".toByteArray())
                        )
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    val line = "[${msg.messageLevel()}] ${msg.message()} (L${msg.lineNumber()})"
                    runOnUiThread {
                        val prev = tvPreviewConsole.text.toString().lines().takeLast(6)
                        tvPreviewConsole.text = (prev + line).joinToString("\n")
                    }
                    return true
                }
            }
        }
        wvPreviewHost.removeAllViews()
        wvPreviewHost.addView(wv)
        wvLivePreview = wv
        return wv
    }

    private fun setupVoiceController() {
        voiceController = LocalVoiceController(
            context = this,
            onListeningChanged = { listening ->
                runOnUiThread {
                    btnMicTalk.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(
                            this,
                            if (listening) R.color.status_danger else R.color.surface_elevated
                        )
                    )
                    if (listening) {
                        tvAgentStatus.text = "🎙 Listening locally... speak now"
                    } else {
                        updateAgentStatusIdle()
                    }
                }
            },
            onPartialText = { partial ->
                runOnUiThread {
                    etAgentPrompt.setText(partial)
                    etAgentPrompt.setSelection(partial.length)
                }
            },
            onFinalSpeech = { spoken ->
                runOnUiThread {
                    etAgentPrompt.setText(spoken)
                    sendPrompt(spoken)
                }
            },
            onVoiceError = { err ->
                runOnUiThread {
                    tvAgentStatus.text = err
                }
            },
            onAllSpeechDone = {
                val cfg = store.load()
                if (cfg.handsFreeLoop || cfg.agentMode == AgentMode.VOICE_TALK) {
                    runOnUiThread {
                        if (activeAgentJob?.isActive != true && activeTabIndex == 0 &&
                            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                            == PackageManager.PERMISSION_GRANTED
                        ) {
                            voiceController.startListening()
                        }
                    }
                }
            }
        )
    }

    private fun loadInitialState() {
        var cfg = store.load()
        if (cfg.modelPath.isBlank() || !File(cfg.modelPath).exists()) {
            val existing = LocalModelManager.listDownloadedModels(this).firstOrNull()
            if (existing != null) {
                cfg = cfg.copy(modelPath = existing.absolutePath)
                store.save(cfg)
            }
        }
        workspaceManager.ensureWorkspace(cfg.activeWorkspace)
        voiceController.setSpeechRate(cfg.voiceRate)

        etLocalKey.setText(cfg.localApiKey)
        etSystemPrompt.setText(cfg.systemPrompt)
        cbEnableThinking.isChecked = cfg.enableThinking
        cbAutoSpeak.isChecked = cfg.autoSpeakReplies
        cbHandsFreeLoop.isChecked = cfg.handsFreeLoop

        refreshPermissionsDrawer()
        switchTab(0)
        refreshAllUi()
    }

    private fun wireListeners() {
        navAgent.setOnClickListener { switchTab(0) }
        navWorkspace.setOnClickListener { switchTab(1) }
        navModels.setOnClickListener { switchTab(2) }
        navEngine.setOnClickListener { switchTab(3) }

        btnOpenPermissions.setOnClickListener {
            refreshPermissionsDrawer()
            drawerLayout.openDrawer(GravityCompat.END)
        }
        tvAccessBadges.setOnClickListener {
            refreshPermissionsDrawer()
            drawerLayout.openDrawer(GravityCompat.END)
        }

        cbPermInternet.setOnCheckedChangeListener { _, isChecked ->
            if (suppressDrawerCheckEvents) return@setOnCheckedChangeListener
            store.save(store.load().copy(allowInternet = isChecked))
            refreshAccessBadges()
        }

        cbPermPhoneFiles.setOnCheckedChangeListener { _, isChecked ->
            if (suppressDrawerCheckEvents) return@setOnCheckedChangeListener
            store.save(store.load().copy(allowPhoneFiles = isChecked))
            refreshAccessBadges()
            if (isChecked && !PhoneFileTools.hasAllFilesAccess(this)) {
                promptForAllFilesAccess()
            }
        }

        cbPermAttachments.setOnCheckedChangeListener { _, isChecked ->
            if (suppressDrawerCheckEvents) return@setOnCheckedChangeListener
            store.save(store.load().copy(allowAttachments = isChecked))
            refreshAccessBadges()
        }

        btnGrantPhoneFiles.setOnClickListener {
            promptForAllFilesAccess()
        }

        btnDrawerOpenBrowser.setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.END)
            if (!store.load().allowInternet) {
                Toast.makeText(this, "Turn on 'Allow Internet & Browser' first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            openBrowserUrl("https://duckduckgo.com")
        }

        btnAttachPlus.setOnClickListener {
            if (!store.load().allowAttachments) {
                Toast.makeText(this, "Enable 'Allow What I Give It' in ☑ Access first.", Toast.LENGTH_LONG).show()
                drawerLayout.openDrawer(GravityCompat.END)
                return@setOnClickListener
            }
            showAttachChooser()
        }

        btnHeaderKill.setOnClickListener {
            voiceController.stopListening()
            voiceController.stopSpeaking()
            orchestrator.stop()
            activeAgentJob?.cancel()
            if (LocalApiServerService.isRunning) {
                LocalApiServerService.stop(this)
            }
            LocalInferenceEngine.emergencyKillSync(
                this,
                "Emergency Free RAM triggered by user.",
                recordBanner = false
            )
            btnSendPrompt.text = "Run"
            btnSendPrompt.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.accent_primary)
            )
            Toast.makeText(this, "🛡 Killed local engine & freed RAM!", Toast.LENGTH_SHORT).show()
            refreshAllUi()
        }

        btnHeaderClear.setOnClickListener {
            voiceController.stopSpeaking()
            orchestrator.stop()
            orchestrator.clearHistory()
            pendingAttachments.clear()
            renderAttachmentChips()
            timelineAdapter.clearAll()
            timelineAdapter.submitAppend(
                TimelineEntry(
                    role = TimelineRole.SYSTEM,
                    title = "Fresh Session Ready",
                    body = "Conversation cleared. Active workspace: ${store.load().activeWorkspace}",
                    meta = "100% On-Device"
                )
            )
        }

        btnModeVibe.setOnClickListener { setAgentMode(AgentMode.VIBE_AGENT) }
        btnModeVoice.setOnClickListener { setAgentMode(AgentMode.VOICE_TALK) }
        btnModeChat.setOnClickListener { setAgentMode(AgentMode.DIRECT_CHAT) }

        btnQuickPreview.setOnClickListener { openLivePreview() }

        btnMicTalk.setOnClickListener {
            if (voiceController.isListening) {
                voiceController.stopListening()
            } else {
                voiceController.stopSpeaking()
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    voiceController.startListening()
                }
            }
        }

        btnSendPrompt.setOnClickListener {
            if (activeAgentJob?.isActive == true) {
                orchestrator.stop()
                voiceController.stopSpeaking()
                activeAgentJob?.cancel()
                btnSendPrompt.text = "Run"
                btnSendPrompt.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.accent_primary)
                )
                tvAgentStatus.text = "Stopped generation."
                return@setOnClickListener
            }
            val text = etAgentPrompt.text?.toString()?.trim().orEmpty()
            if (text.isBlank() && pendingAttachments.isEmpty()) return@setOnClickListener
            sendPrompt(text.ifBlank { "Please inspect the attached file(s) and summarize or help me with them." })
        }

        btnSwitchProject.setOnClickListener { showProjectPicker() }
        btnNewProject.setOnClickListener { showNewProjectDialog() }
        btnTogglePreview.setOnClickListener {
            isPreviewVisible = !isPreviewVisible
            updateWorkspacePaneMode()
        }
        btnSaveFile.setOnClickListener {
            val cfg = store.load()
            if (activeEditorFile.isBlank()) {
                Toast.makeText(this, "No file selected", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runCatching {
                workspaceManager.writeFile(cfg.activeWorkspace, activeEditorFile, etCodeEditor.text.toString())
                Toast.makeText(this, "Saved $activeEditorFile", Toast.LENGTH_SHORT).show()
                refreshWorkspaceTab()
            }.onFailure {
                Toast.makeText(this, "Save failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
        btnExportWorkspaceFile.setOnClickListener {
            val cfg = store.load()
            if (activeEditorFile.isBlank()) {
                Toast.makeText(this, "No file selected", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val f = workspaceManager.resolveExistingFile(cfg.activeWorkspace, activeEditorFile)
            if (f == null) {
                Toast.makeText(this, "Save file first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runCatching {
                val saved = PhoneFileTools.exportToDownloads(this, f.name, f.readBytes())
                Toast.makeText(this, "Saved to $saved", Toast.LENGTH_LONG).show()
            }.onFailure {
                Toast.makeText(this, "Export failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
        btnShareWorkspaceFile.setOnClickListener {
            val cfg = store.load()
            if (activeEditorFile.isBlank()) return@setOnClickListener
            val f = workspaceManager.resolveExistingFile(cfg.activeWorkspace, activeEditorFile) ?: return@setOnClickListener
            shareFile(f)
        }

        btnBrowserBack.setOnClickListener {
            val wv = wvLivePreview
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
            }
        }
        btnBrowserGo.setOnClickListener {
            navigateBrowserFromBar()
        }
        etBrowserUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateBrowserFromBar()
                true
            } else {
                false
            }
        }
        btnBrowserExternal.setOnClickListener {
            val url = etBrowserUrl.text?.toString()?.trim().orEmpty()
            if (url.startsWith("http://") || url.startsWith("https://")) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }.onFailure {
                    Toast.makeText(this, "Could not open external browser.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnImportGguf.setOnClickListener { pickGgufLauncher.launch(arrayOf("*/*")) }
        btnCustomUrl.setOnClickListener { showCustomUrlDialog() }
        btnUnloadModel.setOnClickListener {
            uiScope.launch {
                LocalInferenceEngine.release(this@MainActivity)
                Toast.makeText(this@MainActivity, "Unloaded model & freed RAM", Toast.LENGTH_SHORT).show()
                refreshAllUi()
            }
        }
        btnViewEngineLogs.setOnClickListener {
            val logs = LocalInferenceEngine.getRecentLogs().ifBlank { "(No llama.cpp logs yet)" }
            AlertDialog.Builder(this)
                .setTitle("llama.cpp Engine & Fail-Safe Logs")
                .setMessage(logs)
                .setPositiveButton("Close", null)
                .show()
        }
        btnCancelDownload.setOnClickListener {
            downloadCancelled = true
            downloadJob?.cancel()
            activeDownloadId = null
            cardDownloadProgress.visibility = View.GONE
            Toast.makeText(this, "Download paused (partial file saved — tap Download to resume)", Toast.LENGTH_LONG).show()
            refreshModelsTab()
        }

        btnPickCtx.setOnClickListener {
            val choices = arrayOf("2048 (Ultra-Light RAM)", "3072 (Low RAM)", "4096 (Recommended)", "6144 (High RAM)", "8192 (Max)")
            val values = intArrayOf(2048, 3072, 4096, 6144, 8192)
            AlertDialog.Builder(this)
                .setTitle("Context Window Size")
                .setItems(choices) { _, idx ->
                    store.save(store.load().copy(contextSize = values[idx]))
                    refreshEngineTab()
                }
                .show()
        }

        btnPickKv.setOnClickListener {
            val choices = arrayOf("q4_0 (Lowest RAM — Recommended)", "q8_0 (Balanced)", "f16 (Unquantized KV)")
            val values = arrayOf("q4_0", "q8_0", "f16")
            AlertDialog.Builder(this)
                .setTitle("KV Cache Quantization")
                .setItems(choices) { _, idx ->
                    store.save(store.load().copy(kvCacheType = values[idx]))
                    refreshEngineTab()
                }
                .show()
        }

        btnPickThreads.setOnClickListener {
            val choices = arrayOf("2 Threads (Coolest)", "4 Threads (Recommended Safe)", "6 Threads (Max Performance)")
            val values = intArrayOf(2, 4, 6)
            AlertDialog.Builder(this)
                .setTitle("CPU Inference Threads")
                .setItems(choices) { _, idx ->
                    store.save(store.load().copy(threads = values[idx]))
                    refreshEngineTab()
                }
                .show()
        }

        btnPickTemp.setOnClickListener {
            val choices = arrayOf("0.2 (Deterministic Code)", "0.5 (Focused Agent)", "0.7 (Balanced Default)", "0.9 (Creative)")
            val values = floatArrayOf(0.2f, 0.5f, 0.7f, 0.9f)
            AlertDialog.Builder(this)
                .setTitle("Sampling Temperature")
                .setItems(choices) { _, idx ->
                    store.save(store.load().copy(temperature = values[idx]))
                    refreshEngineTab()
                }
                .show()
        }

        cbEnableThinking.setOnCheckedChangeListener { _, isChecked ->
            store.save(store.load().copy(enableThinking = isChecked))
        }
        cbAutoSpeak.setOnCheckedChangeListener { _, isChecked ->
            store.save(store.load().copy(autoSpeakReplies = isChecked))
        }
        cbHandsFreeLoop.setOnCheckedChangeListener { _, isChecked ->
            store.save(store.load().copy(handsFreeLoop = isChecked, autoSpeakReplies = isChecked || cbAutoSpeak.isChecked))
            if (isChecked) cbAutoSpeak.isChecked = true
        }

        btnApplyReloadEngine.setOnClickListener {
            val cfg = store.load().copy(
                enableThinking = cbEnableThinking.isChecked,
                autoSpeakReplies = cbAutoSpeak.isChecked,
                handsFreeLoop = cbHandsFreeLoop.isChecked,
                systemPrompt = etSystemPrompt.text.toString().trim()
            )
            store.save(cfg)
            loadModelIntoEngine(cfg)
        }

        btnResetPrompt.setOnClickListener {
            etSystemPrompt.setText(LocalAiConfig.DEFAULT_VIBE_SYSTEM_PROMPT)
            store.save(store.load().copy(systemPrompt = LocalAiConfig.DEFAULT_VIBE_SYSTEM_PROMPT))
            Toast.makeText(this, "Reset system prompt to default", Toast.LENGTH_SHORT).show()
        }

        btnSavePrompt.setOnClickListener {
            store.save(store.load().copy(systemPrompt = etSystemPrompt.text.toString().trim()))
            Toast.makeText(this, "Saved system prompt", Toast.LENGTH_SHORT).show()
        }

        btnCopyKey.setOnClickListener {
            val key = etLocalKey.text.toString().trim()
            store.save(store.load().copy(localApiKey = key))
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LocalAI API Key", key))
            Toast.makeText(this, "Copied Local API Key!", Toast.LENGTH_SHORT).show()
        }

        btnRegenKey.setOnClickListener {
            val newKey = store.regenerateKey()
            etLocalKey.setText(newKey)
            Toast.makeText(this, "Generated new Local API Key", Toast.LENGTH_SHORT).show()
        }

        btnToggleServer.setOnClickListener {
            val cfg = store.load().copy(localApiKey = etLocalKey.text.toString().trim())
            store.save(cfg)
            if (LocalApiServerService.isRunning) {
                LocalApiServerService.stop(this)
                btnToggleServer.postDelayed({ refreshEngineTab() }, 300L)
            } else {
                if (cfg.modelPath.isBlank() || !File(cfg.modelPath).exists()) {
                    Toast.makeText(this, "Download a 3B/4B or 7B/8B model in the Models tab first!", Toast.LENGTH_LONG).show()
                    switchTab(2)
                    return@setOnClickListener
                }
                LocalApiServerService.start(this)
                Toast.makeText(this, "LocalAI API Server started on 127.0.0.1:${cfg.serverPort}", Toast.LENGTH_SHORT).show()
                btnToggleServer.postDelayed({ refreshEngineTab() }, 350L)
            }
        }
    }

    private fun showAttachChooser() {
        val options = arrayOf("🖼 Pick Picture / Photo", "📄 Pick File(s) (Code, Text, Docs, etc.)")
        AlertDialog.Builder(this)
            .setTitle("Attach to LocalAI")
            .setItems(options) { _, idx ->
                if (idx == 0) {
                    pickAttachmentsLauncher.launch(arrayOf("image/*"))
                } else {
                    pickAttachmentsLauncher.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    private fun renderAttachmentChips() {
        llAttachments.removeAllViews()
        if (pendingAttachments.isEmpty()) {
            hsvAttachments.visibility = View.GONE
            return
        }
        hsvAttachments.visibility = View.VISIBLE
        val dp = resources.displayMetrics.density
        for (att in pendingAttachments.toList()) {
            val icon = if (att.isImage) "🖼" else "📄"
            val chip = Button(this).apply {
                text = "$icon ${att.displayName.take(20)}  ✕"
                isAllCaps = false
                textSize = 11f
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this@MainActivity, R.color.surface_elevated)
                )
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_purple))
                setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
                setOnClickListener {
                    pendingAttachments.removeAll { it.id == att.id }
                    renderAttachmentChips()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (32 * dp).toInt()
            ).apply { marginEnd = (6 * dp).toInt() }
            llAttachments.addView(chip, lp)
        }
    }

    private fun promptForAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AlertDialog.Builder(this)
                .setTitle("Grant Phone Files Access")
                .setMessage("To let the AI browse and read folders like Download, Documents, and DCIM, allow 'All files access' for LocalAI in Android Settings.")
                .setPositiveButton("Open Settings") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    runCatching { startActivity(intent) }.onFailure {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
                .setNegativeButton("Not Now", null)
                .show()
        } else {
            storagePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun refreshPermissionsDrawer() {
        val cfg = store.load()
        suppressDrawerCheckEvents = true
        cbPermInternet.isChecked = cfg.allowInternet
        cbPermPhoneFiles.isChecked = cfg.allowPhoneFiles
        cbPermAttachments.isChecked = cfg.allowAttachments
        suppressDrawerCheckEvents = false

        val hasAccess = PhoneFileTools.hasAllFilesAccess(this)
        tvPhoneFilesPermStatus.text = if (hasAccess) {
            "Android permission: ✓ Granted"
        } else {
            "Android permission: Not granted (tap below)"
        }
        tvPhoneFilesPermStatus.setTextColor(
            ContextCompat.getColor(this, if (hasAccess) R.color.status_ok else R.color.status_warn)
        )
        btnGrantPhoneFiles.visibility = if (hasAccess) View.GONE else View.VISIBLE
        refreshAccessBadges()
    }

    private fun refreshAccessBadges() {
        val cfg = store.load()
        val net = if (cfg.allowInternet) "🌐 Net ON" else "🌐 Net OFF"
        val files = if (cfg.allowPhoneFiles) "📁 Files ON" else "📁 Files OFF"
        val att = if (cfg.allowAttachments) "📎 Inputs ON" else "📎 Inputs OFF"
        tvAccessBadges.text = "$net • $files • $att  (tap)"
    }

    private fun navigateBrowserFromBar() {
        if (!store.load().allowInternet) {
            Toast.makeText(this, "Enable 'Allow Internet & Browser' in ☑ Access first.", Toast.LENGTH_LONG).show()
            return
        }
        val raw = etBrowserUrl.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) return
        val url = when {
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> raw
            raw.contains('.') && !raw.contains(' ') -> "https://$raw"
            else -> "https://duckduckgo.com/?q=${URLEncoder.encode(raw, "UTF-8")}"
        }
        openBrowserUrl(url)
    }

    private fun openBrowserUrl(url: String) {
        switchTab(1)
        isPreviewVisible = true
        paneCodeEditor.visibility = View.GONE
        paneWebPreview.visibility = View.VISIBLE
        btnTogglePreview.text = "✎ Code"
        etBrowserUrl.setText(url)
        tvPreviewConsole.text = "Loading: $url"
        getOrCreatePreviewWebView().loadUrl(url)
    }

    private fun openFileInWorkspace(file: File) {
        val cfg = store.load()
        val wsRoot = workspaceManager.ensureWorkspace(cfg.activeWorkspace).canonicalFile
        if (file.exists() && file.canonicalFile.path.startsWith(wsRoot.path)) {
            activeEditorFile = file.canonicalFile.relativeTo(wsRoot).path.replace("\\", "/")
            switchTab(1)
            isPreviewVisible = false
            updateWorkspacePaneMode()
            refreshWorkspaceTab()
        } else if (file.exists()) {
            shareFile(file)
        } else {
            Toast.makeText(this, "File not found: ${file.name}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveEntryToDownloads(entry: TimelineEntry) {
        runCatching {
            val filePath = entry.outputFilePath
            if (!filePath.isNullOrBlank()) {
                val f = File(filePath)
                if (f.exists()) {
                    val name = entry.outputFileName ?: f.name
                    val saved = PhoneFileTools.exportToDownloads(this, name, f.readBytes())
                    Toast.makeText(this, "Saved to $saved", Toast.LENGTH_LONG).show()
                    return
                }
            }
            val fileName = "localai-reply-${System.currentTimeMillis()}.txt"
            val saved = PhoneFileTools.exportToDownloads(
                this,
                fileName,
                entry.body.toByteArray(Charsets.UTF_8),
                "text/plain"
            )
            Toast.makeText(this, "Saved reply to $saved", Toast.LENGTH_LONG).show()
        }.onFailure {
            Toast.makeText(this, "Save failed: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareEntry(entry: TimelineEntry) {
        val filePath = entry.outputFilePath
        if (!filePath.isNullOrBlank()) {
            val f = File(filePath)
            if (f.exists()) {
                shareFile(f)
                return
            }
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, entry.body)
        }
        startActivity(Intent.createChooser(intent, "Share LocalAI output"))
    }

    private fun shareFile(file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val mime = PhoneFileTools.guessMimeType(file.name)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share ${file.name}"))
        }.onFailure {
            Toast.makeText(this, "Could not share file: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun switchTab(index: Int) {
        activeTabIndex = index
        tabAgent.visibility = if (index == 0) View.VISIBLE else View.GONE
        tabWorkspace.visibility = if (index == 1) View.VISIBLE else View.GONE
        tabModels.visibility = if (index == 2) View.VISIBLE else View.GONE
        tabEngine.visibility = if (index == 3) View.VISIBLE else View.GONE

        val navButtons = listOf(navAgent, navWorkspace, navModels, navEngine)
        navButtons.forEachIndexed { idx, btn ->
            val selected = idx == index
            btn.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (selected) R.color.accent_primary else R.color.surface_elevated)
            )
            btn.setTextColor(
                ContextCompat.getColor(this, if (selected) R.color.bg_dark else R.color.text_primary)
            )
        }

        when (index) {
            1 -> refreshWorkspaceTab()
            2 -> refreshModelsTab()
            3 -> refreshEngineTab()
        }
    }

    private fun setAgentMode(mode: AgentMode) {
        val prev = store.load()
        val updated = prev.copy(
            agentMode = mode,
            autoSpeakReplies = if (mode == AgentMode.VOICE_TALK) true else prev.autoSpeakReplies
        )
        store.save(updated)
        cbAutoSpeak.isChecked = updated.autoSpeakReplies
        refreshModeButtons(mode)
        updateAgentStatusIdle()
    }

    private fun refreshModeButtons(mode: AgentMode) {
        val map = listOf(
            AgentMode.VIBE_AGENT to btnModeVibe,
            AgentMode.VOICE_TALK to btnModeVoice,
            AgentMode.DIRECT_CHAT to btnModeChat
        )
        for ((m, btn) in map) {
            val active = m == mode
            btn.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (active) R.color.accent_primary else R.color.surface_elevated)
            )
            btn.setTextColor(
                ContextCompat.getColor(this, if (active) R.color.bg_dark else R.color.text_primary)
            )
        }
    }

    private fun sendPrompt(promptText: String) {
        val cfg = store.load()
        if (cfg.modelPath.isBlank() || !File(cfg.modelPath).exists()) {
            Toast.makeText(this, "No GGUF model downloaded yet — opening Models tab!", Toast.LENGTH_LONG).show()
            switchTab(2)
            return
        }

        voiceController.stopSpeaking()
        etAgentPrompt.setText("")

        val stagedToSend = pendingAttachments.toList()
        pendingAttachments.clear()
        renderAttachmentChips()

        val displayUserBody = if (stagedToSend.isEmpty()) {
            promptText
        } else {
            val names = stagedToSend.joinToString(", ") { (if (it.isImage) "🖼 " else "📄 ") + it.displayName }
            "$promptText\n\n[Attached: $names]"
        }

        timelineAdapter.submitAppend(
            TimelineEntry(
                role = TimelineRole.USER,
                title = "You (${cfg.agentMode.label})",
                body = displayUserBody,
                meta = cfg.activeWorkspace
            )
        )
        rvTimeline.scrollToPosition(timelineAdapter.lastIndex())

        btnSendPrompt.text = "Stop"
        btnSendPrompt.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.status_danger)
        )
        tvAgentStatus.text = "Running on-device llama.cpp..."

        activeAgentJob = uiScope.launch {
            orchestrator.runUserTurn(
                config = cfg,
                userText = promptText,
                attachments = stagedToSend,
                listener = object : AgentListener {
                    override fun onStatus(status: String) {
                        runOnUiThread { tvAgentStatus.text = status }
                    }

                    override fun onAssistantDraftStarted(entryId: Long) {
                        runOnUiThread {
                            timelineAdapter.upsertById(
                                TimelineEntry(
                                    id = entryId,
                                    role = TimelineRole.ASSISTANT,
                                    title = "LocalAI (${File(cfg.modelPath).name.take(26)})",
                                    body = "…",
                                    meta = "Generating locally..."
                                )
                            )
                            rvTimeline.scrollToPosition(timelineAdapter.lastIndex())
                        }
                    }

                    override fun onAssistantDraftUpdated(
                        entryId: Long,
                        visibleText: String,
                        reasoningText: String,
                        tokensPerSec: Double
                    ) {
                        val now = System.currentTimeMillis()
                        if (now - lastStreamUiUpdate < 60L) return
                        lastStreamUiUpdate = now
                        runOnUiThread {
                            timelineAdapter.upsertById(
                                TimelineEntry(
                                    id = entryId,
                                    role = TimelineRole.ASSISTANT,
                                    title = "LocalAI",
                                    body = visibleText.ifBlank { if (reasoningText.isNotBlank()) "Thinking locally…" else "…" },
                                    reasoning = reasoningText,
                                    meta = String.format("%.1f tok/s • on-device", tokensPerSec)
                                )
                            )
                            rvTimeline.scrollToPosition(timelineAdapter.lastIndex())
                            tvAgentStatus.text = String.format("Streaming locally • %.1f tok/s", tokensPerSec)
                        }
                    }

                    override fun onAssistantDraftFinished(
                        entryId: Long,
                        finalText: String,
                        reasoningText: String,
                        meta: String,
                        showPreview: Boolean
                    ) {
                        runOnUiThread {
                            timelineAdapter.upsertById(
                                TimelineEntry(
                                    id = entryId,
                                    role = TimelineRole.ASSISTANT,
                                    title = "LocalAI",
                                    body = finalText,
                                    reasoning = reasoningText,
                                    meta = meta,
                                    hasPreviewAction = showPreview
                                )
                            )
                            rvTimeline.scrollToPosition(timelineAdapter.lastIndex())
                        }
                    }

                    override fun onToolExecuted(entry: TimelineEntry) {
                        runOnUiThread {
                            timelineAdapter.submitAppend(
                                entry.copy(title = if (entry.role == TimelineRole.TOOL) "⚡ ${entry.title}" else entry.title)
                            )
                            rvTimeline.scrollToPosition(timelineAdapter.lastIndex())
                            tvAgentStatus.text = "Executed: ${entry.title}"
                        }
                    }

                    override fun onWorkspaceChanged() {
                        runOnUiThread {
                            if (activeTabIndex == 1) refreshWorkspaceTab()
                            updatePreviewButtonVisibility()
                        }
                    }

                    override fun onSpeakSentence(sentence: String) {
                        voiceController.speakQueued(sentence)
                    }

                    override fun onOpenBrowserUrl(url: String) {
                        runOnUiThread { openBrowserUrl(url) }
                    }
                }
            )

            btnSendPrompt.text = "Run"
            btnSendPrompt.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this@MainActivity, R.color.accent_primary)
            )
            refreshHeaderAndStatus()
        }
    }

    private fun openLivePreview() {
        val cfg = store.load()
        val html = workspaceManager.findPreviewHtml(cfg.activeWorkspace)
        if (html == null) {
            Toast.makeText(
                this,
                "No HTML file in '${cfg.activeWorkspace}' yet. Ask Vibe Agent to build a web app!",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        switchTab(1)
        isPreviewVisible = true
        updateWorkspacePaneMode()
        tvPreviewConsole.text = "Loaded preview: ${html.name}"
        etBrowserUrl.setText("file://${html.absolutePath}")
        getOrCreatePreviewWebView().loadUrl("file://${html.absolutePath}")
    }

    private fun updateWorkspacePaneMode() {
        paneCodeEditor.visibility = if (isPreviewVisible) View.GONE else View.VISIBLE
        paneWebPreview.visibility = if (isPreviewVisible) View.VISIBLE else View.GONE
        btnTogglePreview.text = if (isPreviewVisible) "✎ Code" else "▶ Preview"
        if (isPreviewVisible) {
            val wv = getOrCreatePreviewWebView()
            val html = workspaceManager.findPreviewHtml(store.load().activeWorkspace)
            if (html != null) {
                etBrowserUrl.setText("file://${html.absolutePath}")
                wv.loadUrl("file://${html.absolutePath}")
            } else {
                wv.loadDataWithBaseURL(
                    null,
                    "<html><body style='background:#090D16;color:#94A3B8;font-family:sans-serif;padding:24px;'>" +
                        "<h3>No index.html yet</h3><p>Ask Vibe Agent to build an HTML/JS app, or enter a website URL above to browse!</p></body></html>",
                    "text/html",
                    "utf-8",
                    null
                )
            }
        }
    }

    private fun refreshWorkspaceTab() {
        val cfg = store.load()
        btnSwitchProject.text = "Project: ${cfg.activeWorkspace}"
        val files = workspaceManager.listFiles(cfg.activeWorkspace)
        llWorkspaceFiles.removeAllViews()

        if (files.isEmpty()) {
            activeEditorFile = ""
            tvActiveFilePath.text = "Workspace empty — ask Vibe Agent to create files!"
            etCodeEditor.setText("")
            return
        }

        if (activeEditorFile.isBlank() || files.none { it.relativePath == activeEditorFile }) {
            activeEditorFile = files.first().relativePath
        }

        for (fileInfo in files) {
            val chip = Button(this).apply {
                text = fileInfo.relativePath
                isAllCaps = false
                textSize = 11f
                val selected = fileInfo.relativePath == activeEditorFile
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (selected) R.color.accent_secondary else R.color.surface_elevated
                    )
                )
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (selected) R.color.bg_dark else R.color.text_primary
                    )
                )
                setOnClickListener {
                    activeEditorFile = fileInfo.relativePath
                    refreshWorkspaceTab()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (34 * resources.displayMetrics.density).toInt()
            ).apply { marginEnd = (6 * resources.displayMetrics.density).toInt() }
            llWorkspaceFiles.addView(chip, lp)
        }

        tvActiveFilePath.text = activeEditorFile
        etCodeEditor.setText(workspaceManager.readFileRaw(cfg.activeWorkspace, activeEditorFile))
    }

    private fun showProjectPicker() {
        val workspaces = workspaceManager.listWorkspaces()
        AlertDialog.Builder(this)
            .setTitle("Switch Local Workspace")
            .setItems(workspaces.toTypedArray()) { _, which ->
                val chosen = workspaces[which]
                store.save(store.load().copy(activeWorkspace = chosen))
                activeEditorFile = ""
                refreshWorkspaceTab()
                updateAgentStatusIdle()
            }
            .show()
    }

    private fun showNewProjectDialog() {
        val input = EditText(this).apply {
            hint = "e.g. synth-pad, research-notes, web-app"
        }
        AlertDialog.Builder(this)
            .setTitle("Create New Vibe Workspace")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = workspaceManager.sanitizeWorkspaceName(input.text.toString())
                workspaceManager.ensureWorkspace(name)
                store.save(store.load().copy(activeWorkspace = name))
                activeEditorFile = ""
                isPreviewVisible = false
                updateWorkspacePaneMode()
                refreshWorkspaceTab()
                updateAgentStatusIdle()
                Toast.makeText(this, "Switched to workspace '$name'", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshModelsTab() {
        val health = SystemSafetyGuard.readHealth(this, LocalModelManager.modelsDir(this))
        val advice = "Recommended: 3B/4B Low-RAM tier for fast, crash-free replies"
        tvRamTelemetry.text = String.format(
            "RAM: %.1f / %.1f GB free • Storage: %.1f GB free • Temp: %s\n%s",
            health.availRamGb, health.totalRamGb, health.freeStorageGb, health.thermalLabel, advice
        )
        tvActiveModelSummary.text = "Engine: ${LocalInferenceEngine.currentStatus()}"

        val cfg = store.load()
        llModelCatalog.removeAllViews()

        val dp = resources.displayMetrics.density
        val grouped = LocalModelManager.CATALOG.groupBy { it.tier }

        for (tier in listOf(ModelTier.TIER_LIGHT, ModelTier.TIER_MID, ModelTier.TIER_LARGE)) {
            val header = TextView(this).apply {
                text = "${tier.badge}\n${tier.ramNote}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_primary))
                textSize = 11.5f
                setPadding(4, (12 * dp).toInt(), 4, (6 * dp).toInt())
            }
            llModelCatalog.addView(header)

            for (spec in grouped[tier].orEmpty()) {
                llModelCatalog.addView(buildModelCard(spec, cfg))
            }
        }

        val catalogFiles = LocalModelManager.CATALOG.map { it.fileName.lowercase() }.toSet()
        val extras = LocalModelManager.listDownloadedModels(this)
            .filter { it.name.lowercase() !in catalogFiles }
        if (extras.isNotEmpty()) {
            val customHeader = TextView(this).apply {
                text = "CUSTOM / IMPORTED GGUF FILES"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_purple))
                textSize = 11.5f
                setPadding(4, (14 * dp).toInt(), 4, (6 * dp).toInt())
            }
            llModelCatalog.addView(customHeader)
            for (file in extras) {
                llModelCatalog.addView(buildCustomFileCard(file, cfg))
            }
        }
    }

    private fun buildModelCard(spec: LocalModelSpec, cfg: LocalAiConfig): View {
        val dp = resources.displayMetrics.density
        val file = File(LocalModelManager.modelsDir(this), spec.fileName)
        val downloaded = LocalModelManager.isDownloaded(this, spec)
        val partial = LocalModelManager.partialBytes(this, spec)
        val isSelected = cfg.modelPath == file.absolutePath
        val isLoaded = isSelected && LocalInferenceEngine.isModelLoaded()
        val visionBadge = if (spec.supportsVision) " • 👁 Vision" else ""

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(if (isLoaded) R.drawable.bg_tool_card else R.drawable.bg_card)
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * dp).toInt() }
        }

        val titleTv = TextView(this).apply {
            text = (if (isLoaded) "● " else "") + spec.title + visionBadge
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (isLoaded) R.color.accent_primary else R.color.text_primary
                )
            )
            textSize = 13.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val subTv = TextView(this).apply {
            val statusStr = when {
                isLoaded -> "LOADED & ACTIVE • ${spec.approxSizeLabel} • ctx ${spec.recommendedCtxSize} / kv ${spec.recommendedKvCache}"
                downloaded -> "Downloaded (${LocalModelManager.formatBytes(file.length())}) • ctx ${spec.recommendedCtxSize} / kv ${spec.recommendedKvCache}"
                partial > 0L -> "Paused at ${LocalModelManager.formatBytes(partial)} / ${spec.approxSizeLabel} (tap Resume)"
                else -> "${spec.approxSizeLabel} • Auto-tunes ctx ${spec.recommendedCtxSize} / kv ${spec.recommendedKvCache}"
            }
            text = "${spec.subtitle}\n$statusStr"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            textSize = 11.5f
            setPadding(0, (3 * dp).toInt(), 0, (8 * dp).toInt())
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        if (!downloaded) {
            val btnDl = Button(this).apply {
                text = when {
                    activeDownloadId == spec.id -> "Downloading..."
                    partial > 0L -> "Resume (${spec.approxSizeLabel})"
                    else -> "Download (${spec.approxSizeLabel})"
                }
                isAllCaps = false
                textSize = 11.5f
                isEnabled = activeDownloadId == null
                backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.accent_primary))
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.bg_dark))
                setOnClickListener { startModelDownload(spec) }
            }
            btnRow.addView(btnDl, LinearLayout.LayoutParams(0, (36 * dp).toInt(), 1.6f))
            if (partial > 0L && activeDownloadId == null) {
                val btnClearPart = Button(this).apply {
                    text = "Clear"
                    isAllCaps = false
                    textSize = 11.5f
                    backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.surface_elevated))
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_danger))
                    setOnClickListener {
                        LocalModelManager.clearPartialDownload(this@MainActivity, spec)
                        Toast.makeText(this@MainActivity, "Cleared partial download", Toast.LENGTH_SHORT).show()
                        refreshModelsTab()
                    }
                }
                btnRow.addView(
                    btnClearPart,
                    LinearLayout.LayoutParams(0, (36 * dp).toInt(), 0.7f).apply { marginStart = (6 * dp).toInt() }
                )
            }
        } else {
            val btnLoad = Button(this).apply {
                text = if (isLoaded) "Active in RAM" else "Load Safely"
                isAllCaps = false
                textSize = 11.5f
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (isLoaded) R.color.surface_elevated else R.color.accent_primary
                    )
                )
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (isLoaded) R.color.accent_primary else R.color.bg_dark
                    )
                )
                setOnClickListener {
                    val updated = store.load().copy(
                        modelPath = file.absolutePath,
                        contextSize = spec.recommendedCtxSize,
                        kvCacheType = spec.recommendedKvCache
                    )
                    store.save(updated)
                    loadModelIntoEngine(updated)
                }
            }
            val btnDel = Button(this).apply {
                text = "Delete"
                isAllCaps = false
                textSize = 11.5f
                backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.surface_elevated))
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_danger))
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Delete ${spec.title}?")
                        .setMessage("Frees ${LocalModelManager.formatBytes(file.length())} of storage.")
                        .setPositiveButton("Delete") { _, _ ->
                            uiScope.launch {
                                if (isSelected) LocalInferenceEngine.release(this@MainActivity)
                                LocalModelManager.deleteModel(this@MainActivity, file)
                                if (isSelected) store.save(store.load().copy(modelPath = ""))
                                refreshAllUi()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            btnRow.addView(btnLoad, LinearLayout.LayoutParams(0, (36 * dp).toInt(), 1.6f))
            btnRow.addView(
                btnDel,
                LinearLayout.LayoutParams(0, (36 * dp).toInt(), 0.8f).apply { marginStart = (6 * dp).toInt() }
            )
        }

        card.addView(titleTv)
        card.addView(subTv)
        card.addView(btnRow)
        return card
    }

    private fun buildCustomFileCard(file: File, cfg: LocalAiConfig): View {
        val dp = resources.displayMetrics.density
        val isSelected = cfg.modelPath == file.absolutePath
        val isLoaded = isSelected && LocalInferenceEngine.isModelLoaded()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(if (isLoaded) R.drawable.bg_tool_card else R.drawable.bg_card)
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * dp).toInt() }
        }
        val titleTv = TextView(this).apply {
            text = file.name
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val subTv = TextView(this).apply {
            text = "Local GGUF • ${LocalModelManager.formatBytes(file.length())}"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            textSize = 11.5f
            setPadding(0, (2 * dp).toInt(), 0, (8 * dp).toInt())
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnLoad = Button(this).apply {
            text = if (isLoaded) "Active" else "Load Safely"
            isAllCaps = false
            textSize = 11.5f
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.accent_primary))
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.bg_dark))
            setOnClickListener {
                val updated = store.load().copy(modelPath = file.absolutePath)
                store.save(updated)
                loadModelIntoEngine(updated)
            }
        }
        val btnDel = Button(this).apply {
            text = "Delete"
            isAllCaps = false
            textSize = 11.5f
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.surface_elevated))
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_danger))
            setOnClickListener {
                uiScope.launch {
                    if (isSelected) LocalInferenceEngine.release(this@MainActivity)
                    LocalModelManager.deleteModel(this@MainActivity, file)
                    if (isSelected) store.save(store.load().copy(modelPath = ""))
                    refreshAllUi()
                }
            }
        }
        row.addView(btnLoad, LinearLayout.LayoutParams(0, (36 * dp).toInt(), 1.5f))
        row.addView(btnDel, LinearLayout.LayoutParams(0, (36 * dp).toInt(), 0.8f).apply { marginStart = (6 * dp).toInt() })
        card.addView(titleTv)
        card.addView(subTv)
        card.addView(row)
        return card
    }

    private fun showCustomUrlDialog() {
        val input = EditText(this).apply {
            hint = "https://huggingface.co/.../resolve/main/model.gguf"
        }
        AlertDialog.Builder(this)
            .setTitle("Download Custom Abliterated GGUF URL")
            .setMessage("Paste any direct HTTPS HuggingFace .gguf resolve/main URL:")
            .setView(input)
            .setPositiveButton("Download") { _, _ ->
                val url = input.text.toString().trim()
                if (!url.startsWith("https://", ignoreCase = true)) {
                    Toast.makeText(this, "Only HTTPS URLs are permitted for safety.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                startModelDownload(LocalModelManager.buildCustomSpec(url))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startModelDownload(spec: LocalModelSpec) {
        if (downloadJob?.isActive == true) {
            Toast.makeText(this, "A download is already running.", Toast.LENGTH_SHORT).show()
            return
        }
        downloadCancelled = false
        activeDownloadId = spec.id
        cardDownloadProgress.visibility = View.VISIBLE
        btnCancelDownload.visibility = View.VISIBLE
        tvDownloadTitle.text = "Downloading: ${spec.title}"
        pbModelDownload.progress = 0
        tvDownloadDetails.text = "Checking 1.5 GB storage buffer & connecting..."
        refreshModelsTab()

        downloadJob = uiScope.launch(Dispatchers.IO) {
            try {
                val file = LocalModelManager.download(
                    context = this@MainActivity,
                    spec = spec,
                    isCancelled = { downloadCancelled }
                ) { p ->
                    runOnUiThread {
                        pbModelDownload.progress = p.percent
                        val dlStr = LocalModelManager.formatBytes(p.downloadedBytes)
                        val totStr = if (p.totalBytes > 0L) LocalModelManager.formatBytes(p.totalBytes) else spec.approxSizeLabel
                        val etaStr = if (p.etaSeconds > 0L) "${p.etaSeconds / 60}m ${p.etaSeconds % 60}s left" else ""
                        tvDownloadDetails.text = String.format(
                            "%s / %s (%d%%) • %.1f MB/s %s",
                            dlStr, totStr, p.percent, p.speedMbps, etaStr
                        )
                    }
                }
                val updated = store.load().copy(
                    modelPath = file.absolutePath,
                    contextSize = spec.recommendedCtxSize,
                    kvCacheType = spec.recommendedKvCache
                )
                store.save(updated)
                withContext(Dispatchers.Main) {
                    activeDownloadId = null
                    cardDownloadProgress.visibility = View.GONE
                    Toast.makeText(this@MainActivity, "✓ Downloaded ${spec.title}! Tap 'Load Safely' when ready.", Toast.LENGTH_LONG).show()
                    refreshAllUi()
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    activeDownloadId = null
                    val errMsg = t.message ?: "Download failed"
                    tvDownloadTitle.text = "Download paused / stopped"
                    btnCancelDownload.visibility = View.GONE
                    tvDownloadDetails.text = errMsg
                    Toast.makeText(this@MainActivity, errMsg, Toast.LENGTH_LONG).show()
                    refreshModelsTab()
                }
            }
        }
    }

    private fun loadModelIntoEngine(cfg: LocalAiConfig) {
        tvHeaderModelPill.text = "Running hardware safety checks..."
        tvAgentStatus.text = "Verifying RAM, temperature & battery before loading..."
        uiScope.launch {
            val (ok, msg) = LocalInferenceEngine.ensureLoaded(this@MainActivity, cfg) { status ->
                runOnUiThread {
                    tvHeaderModelPill.text = status
                    tvActiveModelSummary.text = status
                    tvAgentStatus.text = status
                }
            }
            Toast.makeText(this@MainActivity, if (ok) "✓ $msg" else "🛡 $msg", Toast.LENGTH_LONG).show()
            refreshAllUi()
        }
    }

    private fun refreshEngineTab() {
        val cfg = store.load()
        btnPickCtx.text = "Ctx: ${cfg.contextSize}"
        btnPickKv.text = "KV: ${cfg.kvCacheType}"
        btnPickThreads.text = "Threads: ${cfg.threads}"
        btnPickTemp.text = String.format("Temp: %.1f", cfg.temperature)
        cbEnableThinking.isChecked = cfg.enableThinking
        cbAutoSpeak.isChecked = cfg.autoSpeakReplies
        cbHandsFreeLoop.isChecked = cfg.handsFreeLoop

        val running = LocalApiServerService.isRunning
        btnToggleServer.text = if (running) {
            "Stop Local API Server (127.0.0.1:${cfg.serverPort})"
        } else {
            "Start Local API Server (127.0.0.1:${cfg.serverPort})"
        }
        tvServerStatus.text = if (running) {
            "● Active at http://127.0.0.1:${cfg.serverPort}/v1\n${LocalApiServerService.lastRequestSummary} (Total: ${LocalApiServerService.requestCount})"
        } else {
            "○ Stopped — start to expose your local GGUF model to TapAgent & other apps on 127.0.0.1:${cfg.serverPort}"
        }
        tvServerStatus.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.status_ok else R.color.text_secondary)
        )
    }

    private fun refreshHeaderAndStatus() {
        val cfg = store.load()
        val visionSuffix = if (LocalInferenceEngine.isVisionLoaded()) " • Vision" else ""
        val activeName = if (LocalInferenceEngine.isModelLoaded()) {
            "● ${LocalInferenceEngine.currentModelName()} (ctx ${cfg.contextSize}/${cfg.kvCacheType}$visionSuffix)"
        } else if (cfg.modelPath.isNotBlank() && File(cfg.modelPath).exists()) {
            "○ Ready (unloaded): ${File(cfg.modelPath).name}"
        } else {
            "No model yet — open Models tab (3B / 4B / 7B / 8B)"
        }
        tvHeaderModelPill.text = activeName

        val health = SystemSafetyGuard.readHealth(this)
        tvSafetyShield.text = health.summaryBadge()
        tvSafetyShield.setTextColor(
            ContextCompat.getColor(
                this,
                if (SystemSafetyGuard.checkRuntimeTripReason(health) != null) {
                    R.color.status_danger
                } else {
                    R.color.accent_primary
                }
            )
        )

        refreshModeButtons(cfg.agentMode)
        refreshPermissionsDrawer()
        updateAgentStatusIdle()
        updatePreviewButtonVisibility()
    }

    private fun updateAgentStatusIdle() {
        val cfg = store.load()
        val filesCount = workspaceManager.listFiles(cfg.activeWorkspace).size
        tvAgentStatus.text = "Workspace: ${cfg.activeWorkspace} ($filesCount files) • ${cfg.agentMode.label}"
    }

    private fun updatePreviewButtonVisibility() {
        val hasHtml = workspaceManager.findPreviewHtml(store.load().activeWorkspace) != null
        btnQuickPreview.visibility = if (hasHtml) View.VISIBLE else View.GONE
    }

    private fun refreshAllUi() {
        refreshHeaderAndStatus()
        refreshEngineTab()
        if (activeTabIndex == 1) refreshWorkspaceTab()
        if (activeTabIndex == 2) refreshModelsTab()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }.getOrNull()
    }
}
