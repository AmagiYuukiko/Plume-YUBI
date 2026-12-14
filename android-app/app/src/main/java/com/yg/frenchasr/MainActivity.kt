package com.yg.frenchasr

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.widget.ViewFlipper
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.k2fsa.sherpa.onnx.Vad
import com.yg.frenchasr.asr.DiarizerEngine
import com.yg.frenchasr.asr.Pipeline
import com.yg.frenchasr.asr.SherpaEngine
import com.yg.frenchasr.audio.CaptureService
import com.yg.frenchasr.audio.FileStreamer
import com.yg.frenchasr.audio.MicCapture
import com.yg.frenchasr.audio.PlaybackCapture
import com.yg.frenchasr.cloud.CloudAsrClient
import com.yg.frenchasr.cloud.FreeTranslate
import com.yg.frenchasr.cloud.GeminiClient
import com.yg.frenchasr.cloud.ModelImporter
import com.yg.frenchasr.cloud.ModelManager
import com.yg.frenchasr.cloud.OrtMt
import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.AsrTier
import com.yg.frenchasr.core.BilingualInteraction
import com.yg.frenchasr.core.BilingualRouter
import com.yg.frenchasr.core.ChatSession
import com.yg.frenchasr.core.DeviceProbe
import com.yg.frenchasr.core.DeviceReport
import com.yg.frenchasr.core.DiarizationDownload
import com.yg.frenchasr.core.DiarizationModels
import com.yg.frenchasr.core.FinalLine
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.FreeTranslateParse
import com.yg.frenchasr.core.Gemini
import com.yg.frenchasr.core.Hotwords
import com.yg.frenchasr.core.LangDecision
import com.yg.frenchasr.core.LangPolicy
import com.yg.frenchasr.core.ModelKind
import com.yg.frenchasr.core.ModelSpec
import com.yg.frenchasr.core.ModelSpecs
import com.yg.frenchasr.core.OnboardingFlow
import com.yg.frenchasr.core.OverlaySource
import com.yg.frenchasr.core.Prefs
import com.yg.frenchasr.core.RouteDecision
import com.yg.frenchasr.core.SavedTurn
import com.yg.frenchasr.core.SessionStore
import com.yg.frenchasr.core.SessionSummary
import com.yg.frenchasr.core.SpeakerAssigner
import com.yg.frenchasr.core.SpeakerSide
import com.yg.frenchasr.core.SrtExport
import com.yg.frenchasr.core.TextNormalize
import com.yg.frenchasr.core.TierPreset
import com.yg.frenchasr.core.TranslateTier
import com.yg.frenchasr.core.Ui
import com.yg.frenchasr.core.YubiPack
import com.yg.frenchasr.ui.ChatAdapter
import com.yg.frenchasr.ui.ChatItem
import com.yg.frenchasr.ui.FloatingSubtitleController
import com.yg.frenchasr.ui.InlineModelListController
import com.yg.frenchasr.ui.ModelImportController
import com.yg.frenchasr.ui.OnboardingDialogController
import com.yg.frenchasr.ui.RecordButtonView
import com.yg.frenchasr.ui.SessionListAdapter
import com.yg.frenchasr.ui.TierSliderView
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

class MainActivity : AppCompatActivity(), Pipeline.Listener {

    private enum class InputSource { MIC, FILE, SYSTEM }

    private lateinit var prefs: Prefs
    private lateinit var sessionStore: SessionStore
    private lateinit var engine: SherpaEngine
    private val diarizer = DiarizerEngine()
    private lateinit var models: ModelManager
    private lateinit var modelImporter: ModelImporter
    private lateinit var importController: ModelImportController
    private var deviceReport: DeviceReport? = null
    private lateinit var gemini: GeminiClient
    private lateinit var cloudAsr: CloudAsrClient
    private lateinit var freeTranslate: FreeTranslate
    private lateinit var ortMt: OrtMt
    private var mtEngine = OrtMt.Engine.NONE
    private lateinit var fileStreamer: FileStreamer

    private var pipeline: Pipeline? = null
    private var vad: Vad? = null
    private var mic: MicCapture? = null
    private var playback: PlaybackCapture? = null
    private var fileStreamingActive = false

    private var settings: AsrSettings = AsrSettings()
    private val translateJobs = CopyOnWriteArrayList<Job>()
    private var diarizationJob: Job? = null
    private var diarizationDownloadJob: ModelManager.DiarizationJob? = null
    private val diarizationBufLock = Any()
    private val diarizationChunks = ArrayList<ShortArray>()
    private var diarizationSamples = 0
    private var seq = 0L
    private var audioSec = 0.0
    private var modelLoading = false
    @Volatile private var activityDestroyed = false
    private var modelLoadGen = 0L
    private val modelLoadExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "model-load").apply { isDaemon = true }
    }
    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "session-persist").apply { isDaemon = true }
    }
    private var autotest = false
    private var autotestChecked = false
    private var autotestStarted = false

    private var selectedSource: InputSource = InputSource.MIC
    private var activeSpeakerSide: SpeakerSide = SpeakerSide.A
    private var currentDraftText: String = ""
    private var currentDraftWallTime: String = ""
    private var lastSpeaking: Boolean? = null
    private var finalPending: Boolean = false
    private var lastInferText: String = ""
    private var lastRtfText: String = ""
    private var lastRssText: String = "RSS —"

    // ───── 历史对话会话状态 ─────
    private var currentSessionId: String = ""
    private var currentSessionCreatedMs: Long = 0L
    private var currentSessionCustomTitle: String? = null

    /** 用户在识别档位滑块选了尚未下载的档位时暂存，下载完成后自动切入 */
    private var pendingAsrTier: AsrTier? = null
    private var pendingDownloadJob: ModelManager.Job? = null

    // ───── 主界面控件 ─────
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var historyDrawerContainer: View
    private lateinit var drawerContainer: View
    private lateinit var drawerFlipper: ViewFlipper
    private lateinit var dotModelStatus: View
    private lateinit var tvSubtitle: TextView
    private lateinit var rvChat: RecyclerView
    private lateinit var tvEmptyHint: TextView
    private lateinit var btnRecord: RecordButtonView
    private lateinit var bilingualBar: View
    private lateinit var btnSpeakA: TextView
    private lateinit var btnSpeakB: TextView
    private lateinit var chatAdapter: ChatAdapter
    private var onboarding: OnboardingDialogController? = null
    private var floatingOverlay: FloatingSubtitleController? = null

    // ───── 左侧历史对话栏 ─────
    private lateinit var rvSessions: RecyclerView
    private lateinit var tvHistoryEmpty: TextView
    private lateinit var sessionAdapter: SessionListAdapter

    // ───── 侧边工作栏 · 总览 ─────
    private lateinit var pillDrawerStatus: View
    private lateinit var dotDrawerStatus: View
    private lateinit var tvDrawerStatus: TextView
    private lateinit var tvOverviewAsrBadge: TextView
    private lateinit var sliderOverviewAsr: TierSliderView
    private lateinit var tvOverviewAsrDesc: TextView
    private lateinit var btnOverviewAsrDownload: TextView
    private lateinit var tvOverviewModelSub: TextView
    private lateinit var swOverviewTranslate: Switch
    private lateinit var sliderOverviewTx: TierSliderView
    private lateinit var tvOverviewTxDesc: TextView
    private lateinit var tvOverviewTranslateSub: TextView
    private lateinit var tvOverviewParamsSub: TextView
    private lateinit var swBilingual: Switch
    private lateinit var btnBiPairPill: TextView
    private lateinit var tvBiHint: TextView
    private lateinit var tvTelemetryFooter: TextView

    // ───── 侧边工作栏 · 识别与输入 ─────
    private lateinit var scrollDrawerModels: ScrollView
    private lateinit var segMic: TextView
    private lateinit var segFile: TextView
    private lateinit var segSystem: TextView
    private lateinit var divSeg1: View
    private lateinit var divSeg2: View
    private lateinit var tvSourceState: TextView
    private lateinit var boxFileOptions: View
    private lateinit var chkPlaySound: CheckBox
    private lateinit var spSpeed: Spinner
    private lateinit var sliderAsrTier: TierSliderView
    private lateinit var tvAsrTierDesc: TextView
    private lateinit var btnAsrTierDownload: TextView
    private lateinit var tvDeviceProfileSummary: TextView
    private lateinit var rowToggleLocalModels: View
    private lateinit var tvToggleLocalModels: TextView
    private lateinit var containerLocalModels: LinearLayout
    private lateinit var inlineModels: InlineModelListController
    private lateinit var rowLangLockHeader: View
    private lateinit var tvLangLockTitle: TextView
    private lateinit var swLangLock: Switch
    private lateinit var rowLangQuick: LinearLayout
    private lateinit var rowMoreLang: View
    private lateinit var btnMoreLang: TextView
    private lateinit var tvLangNote: TextView
    private lateinit var boxThreads: View
    private lateinit var rowThreads: LinearLayout
    private lateinit var boxPrompt: View
    private lateinit var etPrompt: EditText
    private lateinit var tvPromptSupport: TextView

    // ───── 侧边工作栏 · 翻译与参数 ─────
    private lateinit var scrollDrawerParams: ScrollView
    private lateinit var sectionVadParams: View
    private lateinit var swAutoTranslate: Switch
    private lateinit var sliderTxTier: TierSliderView
    private lateinit var tvTxTierDesc: TextView
    private lateinit var btnToggleRawEngine: TextView
    private lateinit var boxRawEngine: View
    private lateinit var spEngine: Spinner
    private lateinit var rowTargetLang: View
    private lateinit var spTarget: Spinner
    private lateinit var rowGeminiModel: View
    private lateinit var spGeminiModel: Spinner
    private lateinit var boxContextSlider: View
    private lateinit var sbCtx: SeekBar
    private lateinit var tvCtxVal: TextView
    private lateinit var boxApiKey: View
    private lateinit var etKey: EditText
    private lateinit var boxCloudTest: View
    private lateinit var btnTestGemini: View
    private lateinit var dotTranslateStatus: View
    private lateinit var tvTestPill: TextView
    private lateinit var boxProxy: View
    private lateinit var etProxy: EditText
    private lateinit var tvGeminiState: TextView
    private lateinit var boxRollingPreview: View
    private lateinit var tvCloudVadNote: TextView
    private lateinit var swRolling: Switch
    private lateinit var sbPreview: SeekBar
    private lateinit var tvPreviewVal: TextView
    private lateinit var sbVadThr: SeekBar
    private lateinit var tvVadThrVal: TextView
    private lateinit var sbVadSil: SeekBar
    private lateinit var tvVadSilVal: TextView
    private lateinit var sbVadMax: SeekBar
    private lateinit var tvVadMaxVal: TextView
    private lateinit var swDiarization: Switch
    private lateinit var spDiarizationClusters: Spinner
    private lateinit var tvDiarizationState: TextView
    private lateinit var pbDiarizationDownload: ProgressBar
    private lateinit var btnDiarizationAction: TextView

    /** applySettingsToUi() 回填控件期间为 true：不弹隐私确认、不重复存盘 */
    private var syncingUi = false
    private var suppressEnginePick = false
    private var drawerPage = DRAWER_OVERVIEW
    private lateinit var swipeDetector: GestureDetector

    private val ui = Handler(Looper.getMainLooper())
    private val draftCleanupRunnable = Runnable {
        if (!isCaptureActive()) {
            clearLiveDraft()
        }
    }

    private val targetCodes = Gemini.TARGETS.keys.toList()
    private val engineIds = FreeTranslateParse.ENGINE_IDS
    private val speeds = listOf(1.0, 2.0, 4.0, 0.0)
    private val speedLabels = arrayOf("1x", "2x", "4x", "极速")
    private val diarizationClusterValues = listOf(0, 2, 3, 4, 5, 6)
    private val diarizationClusterLabels = listOf("自动识别", "2 人", "3 人", "4 人", "5 人", "6 人")
    private val wallTimeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        android.util.Log.i(
            "ASR",
            "onCreate; pageSize=" + android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) +
                " abi=" + Build.SUPPORTED_ABIS.joinToString(",")
        )
        try {
            System.loadLibrary("sherpa-onnx-jni")
            android.util.Log.i("ASR", "so loaded ok")
        } catch (t: Throwable) {
            android.util.Log.e("ASR", "so load failed", t)
        }

        setContentView(R.layout.activity_main)

        prefs = Prefs(this)
        sessionStore = SessionStore(File(filesDir, "sessions"))
        engine = SherpaEngine()
        models = ModelManager(this)
        modelImporter = ModelImporter(this, models.root).apply { cleanupStaleCache() }
        importController = ModelImportController(
            activity = this,
            importer = modelImporter,
            onImported = { res -> onOfflinePackImported(res) },
            onRequestPickFile = { pickOfflinePackFile() },
            onToast = { msg -> toast(msg) }
        )
        deviceReport = DeviceProbe.probe(this, models.root)
        fileStreamer = FileStreamer(this)
        gemini = GeminiClient { prefs.geminiKey }
        cloudAsr = CloudAsrClient(
            apiKeyProvider = { prefs.geminiKey },
            onStatus = { msg -> runOnUiThread { toast(msg) } }
        )
        freeTranslate = FreeTranslate()
        ortMt = OrtMt(models.root)
        ortMt.trace = { line -> if (autotest) autotestLog(line) }
        settings = prefs.settings

        bindViews()
        setupDrawer()
        setupChatRecycler()
        setupHistoryRecycler()
        applyWindowInsets()
        setupBackNavigation()
        bindActions()
        bindSettings()
        applySettingsToUi()
        restoreLatestSessionOrFresh()
        updateModelCard()
        updateEmptyHint()
        startMemLoop()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }

        autotest = intent?.getBooleanExtra("autotest", false) == true || File(filesDir, "autotest.flag").exists()
        if (settings.model.isCloud) {
            reloadModel()
        } else {
            val st = models.status(settings.model)
            if (st.state == ModelManager.State.READY) {
                reloadModel()
            } else {
                setState("未安装", Ui.Tone.WARN)
            }
        }

        val incomingPackUris = extractIncomingPackUris(intent)
        if (incomingPackUris.isNotEmpty()) {
            window.decorView.post {
                if (!isFinishing && !isDestroyed) importController.enqueueUris(incomingPackUris)
            }
        } else if (OnboardingFlow.shouldShowOnLaunch(
                onboardingCompleted = prefs.onboardingCompleted,
                installedModelCount = ModelSpecs.installed(models.root).size,
                isAutotest = autotest
            )
        ) {
            window.decorView.post {
                if (!isFinishing && !isDestroyed) showOnboarding()
            }
        }

        if (settings.autoTranslate && needsCloudConsent()) {
            requestCloudConsent { accepted ->
                if (!accepted) {
                    settings = settings.copy(autoTranslate = false)
                    saveSettings()
                    applySettingsToUi()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uris = extractIncomingPackUris(intent)
        if (uris.isNotEmpty()) {
            importController.enqueueUris(uris)
        }
    }

    override fun onPause() {
        super.onPause()
        persistCurrentSession()
    }

    override fun onResume() {
        super.onResume()
        if (!autotestChecked) {
            autotestChecked = true
            autotest = autotest || File(filesDir, "autotest.flag").exists() || intent?.getBooleanExtra("autotest", false) == true
            android.util.Log.i("ASR", "autotest=$autotest ready=${engine.ready}")
            if (autotest) {
                autotestLog("BOOT ready=${engine.ready} model=${engine.spec?.id ?: "-"} threads=${engine.threads}")
                if (engine.ready) startAutotest()
            }
        }
    }

    private fun startAutotest() {
        if (autotestStarted) return
        autotestStarted = true
        autotestLog(
            "MODEL_READY model=${engine.spec?.id ?: "-"} threads=${engine.threads}" +
                " loadMs=${engine.loadMs} rssMB=${rssMb()}"
        )
        runOnUiThread { startSample() }
    }

    // ══════════════════════ 视图绑定与沉浸式 Insets ══════════════════════

    private fun bindViews() {
        drawerLayout = findViewById(R.id.drawerLayout)
        historyDrawerContainer = findViewById(R.id.historyDrawerContainer)
        drawerContainer = findViewById(R.id.drawerContainer)
        drawerFlipper = findViewById(R.id.drawerFlipper)
        dotModelStatus = findViewById(R.id.dotModelStatus)
        tvSubtitle = findViewById(R.id.tvSubtitle)
        rvChat = findViewById(R.id.rvChat)
        tvEmptyHint = findViewById(R.id.tvEmptyHint)
        btnRecord = findViewById(R.id.btnRecord)
        bilingualBar = findViewById(R.id.bilingualBar)
        btnSpeakA = findViewById(R.id.btnSpeakA)
        btnSpeakB = findViewById(R.id.btnSpeakB)

        rvSessions = findViewById(R.id.rvSessions)
        tvHistoryEmpty = findViewById(R.id.tvHistoryEmpty)

        pillDrawerStatus = findViewById(R.id.pillDrawerStatus)
        dotDrawerStatus = findViewById(R.id.dotDrawerStatus)
        tvDrawerStatus = findViewById(R.id.tvDrawerStatus)
        tvOverviewAsrBadge = findViewById(R.id.tvOverviewAsrBadge)
        sliderOverviewAsr = findViewById(R.id.sliderOverviewAsr)
        tvOverviewAsrDesc = findViewById(R.id.tvOverviewAsrDesc)
        btnOverviewAsrDownload = findViewById(R.id.btnOverviewAsrDownload)
        tvOverviewModelSub = findViewById(R.id.tvOverviewModelSub)
        swOverviewTranslate = findViewById(R.id.swOverviewTranslate)
        sliderOverviewTx = findViewById(R.id.sliderOverviewTx)
        tvOverviewTxDesc = findViewById(R.id.tvOverviewTxDesc)
        tvOverviewTranslateSub = findViewById(R.id.tvOverviewTranslateSub)
        tvOverviewParamsSub = findViewById(R.id.tvOverviewParamsSub)
        swBilingual = findViewById(R.id.swBilingual)
        btnBiPairPill = findViewById(R.id.btnBiPairPill)
        tvBiHint = findViewById(R.id.tvBiHint)
        tvTelemetryFooter = findViewById(R.id.tvTelemetryFooter)

        scrollDrawerModels = findViewById(R.id.scrollDrawerModels)
        segMic = findViewById(R.id.segMic)
        segFile = findViewById(R.id.segFile)
        segSystem = findViewById(R.id.segSystem)
        divSeg1 = findViewById(R.id.divSeg1)
        divSeg2 = findViewById(R.id.divSeg2)
        tvSourceState = findViewById(R.id.tvSourceState)
        boxFileOptions = findViewById(R.id.boxFileOptions)
        chkPlaySound = findViewById(R.id.chkPlaySound)
        spSpeed = findViewById(R.id.spSpeed)
        sliderAsrTier = findViewById(R.id.sliderAsrTier)
        tvAsrTierDesc = findViewById(R.id.tvAsrTierDesc)
        btnAsrTierDownload = findViewById(R.id.btnAsrTierDownload)
        tvDeviceProfileSummary = findViewById(R.id.tvDeviceProfileSummary)
        rowToggleLocalModels = findViewById(R.id.rowToggleLocalModels)
        tvToggleLocalModels = findViewById(R.id.tvToggleLocalModels)
        containerLocalModels = findViewById(R.id.containerLocalModels)
        rowLangLockHeader = findViewById(R.id.rowLangLockHeader)
        tvLangLockTitle = findViewById(R.id.tvLangLockTitle)
        swLangLock = findViewById(R.id.swLangLock)
        rowLangQuick = findViewById(R.id.rowLangQuick)
        rowMoreLang = findViewById(R.id.rowMoreLang)
        btnMoreLang = findViewById(R.id.btnMoreLang)
        tvLangNote = findViewById(R.id.tvLangNote)
        boxThreads = findViewById(R.id.boxThreads)
        rowThreads = findViewById(R.id.rowThreads)
        boxPrompt = findViewById(R.id.boxPrompt)
        etPrompt = findViewById(R.id.etPrompt)
        tvPromptSupport = findViewById(R.id.tvPromptSupport)

        scrollDrawerParams = findViewById(R.id.scrollDrawerParams)
        sectionVadParams = findViewById(R.id.sectionVadParams)
        swAutoTranslate = findViewById(R.id.swAutoTranslate)
        sliderTxTier = findViewById(R.id.sliderTxTier)
        tvTxTierDesc = findViewById(R.id.tvTxTierDesc)
        btnToggleRawEngine = findViewById(R.id.btnToggleRawEngine)
        boxRawEngine = findViewById(R.id.boxRawEngine)
        spEngine = findViewById(R.id.spEngine)
        rowTargetLang = findViewById(R.id.rowTargetLang)
        spTarget = findViewById(R.id.spTarget)
        rowGeminiModel = findViewById(R.id.rowGeminiModel)
        spGeminiModel = findViewById(R.id.spGeminiModel)
        boxContextSlider = findViewById(R.id.boxContextSlider)
        sbCtx = findViewById(R.id.sbCtx)
        tvCtxVal = findViewById(R.id.tvCtxVal)
        boxApiKey = findViewById(R.id.boxApiKey)
        etKey = findViewById(R.id.etKey)
        boxCloudTest = findViewById(R.id.boxCloudTest)
        btnTestGemini = findViewById(R.id.btnTestGemini)
        dotTranslateStatus = findViewById(R.id.dotTranslateStatus)
        tvTestPill = findViewById(R.id.tvTestPill)
        boxProxy = findViewById(R.id.boxProxy)
        etProxy = findViewById(R.id.etProxy)
        tvGeminiState = findViewById(R.id.tvGeminiState)
        boxRollingPreview = findViewById(R.id.boxRollingPreview)
        tvCloudVadNote = findViewById(R.id.tvCloudVadNote)
        swRolling = findViewById(R.id.swRolling)
        sbPreview = findViewById(R.id.sbPreview)
        tvPreviewVal = findViewById(R.id.tvPreviewVal)
        sbVadThr = findViewById(R.id.sbVadThr)
        tvVadThrVal = findViewById(R.id.tvVadThrVal)
        sbVadSil = findViewById(R.id.sbVadSil)
        tvVadSilVal = findViewById(R.id.tvVadSilVal)
        sbVadMax = findViewById(R.id.sbVadMax)
        tvVadMaxVal = findViewById(R.id.tvVadMaxVal)
        swDiarization = findViewById(R.id.swDiarization)
        spDiarizationClusters = findViewById(R.id.spDiarizationClusters)
        tvDiarizationState = findViewById(R.id.tvDiarizationState)
        pbDiarizationDownload = findViewById(R.id.pbDiarizationDownload)
        btnDiarizationAction = findViewById(R.id.btnDiarizationAction)

        spSpeed.adapter = compactSpinnerAdapter(speedLabels.toList())
        spTarget.adapter = compactSpinnerAdapter(targetCodes.map { Gemini.targetName(it) })
        spEngine.adapter = compactSpinnerAdapter(engineIds.map { engineShortLabel(it) })
        spGeminiModel.adapter = compactSpinnerAdapter(Gemini.MODELS)
        spDiarizationClusters.adapter = compactSpinnerAdapter(diarizationClusterLabels)

        sliderOverviewAsr.setLabels(TierPreset.ASR_LABELS)
        sliderAsrTier.setLabels(TierPreset.ASR_LABELS)
        sliderOverviewTx.setLabels(TierPreset.TRANSLATE_LABELS)
        sliderTxTier.setLabels(TierPreset.TRANSLATE_LABELS)

        inlineModels = InlineModelListController(
            activity = this,
            container = containerLocalModels,
            models = models,
            settings = { settings },
            onUseModel = { spec ->
                settings = settings.copy(modelId = spec.id).sanitized()
                saveSettings()
                applySettingsToUi()
                updateModelCard()
                reloadModel()
            },
            onReloadCurrent = { reloadModel() },
            onInstalledChanged = {
                updateModelCard()
                val st = models.status(settings.model)
                if (st.state != ModelManager.State.READY) {
                    setState("未安装", Ui.Tone.WARN)
                }
            },
            onToast = { msg -> toast(msg) }
        )
    }

    private fun compactSpinnerAdapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, R.layout.item_spinner_compact, items).apply {
            setDropDownViewResource(R.layout.item_spinner_dropdown)
        }

    private fun setupDrawer() {
        drawerLayout.setScrimColor(Ui.color(this, R.color.scrim_drawer))
        val screenW = resources.displayMetrics.widthPixels
        val maxW = Ui.dim(this, R.dimen.drawer_max_w)
        val drawerW = minOf((screenW * 0.82f).toInt(), maxW)
        drawerContainer.updateLayoutParams<ViewGroup.LayoutParams> { width = drawerW }
        historyDrawerContainer.updateLayoutParams<ViewGroup.LayoutParams> { width = minOf((screenW * 0.78f).toInt(), maxW) }

        val minSwipePx = Ui.dp(this, 56f).toFloat()
        swipeDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null || drawerLayout.isDrawerOpen(GravityCompat.END) || drawerLayout.isDrawerOpen(GravityCompat.START)) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (dx < -minSwipePx && Math.abs(dx) > Math.abs(dy) * 1.6f && velocityX < -350f) {
                    drawerLayout.openDrawer(GravityCompat.END)
                    return true
                }
                if (dx > minSwipePx && Math.abs(dx) > Math.abs(dy) * 1.6f && velocityX > 350f) {
                    drawerLayout.openDrawer(GravityCompat.START)
                    return true
                }
                return false
            }
        })

        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                if (drawerView == historyDrawerContainer) {
                    persistCurrentSession()
                    refreshHistoryList()
                } else {
                    updateOverviewSummaries()
                    updateTierSlidersUi()
                    inlineModels.refresh()
                }
            }

            override fun onDrawerClosed(drawerView: View) {
                if (drawerView == drawerContainer) {
                    commitPendingTextInputs()
                    if (drawerPage != DRAWER_OVERVIEW) {
                        drawerFlipper.inAnimation = null
                        drawerFlipper.outAnimation = null
                        drawerFlipper.displayedChild = DRAWER_OVERVIEW
                        drawerPage = DRAWER_OVERVIEW
                    }
                }
            }
        })
    }

    private fun openDrawerSubpage(page: Int, scrollToVad: Boolean = false) {
        if (drawerPage == page) return
        drawerFlipper.setInAnimation(this, R.anim.slide_in_right)
        drawerFlipper.setOutAnimation(this, R.anim.slide_out_left)
        drawerFlipper.displayedChild = page
        drawerPage = page
        if (page == DRAWER_MODELS) {
            inlineModels.refresh()
            scrollDrawerModels.post { scrollDrawerModels.scrollTo(0, 0) }
        } else if (page == DRAWER_PARAMS) {
            scrollDrawerParams.post {
                if (scrollToVad) {
                    scrollDrawerParams.smoothScrollTo(0, sectionVadParams.top)
                } else {
                    scrollDrawerParams.scrollTo(0, 0)
                }
            }
        }
    }

    private fun backToDrawerOverview() {
        commitPendingTextInputs()
        if (drawerPage == DRAWER_OVERVIEW) return
        drawerFlipper.setInAnimation(this, R.anim.slide_in_left)
        drawerFlipper.setOutAnimation(this, R.anim.slide_out_right)
        drawerFlipper.displayedChild = DRAWER_OVERVIEW
        drawerPage = DRAWER_OVERVIEW
        updateOverviewSummaries()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    drawerLayout.isDrawerOpen(GravityCompat.START) -> {
                        drawerLayout.closeDrawer(GravityCompat.START)
                    }
                    drawerLayout.isDrawerOpen(GravityCompat.END) -> {
                        if (drawerPage != DRAWER_OVERVIEW) {
                            backToDrawerOverview()
                        } else {
                            drawerLayout.closeDrawer(GravityCompat.END)
                        }
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun setupChatRecycler() {
        chatAdapter = ChatAdapter(
            onLongPress = { item -> showBubbleMenu(item) },
            onRetryTranslate = { item ->
                translateItem(item.line, item.route?.detectedLang, item.route?.targetLang)
            },
            onSwitchEngineAndTranslate = { item, suggested ->
                settings = settings.copy(translateEngine = suggested).sanitized()
                saveSettings()
                applySettingsToUi()
                translateItem(item.line, item.route?.detectedLang, item.route?.targetLang)
            }
        )
        rvChat.layoutManager = LinearLayoutManager(this)
        rvChat.adapter = chatAdapter
        (rvChat.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
    }

    private fun setupHistoryRecycler() {
        sessionAdapter = SessionListAdapter(
            onSelect = { summary -> openSession(summary.id) },
            onLongPress = { summary -> showSessionMenu(summary) }
        )
        rvSessions.layoutManager = LinearLayoutManager(this)
        rvSessions.adapter = sessionAdapter
    }

    private fun applyWindowInsets() {
        val appBar = findViewById<View>(R.id.appBar)
        val bottomControls = findViewById<View>(R.id.bottomControls)
        val drawerHistoryHeader = findViewById<View>(R.id.drawerHistoryHeader)
        val drawerOverviewHeader = findViewById<View>(R.id.drawerOverviewHeader)
        val drawerModelsHeader = findViewById<View>(R.id.drawerModelsHeader)
        val drawerParamsHeader = findViewById<View>(R.id.drawerParamsHeader)
        val drawerBottomBar = findViewById<View>(R.id.drawerBottomBar)
        val drawerModelsBody = findViewById<View>(R.id.drawerModelsBody)
        val drawerParamsBody = findViewById<View>(R.id.drawerParamsBody)

        val baseTopMain = Ui.dim(this, R.dimen.page_pad_top)
        val baseTopDrawer = Ui.dim(this, R.dimen.space_3)
        val baseChatBottom = Ui.dim(this, R.dimen.chat_pad_bottom)
        val baseDrawerBottom = Ui.dim(this, R.dimen.space_4)
        val baseSubBodyBottom = Ui.dim(this, R.dimen.space_8)
        val bottomDropTrim = Ui.dp(this, 10f)

        ViewCompat.setOnApplyWindowInsetsListener(drawerLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            appBar.updatePadding(top = baseTopMain + sys.top)
            rvChat.updatePadding(bottom = baseChatBottom + (sys.bottom - bottomDropTrim).coerceAtLeast(0))
            bottomControls.updatePadding(bottom = (sys.bottom - bottomDropTrim).coerceAtLeast(0))

            drawerHistoryHeader.updatePadding(top = baseTopDrawer + sys.top)
            rvSessions.updatePadding(bottom = baseDrawerBottom + sys.bottom)
            drawerOverviewHeader.updatePadding(top = baseTopDrawer + sys.top)
            drawerModelsHeader.updatePadding(top = baseTopDrawer + sys.top)
            drawerParamsHeader.updatePadding(top = baseTopDrawer + sys.top)
            drawerBottomBar.updatePadding(bottom = baseDrawerBottom + sys.bottom)
            drawerModelsBody.updatePadding(bottom = baseSubBodyBottom + bars.bottom)
            drawerParamsBody.updatePadding(bottom = baseSubBodyBottom + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(drawerLayout)
    }

    // ══════════════════════ 按钮与交互绑定 ══════════════════════

    private fun bindActions() {
        findViewById<ImageButton>(R.id.btnOpenHistory).setOnClickListener {
            persistCurrentSession()
            refreshHistoryList()
            drawerLayout.openDrawer(GravityCompat.START)
        }
        findViewById<ImageButton>(R.id.btnCloseHistory).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
        }
        findViewById<View>(R.id.btnNewSession).setOnClickListener {
            startNewSession()
        }
        findViewById<ImageButton>(R.id.btnOverlayTop).setOnClickListener {
            toggleFloatingOverlay()
        }
        findViewById<ImageButton>(R.id.btnExportTop).setOnClickListener {
            showTopExportMenu()
        }
        findViewById<ImageButton>(R.id.btnOpenDrawer).setOnClickListener {
            drawerLayout.openDrawer(GravityCompat.END)
        }
        findViewById<ImageButton>(R.id.btnCloseDrawer).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.END)
        }
        findViewById<View>(R.id.rowOverviewModels).setOnClickListener {
            openDrawerSubpage(DRAWER_MODELS)
        }
        findViewById<View>(R.id.rowOverviewTranslate).setOnClickListener {
            openDrawerSubpage(DRAWER_PARAMS, scrollToVad = false)
        }
        findViewById<View>(R.id.cardOverviewParams).setOnClickListener {
            openDrawerSubpage(DRAWER_PARAMS, scrollToVad = true)
        }
        findViewById<ImageButton>(R.id.btnBackFromModels).setOnClickListener {
            backToDrawerOverview()
        }
        findViewById<ImageButton>(R.id.btnBackFromParams).setOnClickListener {
            backToDrawerOverview()
        }

        // 识别四档与翻译三档滑块（总览与子页双向同步）
        sliderOverviewAsr.onIndexSelected = { idx -> onAsrTierPicked(AsrTier.fromIndex(idx)) }
        sliderAsrTier.onIndexSelected = { idx -> onAsrTierPicked(AsrTier.fromIndex(idx)) }
        btnOverviewAsrDownload.setOnClickListener { onAsrTierCtaClicked() }
        btnAsrTierDownload.setOnClickListener { onAsrTierCtaClicked() }

        sliderOverviewTx.onIndexSelected = { idx -> onTranslateTierPicked(TranslateTier.fromIndex(idx)) }
        sliderTxTier.onIndexSelected = { idx -> onTranslateTierPicked(TranslateTier.fromIndex(idx)) }

        rowToggleLocalModels.setOnClickListener {
            val showing = containerLocalModels.visibility == View.VISIBLE
            containerLocalModels.visibility = if (showing) View.GONE else View.VISIBLE
            tvToggleLocalModels.text = if (showing) "管理本地模型文件 ▾" else "收起本地模型文件 ▴"
            if (!showing) inlineModels.refresh()
        }
        btnToggleRawEngine.setOnClickListener {
            val showing = boxRawEngine.visibility == View.VISIBLE
            boxRawEngine.visibility = if (showing) View.GONE else View.VISIBLE
            btnToggleRawEngine.text = if (showing) "高级：指定底层引擎 ▾" else "收起底层引擎选项 ▴"
        }

        // 底部唯一录音键
        btnRecord.setOnClickListener { onRecordButtonClicked() }

        // 双语双按钮（仅双语且 DUAL_BUTTON 时显示）
        btnSpeakA.setOnClickListener { selectSpeakerSide(SpeakerSide.A) }
        btnSpeakB.setOnClickListener { selectSpeakerSide(SpeakerSide.B) }
        btnBiPairPill.setOnClickListener { showBilingualPairDialog() }
        btnMoreLang.setOnClickListener { showLanguagePickerDialog() }

        // 输入源分段切换
        segMic.setOnClickListener { selectInputSource(InputSource.MIC) }
        segFile.setOnClickListener { selectInputSource(InputSource.FILE) }
        segSystem.setOnClickListener { selectInputSource(InputSource.SYSTEM) }

        findViewById<View>(R.id.btnSample).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.END)
            startSample()
        }
        findViewById<View>(R.id.btnPickFile).setOnClickListener {
            selectInputSource(InputSource.FILE)
            drawerLayout.closeDrawer(GravityCompat.END)
            pickAudioFile()
        }
        findViewById<View>(R.id.btnRescanModels).setOnClickListener {
            refreshDeviceProfileSummary()
            inlineModels.refresh()
            updateModelCard()
            toast("已重新扫描模型目录")
        }
        findViewById<View>(R.id.btnImportOfflinePack).setOnClickListener {
            pickOfflinePackFile()
        }
        findViewById<View>(R.id.btnDeviceCheck).setOnClickListener {
            val report = DeviceProbe.probe(this, models.root)
            deviceReport = report
            refreshDeviceProfileSummary()
            importController.showDeviceHealthDialog(report)
        }
        refreshDeviceProfileSummary()

        btnTestGemini.setOnClickListener { testGemini() }
        findViewById<Button>(R.id.btnClearAll).setOnClickListener { confirmClearFinals() }
    }

    private fun selectInputSource(src: InputSource) {
        selectedSource = src
        updateInputSourceUi()
        updateOverviewSummaries()
    }

    private fun updateInputSourceUi() {
        val segs = listOf(segMic to InputSource.MIC, segFile to InputSource.FILE, segSystem to InputSource.SYSTEM)
        for ((tv, s) in segs) {
            val active = selectedSource == s
            tv.setBackgroundResource(if (active) R.drawable.bg_pill_obsidian else 0)
            tv.setTextColor(Ui.color(this, if (active) R.color.on_obsidian else R.color.text_secondary))
        }
        divSeg1.visibility = if (selectedSource == InputSource.MIC || selectedSource == InputSource.FILE) View.INVISIBLE else View.VISIBLE
        divSeg2.visibility = if (selectedSource == InputSource.FILE || selectedSource == InputSource.SYSTEM) View.INVISIBLE else View.VISIBLE
        boxFileOptions.visibility = if (selectedSource == InputSource.FILE) View.VISIBLE else View.GONE
    }

    private fun sourceShortLabel(): String = when (selectedSource) {
        InputSource.MIC -> "麦克风"
        InputSource.FILE -> "文件"
        InputSource.SYSTEM -> "内录"
    }

    private fun onRecordButtonClicked() {
        if (isCaptureActive()) {
            // 停止录音并定稿当前草稿句
            pipeline?.flush()
            stopAllSources(keepPendingDraft = currentDraftText.isNotBlank())
            return
        }
        when (selectedSource) {
            InputSource.MIC -> toggleMic()
            InputSource.FILE -> pickAudioFile()
            InputSource.SYSTEM -> openSystemCapture()
        }
    }

    private fun isCaptureActive(): Boolean =
        mic?.isRunning == true || playback?.isRunning == true || fileStreamingActive

    // ══════════════════════ 动态芯片（语言与线程） ══════════════════════

    private fun buildLangChips() {
        rowLangQuick.removeAllViews()
        val s = settings
        val canLock = s.model.lockedLanguages
        val optionalLock = s.kind == ModelKind.WHISPER

        // 1. 开启双语对话时，单语输出语言设置被双语对覆盖，隐藏锁定开关与语种芯片
        if (s.bilingualMode) {
            rowLangLockHeader.visibility = View.GONE
            rowLangQuick.visibility = View.GONE
            rowMoreLang.visibility = View.GONE
            tvLangNote.visibility = View.VISIBLE
            tvLangNote.text = "双语双向对话已开启（${langNameOnly(s.bilingualLangA)} ⇄ ${langNameOnly(s.bilingualLangB)}），此处单语输出设置暂不生效"
            return
        }

        // 2. 不支持锁语言的模型（Qwen3 / Zipformer / 云端识别）：彻底隐藏锁定开关与语种芯片
        if (!canLock) {
            rowLangLockHeader.visibility = View.GONE
            rowLangQuick.visibility = View.GONE
            rowMoreLang.visibility = View.GONE
            tvLangNote.visibility = View.VISIBLE
            tvLangNote.text = s.langDecision.note
            return
        }

        // 3. 强制锁语言的模型（Cohere / Canary）：隐藏无效开关，直接选语种；Whisper 保留开关
        rowLangLockHeader.visibility = View.VISIBLE
        if (optionalLock) {
            tvLangLockTitle.text = "锁定输出语言"
            swLangLock.visibility = View.VISIBLE
            swLangLock.isEnabled = true
        } else {
            tvLangLockTitle.text = "输出语言（当前档位需指定）"
            swLangLock.visibility = View.GONE
        }

        if (optionalLock && !s.languageLock) {
            rowLangQuick.visibility = View.GONE
            rowMoreLang.visibility = View.GONE
            tvLangNote.visibility = View.VISIBLE
            tvLangNote.text = s.langDecision.note
            return
        }

        val allLangs = LangPolicy.langsFor(s.kind)
        val quick = LangPolicy.quickFor(s.kind)
        if (quick.isEmpty()) {
            rowLangQuick.visibility = View.GONE
            rowMoreLang.visibility = View.GONE
            return
        }
        rowLangQuick.visibility = View.VISIBLE
        rowMoreLang.visibility = if (allLangs.size > quick.size) View.VISIBLE else View.GONE
        val effectiveSelectedLang = if (optionalLock) s.language else s.langDecision.language
        val isExtraSelected = effectiveSelectedLang !in quick && effectiveSelectedLang in allLangs
        btnMoreLang.text = if (isExtraSelected) "已选：${LangPolicy.label(effectiveSelectedLang)} ▾" else "更多语种 ▾"
        btnMoreLang.setTextColor(Ui.color(this, if (isExtraSelected) R.color.text_primary else R.color.text_muted))

        val d = s.langDecision
        val showFallbackNote = d.language.isNotBlank() && d.language != s.language
        tvLangNote.text = d.note
        tvLangNote.visibility = if (showFallbackNote) View.VISIBLE else View.GONE

        val gap = Ui.dim(this, R.dimen.chip_gap)
        quick.forEachIndexed { idx, code ->
            val selected = effectiveSelectedLang == code
            val nameOnly = langNameOnly(code)
            val chipBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundResource(if (selected) R.drawable.bg_pill_rect_obsidian else R.drawable.bg_pill_rect_muted)
                isClickable = true
                isFocusable = true
                Ui.pad(this, 6, 8, 6, 8)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = gap
                }
                setOnClickListener {
                    settings = settings.copy(language = code, languageLock = true).sanitized()
                    saveSettings()
                    applySettingsToUi()
                    onLanguageChanged()
                }
            }
            chipBox.addView(TextView(this).apply {
                text = nameOnly
                Ui.textSize(this, R.dimen.fs_body_s)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.color(this@MainActivity, if (selected) R.color.on_obsidian else R.color.text_primary))
                maxLines = 1
            })
            chipBox.addView(TextView(this).apply {
                text = code
                Ui.textSize(this, R.dimen.fs_micro)
                setTextColor(Ui.color(this@MainActivity, if (selected) R.color.on_obsidian else R.color.text_muted))
                alpha = if (selected) 0.78f else 1f
                maxLines = 1
            })
            rowLangQuick.addView(chipBox)
        }
    }

    private fun buildThreadChips() {
        rowThreads.removeAllViews()
        val gap = Ui.dim(this, R.dimen.chip_gap)
        val list = listOf(1, 2, 4, 6, 8)
        list.forEachIndexed { idx, t ->
            val selected = settings.threads == t
            val tv = TextView(this).apply {
                text = "$t"
                contentDescription = "${t} 线程"
                gravity = Gravity.CENTER
                maxLines = 1
                isSingleLine = true
                Ui.textSize(this, R.dimen.fs_body_s)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                setBackgroundResource(if (selected) R.drawable.bg_pill_rect_obsidian else R.drawable.bg_pill_rect_muted)
                setTextColor(Ui.color(this@MainActivity, if (selected) R.color.on_obsidian else R.color.text_primary))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, Ui.dim(this@MainActivity, R.dimen.chip_h), 1f).apply {
                    if (idx > 0) marginStart = gap
                }
                setOnClickListener {
                    settings = settings.copy(threads = t).sanitized()
                    saveSettings()
                    buildThreadChips()
                    updateOverviewSummaries()
                    reloadModel()
                }
            }
            rowThreads.addView(tv)
        }
    }

    // ══════════════════════ 参数监听器绑定 ══════════════════════

    private fun bindSettings() {
        swRolling.setOnCheckedChangeListener { _, v ->
            if (syncingUi) return@setOnCheckedChangeListener
            settings = settings.copy(rollingPreview = v)
            saveSettings()
            updateOverviewSummaries()
            reloadModel()
        }
        swDiarization.setOnCheckedChangeListener { _, v ->
            if (syncingUi) return@setOnCheckedChangeListener
            settings = settings.copy(diarizationEnabled = v).sanitized()
            saveSettings()
            updateDiarizationUi()
            if (v && !DiarizationModels.isInstalled(models.root)) {
                toast("点击下方「一键下载分离模型（~${DiarizationDownload.TOTAL_APPROX_MB} MB）」即可启用")
            }
        }
        btnDiarizationAction.setOnClickListener {
            onDiarizationActionClick()
        }
        spDiarizationClusters.onItemSelectedListener = object : SimpleItemSelected() {
            override fun onSelected(position: Int) {
                if (syncingUi) return
                val count = diarizationClusterValues.getOrElse(position) { 0 }
                if (count != settings.diarizationNumClusters) {
                    settings = settings.copy(diarizationNumClusters = count).sanitized()
                    saveSettings()
                    updateDiarizationUi()
                }
            }
        }
        sbPreview.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (syncingUi) return
                settings = settings.copy(previewIntervalMs = 200 + p * 100).sanitized()
                tvPreviewVal.text = "${settings.previewIntervalMs} ms"
                if (fromUser) {
                    saveSettings()
                    updateOverviewSummaries()
                }
            }
            override fun onStopTrackingChange() { reloadModel() }
        })
        sbVadThr.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (syncingUi) return
                settings = settings.copy(vadThreshold = 0.1f + p / 100f).sanitized()
                tvVadThrVal.text = String.format(Locale.US, "%.2f", settings.vadThreshold)
                if (fromUser) {
                    saveSettings()
                    updateOverviewSummaries()
                }
            }
            override fun onStopTrackingChange() { reloadModel() }
        })
        sbVadSil.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (syncingUi) return
                settings = settings.copy(vadMinSilence = 0.2f + p / 100f).sanitized()
                tvVadSilVal.text = String.format(Locale.US, "%.2f s", settings.vadMinSilence)
                if (fromUser) {
                    saveSettings()
                    updateOverviewSummaries()
                }
            }
            override fun onStopTrackingChange() { reloadModel() }
        })
        sbVadMax.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (syncingUi) return
                settings = settings.copy(vadMaxSpeech = 5f + p / 10f).sanitized()
                tvVadMaxVal.text = "${settings.vadMaxSpeech.toInt()} s"
                if (fromUser) {
                    saveSettings()
                    updateOverviewSummaries()
                }
            }
            override fun onStopTrackingChange() { reloadModel() }
        })
        sbCtx.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (syncingUi) return
                settings = settings.copy(contextSentences = p)
                tvCtxVal.text = "$p 句"
                if (fromUser) {
                    saveSettings()
                    updateOverviewSummaries()
                }
            }
        })
        swLangLock.setOnCheckedChangeListener { _, v ->
            if (syncingUi) return@setOnCheckedChangeListener
            settings = settings.copy(languageLock = v).sanitized()
            saveSettings()
            applySettingsToUi()
            onLanguageChanged()
        }
        etPrompt.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) applyPrompt()
        }

        val handleAutoTranslateToggle: (Switch, Boolean) -> Unit = { sw, v ->
            if (!syncingUi) {
                if (v && needsCloudConsent()) {
                    requestCloudConsent { accepted ->
                        if (accepted) {
                            settings = settings.copy(autoTranslate = true)
                            saveSettings()
                            syncTranslateSwitches(true)
                            updateOverviewSummaries()
                        } else {
                            syncTranslateSwitches(false)
                        }
                    }
                } else {
                    settings = settings.copy(autoTranslate = v)
                    saveSettings()
                    syncTranslateSwitches(v)
                    updateOverviewSummaries()
                }
            }
        }
        swAutoTranslate.setOnCheckedChangeListener { _, v -> handleAutoTranslateToggle(swAutoTranslate, v) }
        swOverviewTranslate.setOnCheckedChangeListener { _, v -> handleAutoTranslateToggle(swOverviewTranslate, v) }

        swBilingual.setOnCheckedChangeListener { _, v ->
            if (syncingUi) return@setOnCheckedChangeListener
            if (v && needsCloudConsent()) {
                requestCloudConsent { accepted ->
                    if (accepted) {
                        onBilingualModeChanged(true)
                    } else {
                        syncingUi = true
                        swBilingual.isChecked = false
                        syncingUi = false
                    }
                }
                return@setOnCheckedChangeListener
            }
            onBilingualModeChanged(v)
        }

        spEngine.onItemSelectedListener = object : SimpleItemSelected() {
            override fun onSelected(pos: Int) {
                if (syncingUi || suppressEnginePick) return
                val picked = engineIds.getOrNull(pos) ?: return
                if (picked != settings.translateEngine && (settings.autoTranslate || settings.bilingualMode) &&
                    needsCloudConsent(picked)
                ) {
                    requestCloudConsent { accepted ->
                        if (accepted) applyEngine(picked) else revertEngineSelection()
                    }
                    return
                }
                applyEngine(picked)
            }
        }
        spTarget.onItemSelectedListener = object : SimpleItemSelected() {
            override fun onSelected(pos: Int) {
                if (syncingUi) return
                settings = settings.copy(targetLang = targetCodes[pos])
                saveSettings()
                updateOverviewSummaries()
            }
        }
        spGeminiModel.onItemSelectedListener = object : SimpleItemSelected() {
            override fun onSelected(pos: Int) {
                if (syncingUi) return
                settings = settings.copy(geminiModel = Gemini.MODELS[pos])
                saveSettings()
                updateOverviewSummaries()
            }
        }
        etKey.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitKeyInput()
        }
        etProxy.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitProxyInput()
        }
    }

    private fun syncTranslateSwitches(checked: Boolean) {
        syncingUi = true
        swAutoTranslate.isChecked = checked
        swOverviewTranslate.isChecked = checked
        syncingUi = false
    }

    private fun commitPendingTextInputs() {
        applyPrompt()
        commitKeyInput()
        commitProxyInput()
    }

    private fun commitKeyInput() {
        val raw = etKey.text.toString().trim()
        if (raw != prefs.geminiKey) {
            prefs.geminiKey = raw
            updateTranslateStatusUi()
            if (settings.model.isCloud) {
                if (prefs.hasKey()) setState("云端就绪", Ui.Tone.OK) else setState("需填 Key", Ui.Tone.WARN)
            }
            updateTierSlidersUi()
        }
    }

    private fun commitProxyInput() {
        val raw = etProxy.text.toString().trim()
        if (raw != settings.proxyUrl) {
            settings = settings.copy(proxyUrl = raw)
            saveSettings()
        }
    }

    private fun applyPrompt() {
        val p = etPrompt.text.toString()
        if (p != settings.prompt) {
            settings = settings.copy(prompt = p)
            saveSettings()
            onPromptChanged()
        }
    }

    private fun saveSettings() {
        prefs.settings = settings
    }

    // ══════════════════════ 翻译引擎与隐私确认 ══════════════════════

    private fun applyEngine(picked: String) {
        settings = settings.copy(translateEngine = picked)
        saveSettings()
        updateTranslateVisibility()
        updateTranslateStatusUi()
        updateOverviewSummaries()
    }

    private fun updateTranslateVisibility() {
        val engineId = FreeTranslateParse.normalize(settings.translateEngine)
        val isGemini = FreeTranslateParse.needsKey(engineId)
        val isLocal = FreeTranslateParse.isLocal(engineId)
        val isCloudAsr = settings.model.isCloud
        val needsGemini = isGemini || isCloudAsr
        val needsCloudNet = !isLocal || isCloudAsr

        rowTargetLang.visibility = if (settings.bilingualMode) View.GONE else View.VISIBLE
        rowGeminiModel.visibility = if (needsGemini) View.VISIBLE else View.GONE
        boxContextSlider.visibility = if (isGemini) View.VISIBLE else View.GONE
        boxApiKey.visibility = if (needsGemini) View.VISIBLE else View.GONE
        boxCloudTest.visibility = if (needsCloudNet) View.VISIBLE else View.GONE
        boxProxy.visibility = if (needsCloudNet) View.VISIBLE else View.GONE
        boxRollingPreview.visibility = if (isCloudAsr) View.GONE else View.VISIBLE
        tvCloudVadNote.visibility = if (isCloudAsr) View.VISIBLE else View.GONE
    }

    private fun updateTranslateStatusUi() {
        val engineId = FreeTranslateParse.normalize(settings.translateEngine)
        val isGemini = FreeTranslateParse.needsKey(engineId)
        val isLocal = FreeTranslateParse.isLocal(engineId)

        if (isLocal) {
            val mt = OrtMt.Engine.of(if (engineId == FreeTranslateParse.LOCAL_OPUS) "opus" else "nllb")
            val installed = ortMt.isInstalled(mt)
            val sizeMb = if (installed) ortMt.requiredBytes(mt) / 1048576 else 0
            if (installed) {
                Ui.statusWithNote(tvGeminiState, "本地模型已就位 $sizeMb MB", FreeTranslateParse.hint(engineId), Ui.Tone.OK)
            } else {
                Ui.statusWithNote(
                    tvGeminiState,
                    "本地模型未安装",
                    "把电脑上 models/onnx/ 推送到 Android/data/$packageName/files/models/onnx/",
                    Ui.Tone.WARN
                )
            }
        } else if (isGemini) {
            val dirDesc = if (settings.bilingualMode) {
                "${langNameOnly(settings.bilingualLangA)} ⇄ ${langNameOnly(settings.bilingualLangB)}"
            } else {
                "→ ${Gemini.targetName(settings.targetLang)}"
            }
            if (prefs.hasKey()) {
                setTestPill(Ui.Tone.OK, "正常 · 测试")
                tvGeminiState.text = "Key：${prefs.maskedKey()} · ${settings.geminiModel} · $dirDesc"
            } else {
                setTestPill(Ui.Tone.WARN, "未填 Key · 测试")
                tvGeminiState.text = "填写 Gemini API Key 后可同时做上下文纠错与翻译"
            }
            tvGeminiState.setTextColor(Ui.color(this, R.color.text_muted))
        } else {
            val dirDesc = if (settings.bilingualMode) {
                "${langNameOnly(settings.bilingualLangA)} ⇄ ${langNameOnly(settings.bilingualLangB)}"
            } else {
                "→ ${Gemini.targetName(settings.targetLang)}"
            }
            setTestPill(Ui.Tone.OK, "正常 · 测试")
            tvGeminiState.text = "${FreeTranslateParse.hint(engineId)} · $dirDesc"
            tvGeminiState.setTextColor(Ui.color(this, R.color.text_muted))
        }
    }

    private fun setTestPill(tone: Ui.Tone, label: String) {
        tvTestPill.text = label
        when (tone) {
            Ui.Tone.OK -> {
                btnTestGemini.setBackgroundResource(R.drawable.bg_pill_ready)
                dotTranslateStatus.setBackgroundResource(R.drawable.bg_dot_ready)
                tvTestPill.setTextColor(Ui.color(this, R.color.status_ready))
            }
            Ui.Tone.ERR -> {
                btnTestGemini.setBackgroundResource(R.drawable.bg_pill_warning)
                dotTranslateStatus.setBackgroundResource(R.drawable.bg_dot_warning)
                tvTestPill.setTextColor(Ui.color(this, R.color.status_warning))
            }
            Ui.Tone.WARN, Ui.Tone.ACCENT -> {
                btnTestGemini.setBackgroundResource(R.drawable.bg_pill_loading)
                dotTranslateStatus.setBackgroundResource(R.drawable.bg_dot_loading)
                tvTestPill.setTextColor(Ui.color(this, R.color.status_loading))
            }
            Ui.Tone.NEUTRAL -> {
                btnTestGemini.setBackgroundResource(R.drawable.bg_pill_muted)
                dotTranslateStatus.setBackgroundResource(R.drawable.bg_dot_muted)
                tvTestPill.setTextColor(Ui.color(this, R.color.text_muted))
            }
        }
    }

    private fun revertEngineSelection() {
        suppressEnginePick = true
        spEngine.setSelection(
            engineIds.indexOf(FreeTranslateParse.normalize(settings.translateEngine)).coerceAtLeast(0),
            false
        )
        suppressEnginePick = false
    }

    private fun needsCloudConsent(engineId: String = settings.translateEngine): Boolean {
        val id = FreeTranslateParse.normalize(engineId)
        return !FreeTranslateParse.isLocal(id) && !prefs.cloudTranslateConsented
    }

    private fun requestCloudAsrConsent(onResult: (Boolean) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("开启云端线上语音识别？")
            .setMessage(
                "云端识别会将您说出的语音片段（经本地 VAD 切句后）上传至 Gemini 服务器完成转写，不占用本机存储与大内存。\n\n" +
                    "使用条件：需要联网并填写 Gemini API Key（可在工作台「翻译与参数」中配置，支持自定义代理）。\n\n" +
                    "想保持纯离线：把识别档位滑回「轻量 / 多语 / 精听」即可。"
            )
            .setPositiveButton("同意并启用") { _, _ ->
                prefs.cloudAsrConsented = true
                onResult(true)
            }
            .setNegativeButton("取消") { _, _ -> onResult(false) }
            .setOnCancelListener { onResult(false) }
            .show()
    }

    private fun requestCloudConsent(onResult: (Boolean) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("开启云端翻译？")
            .setMessage(
                "开启云端翻译会将转写文本发送至所选云端服务商（音频本身不上传）。\n\n" +
                    "当前引擎：${FreeTranslateParse.label(settings.translateEngine)}\n" +
                    "发送内容：只发送识别出的文字，麦克风 / 导入文件 / 系统内录的音频始终留在本机。\n\n" +
                    "想全程离线：把翻译引擎换成「本地 OPUS-MT」或「本地 NLLB-600M」，或保持自动翻译关闭。"
            )
            .setPositiveButton("同意并继续") { _, _ ->
                prefs.cloudTranslateConsented = true
                onResult(true)
            }
            .setNegativeButton("取消") { _, _ -> onResult(false) }
            .setOnCancelListener { onResult(false) }
            .show()
    }

    // ══════════════════════ 状态与总览摘要 ══════════════════════

    private fun setState(text: String, tone: Ui.Tone = Ui.Tone.NEUTRAL) {
        tvDrawerStatus.text = text
        val (dotRes, pillRes, textColorRes) = when (tone) {
            Ui.Tone.OK -> Triple(R.drawable.bg_dot_ready, R.drawable.bg_pill_ready, R.color.status_ready)
            Ui.Tone.WARN, Ui.Tone.ACCENT -> Triple(R.drawable.bg_dot_loading, R.drawable.bg_pill_loading, R.color.status_loading)
            Ui.Tone.ERR -> Triple(R.drawable.bg_dot_warning, R.drawable.bg_pill_warning, R.color.status_warning)
            Ui.Tone.NEUTRAL -> Triple(R.drawable.bg_dot_muted, R.drawable.bg_pill_muted, R.color.text_muted)
        }
        dotModelStatus.setBackgroundResource(dotRes)
        dotDrawerStatus.setBackgroundResource(dotRes)
        pillDrawerStatus.setBackgroundResource(pillRes)
        tvDrawerStatus.setTextColor(Ui.color(this, textColorRes))
    }

    private fun displayModelTitle(spec: ModelSpec): String = when (spec.id) {
        "canary-180m" -> "Canary-180M"
        "whisper-turbo" -> "Whisper-Large-v3"
        "qwen3-asr" -> "Qwen3-ASR"
        "cohere-2b" -> "Cohere-Transcribe"
        "zipformer-stream" -> "Zipformer-流式"
        else -> spec.short
    }

    private fun langNameOnly(code: String): String =
        LangPolicy.label(code).substringBefore(' ').ifBlank { code }

    private fun langPairBadge(a: String, b: String): String =
        "${langNameOnly(a)} ${a.uppercase(Locale.US)} ⇄ ${langNameOnly(b)} ${b.uppercase(Locale.US)}"

    private fun updateModelCard() {
        val s = settings
        val spec = s.model
        val langSub = when {
            s.bilingualMode -> "${langNameOnly(s.bilingualLangA)} ⇄ ${langNameOnly(s.bilingualLangB)}"
            !spec.lockedLanguages -> "自动检测"
            s.langDecision.language.isBlank() -> "自动检测"
            else -> langNameOnly(s.langDecision.language)
        }
        val asrTier = TierPreset.asrTierOf(s.modelId)
        tvSubtitle.text = "${TierPreset.asrTitle(asrTier)} · $langSub"

        val supportsPrompt = spec.promptSupport != "none" || FreeTranslateParse.usesContext(s.translateEngine)
        boxPrompt.alpha = if (supportsPrompt) 1f else 0.5f
        tvPromptSupport.text = when {
            spec.isCloud -> "云端识别支持术语/人名提示词，并同步用于 AI 精译上下文"
            spec.promptSupport == "full" -> "支持本地热词（即时生效）与云端上下文"
            spec.promptSupport == "partial" -> "支持本地热词（改后自动重载）与云端上下文"
            else -> "该档位不支持本地热词，仅用于 AI 精译上下文"
        }
        boxThreads.visibility = if (spec.isCloud) View.GONE else View.VISIBLE
        updateOverviewSummaries()
        updateTierSlidersUi()
        inlineModels.refresh()
    }

    private fun updateOverviewSummaries() {
        val s = settings
        val langShort = when {
            s.bilingualMode -> "${langNameOnly(s.bilingualLangA)} ⇄ ${langNameOnly(s.bilingualLangB)}"
            !s.model.lockedLanguages || s.langDecision.language.isBlank() -> "自动"
            else -> "${langNameOnly(s.langDecision.language)} ${s.langDecision.language.uppercase(Locale.US)}"
        }
        tvOverviewModelSub.text = if (s.model.isCloud) {
            "${sourceShortLabel()} · $langShort · 云端推理"
        } else {
            "${sourceShortLabel()} · $langShort · ${s.threads} 线程"
        }

        val txTier = TierPreset.translateTierOf(s.translateEngine)
        val tgtName = if (s.bilingualMode) {
            "${langNameOnly(s.bilingualLangA)} ⇄ ${langNameOnly(s.bilingualLangB)}"
        } else {
            Gemini.targetName(s.targetLang)
        }
        tvOverviewTranslateSub.text = if (FreeTranslateParse.usesContext(s.translateEngine)) {
            "${TierPreset.translateTitle(txTier)} · $tgtName · 上下文 ${s.contextSentences} 句"
        } else {
            "${TierPreset.translateTitle(txTier)} · $tgtName"
        }

        val draftTag = when {
            s.model.isCloud -> "云端整句"
            s.rollingPreview -> "边说边刷"
            else -> "仅定稿"
        }
        tvOverviewParamsSub.text = String.format(
            Locale.US,
            "%s · VAD %.2f · 停顿 %.2fs",
            draftTag,
            s.vadThreshold,
            s.vadMinSilence
        )
        btnBiPairPill.text = langPairBadge(s.bilingualLangA, s.bilingualLangB)
    }

    // ══════════════════════ 识别（四档）/ 翻译（三档）滑块 ══════════════════════

    private fun updateTierSlidersUi() {
        val activeAsrTier = pendingAsrTier ?: TierPreset.asrTierOf(settings.modelId)
        val targetSpec = ModelSpecs.byId(TierPreset.asrModelId(activeAsrTier))
        val isCloudTier = targetSpec.isCloud
        val installed = isCloudTier || models.status(targetSpec).state == ModelManager.State.READY
        if (pendingAsrTier != null && installed && settings.modelId == targetSpec.id) {
            pendingAsrTier = null
        }

        sliderOverviewAsr.setSelectedIndex(activeAsrTier.index, animate = false)
        sliderAsrTier.setSelectedIndex(activeAsrTier.index, animate = false)

        tvOverviewAsrBadge.text = when {
            isCloudTier -> if (prefs.hasKey()) TierPreset.asrTitle(activeAsrTier) else "${TierPreset.asrTitle(activeAsrTier)} · 需 Key"
            installed -> TierPreset.asrTitle(activeAsrTier)
            else -> "${TierPreset.asrTitle(activeAsrTier)} · 待下载"
        }

        val asrExtra = when {
            isCloudTier -> if (prefs.hasKey()) " · Key 已就绪" else " · 请先填写 Gemini API Key"
            else -> ""
        }
        val asrDesc = TierPreset.asrDescription(activeAsrTier) + asrExtra
        tvOverviewAsrDesc.text = asrDesc
        tvAsrTierDesc.text = asrDesc

        val downloading = !isCloudTier && pendingDownloadJob != null && pendingAsrTier == activeAsrTier
        val needCloudKeyCta = isCloudTier && !prefs.hasKey()
        val showCta = needCloudKeyCta || !installed
        val ctaText = when {
            needCloudKeyCta -> "前往填写 Gemini API Key"
            downloading -> btnOverviewAsrDownload.text.toString().ifBlank { "下载中…" }
            else -> "下载并启用「${TierPreset.asrTitle(activeAsrTier)}」（约 ${targetSpec.packedMb} MB）"
        }
        btnOverviewAsrDownload.visibility = if (showCta) View.VISIBLE else View.GONE
        btnAsrTierDownload.visibility = if (showCta) View.VISIBLE else View.GONE
        if (showCta && !downloading) {
            btnOverviewAsrDownload.text = ctaText
            btnAsrTierDownload.text = ctaText
        }

        val txTier = TierPreset.translateTierOf(settings.translateEngine)
        sliderOverviewTx.setSelectedIndex(txTier.index, animate = false)
        sliderTxTier.setSelectedIndex(txTier.index, animate = false)
        val txExtra = when (txTier) {
            TranslateTier.OFFLINE -> {
                val nllbReady = ortMt.isInstalled(OrtMt.Engine.NLLB)
                if (nllbReady) " · 本地模型已就绪" else " · 本地离线模型未安装"
            }
            TranslateTier.AI_POLISH -> if (prefs.hasKey()) " · Key 已就绪" else " · 请先填写 API Key"
            TranslateTier.FAST_CLOUD -> ""
        }
        val txDesc = TierPreset.translateDescription(txTier) + txExtra
        tvOverviewTxDesc.text = txDesc
        tvTxTierDesc.text = txDesc
    }

    private fun onAsrTierPicked(tier: AsrTier) {
        val targetId = TierPreset.asrModelId(tier)
        val spec = ModelSpecs.byId(targetId)
        if (spec.isCloud) {
            if (!prefs.cloudAsrConsented) {
                requestCloudAsrConsent { accepted ->
                    if (accepted) {
                        applyAsrModelSwitch(spec, tier)
                    } else {
                        updateTierSlidersUi()
                    }
                }
                return
            }
            applyAsrModelSwitch(spec, tier)
            return
        }
        val ready = models.status(spec).state == ModelManager.State.READY
        if (ready) {
            applyAsrModelSwitch(spec, tier)
        } else {
            pendingAsrTier = tier
            updateTierSlidersUi()
            toast("「${TierPreset.asrTitle(tier)}」尚未下载，请点击下方按钮下载启用")
        }
    }

    private fun applyAsrModelSwitch(spec: ModelSpec, tier: AsrTier) {
        pendingAsrTier = null
        if (settings.modelId != spec.id) {
            settings = settings.copy(modelId = spec.id).sanitized()
            saveSettings()
            applySettingsToUi()
            updateModelCard()
            reloadModel()
            toast("识别已切换至「${TierPreset.asrTitle(tier)}」")
        } else {
            updateTierSlidersUi()
        }
    }

    private fun onAsrTierCtaClicked() {
        val tier = pendingAsrTier ?: TierPreset.asrTierOf(settings.modelId)
        if (tier == AsrTier.CLOUD) {
            openDrawerSubpage(DRAWER_PARAMS, scrollToVad = false)
            scrollDrawerParams.post {
                etKey.requestFocus()
            }
            return
        }
        downloadPendingAsrTier()
    }

    private fun downloadPendingAsrTier() {
        val tier = pendingAsrTier ?: TierPreset.asrTierOf(settings.modelId)
        val spec = ModelSpecs.byId(TierPreset.asrModelId(tier))
        if (spec.isCloud) return
        if (models.status(spec).state == ModelManager.State.READY) {
            onAsrTierPicked(tier)
            return
        }
        if (pendingDownloadJob != null) {
            pendingDownloadJob?.cancel()
            pendingDownloadJob = null
            toast("已暂停下载")
            updateTierSlidersUi()
            return
        }
        btnOverviewAsrDownload.text = "准备下载…（点此取消）"
        btnAsrTierDownload.text = "准备下载…（点此取消）"
        pendingDownloadJob = models.download(
            spec = spec,
            onProgress = { dl, total, speed, stage ->
                val label = if (total > 0L) {
                    val pct = (dl * 100 / total).toInt().coerceIn(0, 100)
                    "$stage $pct% · $speed（点此取消）"
                } else {
                    "$stage（点此取消）"
                }
                runOnUiThread {
                    btnOverviewAsrDownload.text = label
                    btnAsrTierDownload.text = label
                }
            },
            onDone = { ok, msg ->
                runOnUiThread {
                    pendingDownloadJob = null
                    if (ok) {
                        pendingAsrTier = null
                        settings = settings.copy(modelId = spec.id).sanitized()
                        saveSettings()
                        applySettingsToUi()
                        updateModelCard()
                        reloadModel()
                        toast("「${TierPreset.asrTitle(tier)}」已就绪并启用")
                    } else {
                        updateTierSlidersUi()
                        if (msg.isNotBlank() && !msg.contains("取消")) toast("下载失败：$msg")
                    }
                }
            }
        ).start()
    }

    private fun onTranslateTierPicked(tier: TranslateTier) {
        val picked = if (tier == TranslateTier.OFFLINE) {
            when {
                ortMt.isInstalled(OrtMt.Engine.OPUS) && !ortMt.isInstalled(OrtMt.Engine.NLLB) ->
                    FreeTranslateParse.LOCAL_OPUS
                ortMt.isInstalled(OrtMt.Engine.NLLB) ->
                    FreeTranslateParse.LOCAL_NLLB
                else -> FreeTranslateParse.LOCAL_OPUS
            }
        } else {
            TierPreset.translateEngineId(tier)
        }
        if (picked == settings.translateEngine) {
            updateTierSlidersUi()
            return
        }
        if ((settings.autoTranslate || settings.bilingualMode) && needsCloudConsent(picked)) {
            requestCloudConsent { accepted ->
                if (accepted) {
                    applyEngine(picked)
                    updateTierSlidersUi()
                    toast("翻译已切换至「${TierPreset.translateTitle(tier)}」")
                } else {
                    updateTierSlidersUi()
                }
            }
            return
        }
        applyEngine(picked)
        suppressEnginePick = true
        spEngine.setSelection(engineIds.indexOf(picked).coerceAtLeast(0), false)
        suppressEnginePick = false
        updateTierSlidersUi()
        toast("翻译已切换至「${TierPreset.translateTitle(tier)}」")
    }

    private fun updateTelemetryFooter() {
        val parts = ArrayList<String>(3)
        if (lastInferText.isNotEmpty()) parts.add(lastInferText)
        if (lastRtfText.isNotEmpty()) parts.add(lastRtfText)
        parts.add(lastRssText)
        tvTelemetryFooter.text = parts.joinToString(" · ")
    }

    // ══════════════════════ 首次启动引导 ══════════════════════

    private fun showOnboarding(initialHasReadyModel: Boolean = false) {
        if (onboarding == null) {
            onboarding = OnboardingDialogController(
                activity = this,
                models = models,
                onApplyPresetAndLoad = { preset, onLoaded ->
                    settings = OnboardingFlow.applyPreset(settings, preset)
                    saveSettings()
                    applySettingsToUi()
                    updateModelCard()
                    inlineModels.refresh()
                    reloadModel { ok -> onLoaded(ok) }
                },
                onRunSample = { startSample() },
                onStartSpeaking = { toggleMic() },
                onComplete = {
                    prefs.onboardingCompleted = true
                    updateModelCard()
                    inlineModels.refresh()
                },
                onToast = { msg -> toast(msg) },
                onImportPackClick = { pickOfflinePackFile() }
            )
        }
        onboarding?.show(initialHasReadyModel)
    }

    private fun refreshDeviceProfileSummary() {
        val report = deviceReport ?: DeviceProbe.probe(this, models.root).also { deviceReport = it }
        if (::tvDeviceProfileSummary.isInitialized) {
            tvDeviceProfileSummary.text =
                "本机体检：${report.summaryLine()}\n推荐离线包：${report.recommendedPack.fileName}"
        }
    }

    private fun extractIncomingPackUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val list = ArrayList<Uri>()
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { list += it }
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (u != null) list += u
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val arr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (arr != null) list.addAll(arr)
            }
        }
        return list
    }

    private fun pickOfflinePackFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(intent, REQ_IMPORT_PACK)
    }

    private fun onOfflinePackImported(res: YubiPack.ImportResult) {
        deviceReport = DeviceProbe.probe(this, models.root)
        refreshDeviceProfileSummary()
        inlineModels.refresh()

        var changed = false
        val report = deviceReport
        // 导入了语音识别模型：若当前模型尚未就绪，或刚导入了推荐模型，则自动切换并加载
        val importedAsr = res.importedAsrIds
        if (importedAsr.isNotEmpty()) {
            val currentReady = !settings.model.isCloud && models.status(settings.model).state == ModelManager.State.READY
            val chosenId = when {
                !currentReady -> importedAsr.firstOrNull { it == report?.recommendedAsrModelId } ?: importedAsr.first()
                else -> importedAsr.first()
            }
            if (!currentReady || settings.modelId != chosenId) {
                val recThreads = report?.recommendedThreads ?: settings.threads
                settings = settings.copy(modelId = chosenId, threads = recThreads).sanitized()
                changed = true
            }
        }

        // 导入了本地离线翻译（OPUS / NLLB）：如果当前处于离线档或未配置云端 Key，自动切到刚导入的合规离线引擎
        if (res.importedMtIds.isNotEmpty()) {
            val preferredMt = if (FreeTranslateParse.LOCAL_OPUS in res.importedMtIds) {
                FreeTranslateParse.LOCAL_OPUS
            } else {
                res.importedMtIds.first()
            }
            if (settings.translateEngine == FreeTranslateParse.LOCAL_NLLB && !ortMt.isInstalled(OrtMt.Engine.NLLB)) {
                settings = settings.copy(translateEngine = preferredMt).sanitized()
                changed = true
            } else if (!prefs.hasKey() && settings.translateEngine == FreeTranslateParse.GEMINI) {
                settings = settings.copy(translateEngine = preferredMt).sanitized()
                changed = true
            }
        }

        if (changed) {
            saveSettings()
            applySettingsToUi()
        }
        updateModelCard()
        toast(res.message)

        if (importedAsr.isNotEmpty()) {
            reloadModel { ok ->
                if (ok) {
                    onboarding?.advanceToSampleIfShowing()
                }
            }
        }
    }

    // ══════════════════════ 模型加载与管线 ══════════════════════

    private fun reloadModel(onResult: ((Boolean) -> Unit)? = null) {
        if (modelLoading) {
            onResult?.invoke(false)
            return
        }
        if (isCaptureActive()) {
            pipeline?.flush()
            stopAllSources(keepPendingDraft = false)
        }
        val s = settings
        if (s.model.isCloud) {
            // 切到云端识别时立即释放重型本地模型以回收内存，仅保留轻量的本地 Silero VAD 切句
            stopPipeline()
            engine.release()
            rebuildPipeline()
            if (prefs.hasKey()) {
                setState("云端就绪", Ui.Tone.OK)
            } else {
                setState("需填 Key", Ui.Tone.WARN)
            }
            updateModelCard()
            onResult?.invoke(true)
            return
        }
        if (models.status(s.model).state != ModelManager.State.READY) {
            updateModelCard()
            setState("未安装", Ui.Tone.WARN)
            onResult?.invoke(false)
            return
        }
        modelLoading = true
        val gen = ++modelLoadGen
        stopPipeline()
        setState("加载中", Ui.Tone.ACCENT)
        val loadLang = desiredEngineLanguage(s)
        android.util.Log.i("ASR", "load begin: ${s.modelId} threads=${s.threads} lang=$loadLang gen=$gen")
        modelLoadExecutor.execute {
            if (activityDestroyed || gen != modelLoadGen) return@execute
            val ok = try {
                engine.ensure(s.modelId, models.root, s.threads, loadLang, s.hotwords, assets)
            } catch (t: Throwable) {
                android.util.Log.e("ASR", "load failed", t)
                false
            }
            android.util.Log.i("ASR", "load done ok=$ok ms=${engine.loadMs} err=${engine.loadError} gen=$gen")
            if (activityDestroyed || gen != modelLoadGen) return@execute
            runOnUiThread {
                if (activityDestroyed || isFinishing || isDestroyed || gen != modelLoadGen) return@runOnUiThread
                modelLoading = false
                if (ok) {
                    setState("已就绪", Ui.Tone.OK)
                    rebuildPipeline()
                    if (autotest) startAutotest()
                } else {
                    setState("加载失败", Ui.Tone.ERR)
                    toast("模型加载失败：${engine.loadError ?: "未知错误"}")
                }
                updateModelCard()
                onResult?.invoke(ok)
            }
        }
    }

    private fun rebuildPipeline() {
        stopPipeline()
        val s = settings
        val vadPath = ensureVadAsset()
        val v = engine.makeVad(
            vadPath,
            s.vadThreshold,
            s.vadMinSilence,
            s.vadMinSpeech,
            s.vadMaxSpeech,
            null
        )
        vad = v
        pipeline = if (s.model.isCloud) {
            Pipeline(v, s, this) { samples, _ -> cloudAsr.transcribe(samples, settings) }.also { it.start() }
        } else {
            Pipeline(engine, v, s, this).also { it.start() }
        }
        syncBilingualPipelineOverride()
    }

    // ══════════════════════ 双语双向对话 ══════════════════════

    private fun desiredEngineLanguage(s: AsrSettings): String =
        BilingualRouter.effectiveEngineLanguage(
            kind = s.kind,
            bilingualMode = s.bilingualMode,
            activeSide = activeSpeakerSide,
            config = s.bilingualConfig,
            singleLang = s.language,
            singleLock = s.languageLock
        )

    private fun onBilingualModeChanged(enabled: Boolean) {
        settings = settings.copy(bilingualMode = enabled).sanitized()
        if (enabled && BilingualRouter.interactionFor(settings.kind) == BilingualInteraction.DUAL_BUTTON) {
            // 若当前默认侧不被模型支持（例如 Canary 的 zh），优先切到受支持的一侧并明确提示
            val curLang = if (activeSpeakerSide == SpeakerSide.A) settings.bilingualLangA else settings.bilingualLangB
            if (!BilingualRouter.isSideSupported(settings.kind, curLang)) {
                val otherSide = if (activeSpeakerSide == SpeakerSide.A) SpeakerSide.B else SpeakerSide.A
                val otherLang = if (otherSide == SpeakerSide.A) settings.bilingualLangA else settings.bilingualLangB
                if (BilingualRouter.isSideSupported(settings.kind, otherLang)) {
                    activeSpeakerSide = otherSide
                }
                BilingualRouter.modelWarning(settings.kind, settings.bilingualConfig)?.let { toast(it) }
            }
        }
        saveSettings()
        applySettingsToUi()
        updateModelCard()
        syncBilingualPipelineOverride(rebuildCanaryIfNeeded = true)
        if (isCaptureActive()) {
            chatAdapter.setDraft(buildDraftItem(currentDraftText, speaking = lastSpeaking == true))
        }
    }

    private fun selectSpeakerSide(side: SpeakerSide) {
        val s = settings
        val lang = if (side == SpeakerSide.A) s.bilingualLangA else s.bilingualLangB
        if (!BilingualRouter.isSideSupported(s.kind, lang)) {
            toast("${displayModelTitle(s.model)} 不支持 ${LangPolicy.label(lang)}，请切到 Cohere / Qwen3-ASR 或更换语言对")
            return
        }
        val changed = activeSpeakerSide != side
        activeSpeakerSide = side
        if (changed) {
            // 先用旧说话人/旧语种原子 flush 残留音频，再切到新语种，根治 A↔B 异步串台
            pipeline?.switchSpeaker(lang, side)
            currentDraftText = ""
            if (isCaptureActive()) {
                currentDraftWallTime = nowClock()
                chatAdapter.setDraft(buildDraftItem("", speaking = false))
            }
        } else {
            pipeline?.languageOverride = lang
            pipeline?.speakerSide = side
        }
        updateBilingualUi(s)
        syncBilingualPipelineOverride(rebuildCanaryIfNeeded = true)
        if (changed) toast("当前说话语种：${LangPolicy.label(lang)}")
    }

    private fun syncBilingualPipelineOverride(rebuildCanaryIfNeeded: Boolean = false) {
        val s = settings
        if (!s.bilingualMode) {
            pipeline?.languageOverride = null
            pipeline?.speakerSide = null
            if (rebuildCanaryIfNeeded && s.kind == ModelKind.CANARY && engine.ready && engine.language != s.engineLanguage) {
                Thread {
                    val ok = engine.ensure(s.modelId, models.root, s.threads, s.engineLanguage, s.hotwords, assets)
                    runOnUiThread {
                        if (ok) rebuildPipeline() else toast("Canary 恢复语种失败：${engine.loadError}")
                    }
                }.start()
            }
            return
        }
        val showDual = BilingualRouter.shouldShowDualButtons(s.kind, s.bilingualConfig)
        if (!showDual) {
            pipeline?.languageOverride = if (s.kind == ModelKind.WHISPER) "" else null
            pipeline?.speakerSide = null
            return
        }
        val activeLang = desiredEngineLanguage(s)
        pipeline?.languageOverride = activeLang
        pipeline?.speakerSide = activeSpeakerSide
        if (rebuildCanaryIfNeeded && s.kind == ModelKind.CANARY && activeLang in LangPolicy.CANARY_LANGS && engine.ready && engine.language != activeLang) {
            Thread {
                val ok = engine.ensure(s.modelId, models.root, s.threads, activeLang, s.hotwords, assets)
                runOnUiThread {
                    if (ok) rebuildPipeline() else toast("Canary 切语种失败：${engine.loadError}")
                }
            }.start()
        }
    }

    private fun updateBilingualUi(s: AsrSettings) {
        swBilingual.isChecked = s.bilingualMode
        btnBiPairPill.text = langPairBadge(s.bilingualLangA, s.bilingualLangB)

        val interaction = BilingualRouter.interactionFor(s.kind)
        val isDual = BilingualRouter.shouldShowDualButtons(s.kind, s.bilingualConfig)
        bilingualBar.visibility = if (isDual) View.VISIBLE else View.GONE
        if (::chatAdapter.isInitialized) {
            chatAdapter.showSpeakerPrefix = isDual
        }

        if (isDual) {
            btnSpeakA.text = "A · ${langNameOnly(s.bilingualLangA)}"
            btnSpeakB.text = "B · ${langNameOnly(s.bilingualLangB)}"
            val aActive = activeSpeakerSide == SpeakerSide.A
            val bActive = activeSpeakerSide == SpeakerSide.B
            btnSpeakA.setBackgroundResource(if (aActive) R.drawable.bg_pill_obsidian else R.drawable.bg_pill_muted_clickable)
            btnSpeakA.setTextColor(Ui.color(this, if (aActive) R.color.on_obsidian else R.color.text_primary))
            btnSpeakA.alpha = 1f
            btnSpeakB.setBackgroundResource(if (bActive) R.drawable.bg_pill_obsidian else R.drawable.bg_pill_muted_clickable)
            btnSpeakB.setTextColor(Ui.color(this, if (bActive) R.color.on_obsidian else R.color.text_primary))
            btnSpeakB.alpha = 1f
        }

        if (!s.bilingualMode) {
            tvBiHint.visibility = View.GONE
            return
        }
        val modelWarn = BilingualRouter.modelWarning(s.kind, s.bilingualConfig)
        tvBiHint.visibility = View.VISIBLE
        tvBiHint.text = when {
            modelWarn != null -> modelWarn
            isDual ->
                "双按钮模式：主界面底部点 A / B 切换说话人语种"
            interaction == BilingualInteraction.AUTO_DETECT ->
                "自动辨语：无需 A/B 按钮，持续收音并自动分辨 ${langNameOnly(s.bilingualLangA)} / ${langNameOnly(s.bilingualLangB)} 互译"
            else ->
                "当前档位不支持该双语对锁定，请切换多语自动、端侧精听或云端识别"
        }
        tvBiHint.setTextColor(Ui.color(this, if (modelWarn != null) R.color.status_loading else R.color.text_muted))
    }

    private fun showBilingualPairDialog() {
        val langs = LangPolicy.COHERE_LANGS
        val labels = langs.map { LangPolicy.label(it) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            Ui.pad(this, 20, 16, 20, 8)
        }
        val spA = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, R.layout.item_spinner_dropdown, labels)
            setSelection(langs.indexOf(settings.bilingualLangA).coerceAtLeast(0))
        }
        val spB = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, R.layout.item_spinner_dropdown, labels)
            setSelection(langs.indexOf(settings.bilingualLangB).coerceAtLeast(0))
        }
        box.addView(TextView(this).apply {
            text = "说话人 A 语种"
            setTextColor(Ui.color(this@MainActivity, R.color.text_muted))
            Ui.textSize(this, R.dimen.fs_caption)
        })
        box.addView(spA)
        box.addView(TextView(this).apply {
            text = "说话人 B 语种"
            setTextColor(Ui.color(this@MainActivity, R.color.text_muted))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dp(this@MainActivity, 12f), 0, 0)
        })
        box.addView(spB)

        AlertDialog.Builder(this)
            .setTitle("双向对话语言对")
            .setView(box)
            .setPositiveButton("确定") { _, _ ->
                val a = langs.getOrElse(spA.selectedItemPosition) { settings.bilingualLangA }
                val b = langs.getOrElse(spB.selectedItemPosition) { settings.bilingualLangB }
                onBilingualPairUpdated(a, b)
            }
            .setNeutralButton("互换 A ⇄ B") { _, _ ->
                onBilingualPairUpdated(settings.bilingualLangB, settings.bilingualLangA)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun onBilingualPairUpdated(langA: String, langB: String) {
        settings = settings.copy(bilingualLangA = langA, bilingualLangB = langB).sanitized()
        if (settings.bilingualMode && BilingualRouter.interactionFor(settings.kind) == BilingualInteraction.DUAL_BUTTON) {
            val curLang = if (activeSpeakerSide == SpeakerSide.A) settings.bilingualLangA else settings.bilingualLangB
            if (!BilingualRouter.isSideSupported(settings.kind, curLang)) {
                val otherSide = if (activeSpeakerSide == SpeakerSide.A) SpeakerSide.B else SpeakerSide.A
                val otherLang = if (otherSide == SpeakerSide.A) settings.bilingualLangA else settings.bilingualLangB
                if (BilingualRouter.isSideSupported(settings.kind, otherLang)) {
                    activeSpeakerSide = otherSide
                }
            }
        }
        saveSettings()
        applySettingsToUi()
        updateModelCard()
        if (settings.bilingualMode && BilingualRouter.interactionFor(settings.kind) == BilingualInteraction.DUAL_BUTTON) {
            val newLang = desiredEngineLanguage(settings)
            pipeline?.switchSpeaker(newLang, activeSpeakerSide)
            if (isCaptureActive()) {
                currentDraftText = ""
                currentDraftWallTime = nowClock()
                chatAdapter.setDraft(buildDraftItem("", speaking = false))
            }
        }
        syncBilingualPipelineOverride(rebuildCanaryIfNeeded = true)
    }

    private fun ensureVadAsset(): String {
        val out = File(filesDir, "silero_vad.onnx")
        if (!out.exists() || out.length() < 1000) {
            assets.open("silero_vad.onnx").use { input -> out.outputStream().use { input.copyTo(it) } }
        }
        return out.absolutePath
    }

    private fun onLanguageChanged() {
        updateModelCard()
        val s = settings
        if (engine.ready) {
            val loadLang = desiredEngineLanguage(s)
            Thread {
                val ok = engine.ensure(s.modelId, models.root, s.threads, loadLang, s.hotwords, assets)
                runOnUiThread {
                    if (ok) {
                        rebuildPipeline()
                        toast("语言：${LangPolicy.label(s.language)}")
                    } else {
                        toast("切换语言失败：${engine.loadError}")
                    }
                }
            }.start()
        }
    }

    private fun onPromptChanged() {
        val s = settings
        val list = Hotwords.list(s.prompt)
        tvPromptSupport.text = when (s.model.promptSupport) {
            "full" -> "已注入 ${list.size} 个热词（即时生效）"
            "partial" -> "已注入 ${list.size} 个热词（自动重载生效）"
            else -> "该模型不支持本地热词，仅用于 Gemini 翻译上下文"
        }
        if (engine.ready && s.model.promptSupport != "none") {
            val loadLang = desiredEngineLanguage(s)
            Thread {
                val ok = engine.ensure(s.modelId, models.root, s.threads, loadLang, s.hotwords, assets)
                if (!ok || s.model.promptSupport == "partial") {
                    runOnUiThread { rebuildPipeline() }
                }
            }.start()
        }
    }

    // ══════════════════════ 音频采集 ══════════════════════

    private fun toggleMic() {
        if (mic?.isRunning == true) {
            pipeline?.flush()
            stopAllSources(keepPendingDraft = currentDraftText.isNotBlank())
            triggerDiarizationIfReady("录音")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        startMic()
    }

    private fun ensureCaptureReady(): Boolean {
        if (settings.model.isCloud && !prefs.hasKey()) {
            toast("云端识别需先填写 Gemini API Key，请前往工作台「翻译与参数」配置")
            return false
        }
        if (pipeline == null) {
            toast("识别引擎未就绪，请先在工作台加载或下载对应档位")
            return false
        }
        return true
    }

    private fun startMic() {
        if (!ensureCaptureReady()) return
        stopAllSources()
        resetDiarizationBuffer()
        CaptureService.start(this, "麦克风实时转写中")
        val m = MicCapture({ pcm ->
            appendDiarizationAudio(pcm)
            pipeline?.accept(pcm)
        }, { err -> runOnUiThread { toast(err) } })
        if (m.start()) {
            mic = m
            setSourceStatus("麦克风采集中…")
            enterRecordingUi()
        } else {
            CaptureService.stop(this)
        }
    }

    private fun startSample() {
        if (!ensureCaptureReady()) return
        stopAllSources()
        resetClock()
        resetDiarizationBuffer()
        val speed = speeds[spSpeed.selectedItemPosition.coerceIn(0, speeds.size - 1)]
        val fastBatch = speed <= 0.0
        pipeline?.reset()
        pipeline?.suppressPreview = fastBatch
        fileStreamingActive = true
        enterRecordingUi()
        setSourceStatus("加载内置示例…")
        var displayName = "french_demo.wav"
        fileStreamer.startStreamingAsset(
            assetPath = "french_demo.wav",
            speed = speed,
            playAudio = !fastBatch && chkPlaySound.isChecked,
            fastBatch = fastBatch,
            onMeta = { meta ->
                displayName = meta.displayName
                val modeTag = if (fastBatch) "极速" else "${speed.toInt()}x"
                runOnUiThread {
                    setSourceStatus("${meta.displayName} · ${String.format(Locale.US, "%.1f", meta.durationSec)}s · $modeTag")
                }
            },
            onChunk = { pcm ->
                appendDiarizationAudio(pcm)
                pipeline?.accept(pcm)
            },
            onProgress = { },
            onDone = { err ->
                pipeline?.flush()
                pipeline?.suppressPreview = false
                if (autotest) autotestLog("SOURCE_DONE rssMB=${rssMb()}")
                runOnUiThread {
                    fileStreamingActive = false
                    btnRecord.setRecording(false)
                    if (err != null) {
                        setSourceStatus("")
                        toast("内置音频加载失败：${err.message}")
                    } else {
                        setSourceStatus("$displayName · 转写完成")
                        triggerDiarizationIfReady(displayName)
                    }
                    ui.removeCallbacks(draftCleanupRunnable)
                    ui.postDelayed(draftCleanupRunnable, 2200L)
                }
            }
        )
    }

    private fun startFileStreaming(uri: Uri) {
        if (!ensureCaptureReady()) return
        stopAllSources()
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        resetClock()
        resetDiarizationBuffer()
        val speed = speeds[spSpeed.selectedItemPosition.coerceIn(0, speeds.size - 1)]
        val fastBatch = speed <= 0.0
        pipeline?.reset()
        pipeline?.suppressPreview = fastBatch
        fileStreamingActive = true
        enterRecordingUi()
        setSourceStatus(if (fastBatch) "极速流式转写中…" else "音频流式解码中…")
        var displayName = "音频文件"
        fileStreamer.startStreamingUri(
            uri = uri,
            speed = speed,
            playAudio = !fastBatch && chkPlaySound.isChecked,
            fastBatch = fastBatch,
            onMeta = { meta ->
                displayName = meta.displayName
                val modeTag = if (fastBatch) "极速" else "${speed.toInt()}x"
                val durTag = if (meta.durationSec > 0) " · ${String.format(Locale.US, "%.1f", meta.durationSec)}s" else ""
                runOnUiThread {
                    setSourceStatus("${meta.displayName}$durTag · $modeTag")
                }
            },
            onChunk = { pcm ->
                appendDiarizationAudio(pcm)
                pipeline?.accept(pcm)
            },
            onProgress = { },
            onDone = { err ->
                pipeline?.flush()
                pipeline?.suppressPreview = false
                if (autotest) autotestLog("SOURCE_DONE rssMB=${rssMb()}")
                runOnUiThread {
                    fileStreamingActive = false
                    btnRecord.setRecording(false)
                    if (err != null) {
                        setSourceStatus("")
                        toast("解码失败：${err.message}")
                    } else {
                        setSourceStatus("$displayName · 转写完成")
                        triggerDiarizationIfReady(displayName)
                    }
                    ui.removeCallbacks(draftCleanupRunnable)
                    ui.postDelayed(draftCleanupRunnable, 2200L)
                }
            }
        )
    }

    private fun openSystemCapture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            toast("系统内录需要 Android 10+")
            return
        }
        if (!ensureCaptureReady()) return
        val mgr = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJ)
    }

    private fun startPlaybackCapture(resultData: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        stopAllSources()
        CaptureService.start(this, "系统声音内录中", isMediaProjection = true)
        val mgr = getSystemService(MediaProjectionManager::class.java)
        val projection = mgr.getMediaProjection(RESULT_OK, resultData) ?: run {
            CaptureService.stop(this)
            toast("无法获取投屏授权")
            return
        }
        resetDiarizationBuffer()
        val p = PlaybackCapture(
            ctx = this,
            onPcm = { pcm ->
                appendDiarizationAudio(pcm)
                pipeline?.accept(pcm)
            },
            onError = { err ->
                runOnUiThread {
                    toast(err)
                    if (err.contains("静音")) {
                        floatingOverlay?.showSilenceWarning("当前应用禁止内录")
                    }
                }
            },
            onSilenceDetected = { sec ->
                runOnUiThread {
                    floatingOverlay?.showSilenceWarning(
                        "已静音 ${String.format(Locale.US, "%.1f", sec)} 秒 · 当前应用禁止内录"
                    )
                }
            }
        )
        if (p.start(projection)) {
            playback = p
            setSourceStatus("系统内录中…")
            enterRecordingUi()
        } else {
            CaptureService.stop(this)
        }
    }

    private fun buildDraftItem(text: String, speaking: Boolean): ChatItem.DraftItem {
        val s = settings
        val isDual = BilingualRouter.shouldShowDualButtons(s.kind, s.bilingualConfig)
        val side = if (isDual) activeSpeakerSide else null
        val lang = when (side) {
            SpeakerSide.A -> s.bilingualLangA
            SpeakerSide.B -> s.bilingualLangB
            null -> null
        }
        val headerHint = when {
            side != null -> null
            s.bilingualMode -> "双语自动"
            s.model.isCloud -> "云端识别"
            else -> null
        }
        val statusOverride = when {
            s.model.isCloud && finalPending -> "云端识别中…"
            s.model.isCloud && speaking -> "正在收音，停顿后云端识别…"
            s.model.isCloud -> "云端聆听中…"
            else -> null
        }
        return ChatItem.DraftItem(
            text = text,
            speaking = speaking,
            wallTime = currentDraftWallTime,
            speakerSide = side,
            speakerLang = lang,
            headerHint = headerHint,
            statusOverride = statusOverride
        )
    }

    private fun enterRecordingUi() {
        ui.removeCallbacks(draftCleanupRunnable)
        btnRecord.setRecording(true)
        currentDraftText = ""
        currentDraftWallTime = nowClock()
        chatAdapter.setDraft(buildDraftItem("", speaking = false))
        updateEmptyHint()
        scrollToLatest()
        floatingOverlay?.updateRecording(true, currentOverlaySource())
    }

    private fun stopAllSources(keepPendingDraft: Boolean = false) {
        mic?.stop(); mic = null
        playback?.stop(); playback = null
        fileStreamingActive = false
        fileStreamer.stopStreaming()
        pipeline?.suppressPreview = false
        CaptureService.stop(this)
        setSourceStatus("")
        btnRecord.setAudioLevel(0f, false)
        btnRecord.setRecording(false)
        floatingOverlay?.updateRecording(false, currentOverlaySource())
        lastSpeaking = null
        ui.removeCallbacks(draftCleanupRunnable)
        if (keepPendingDraft || (settings.model.isCloud && finalPending)) {
            ui.postDelayed(draftCleanupRunnable, if (settings.model.isCloud) 12_000L else 2200L)
        } else {
            clearLiveDraft()
        }
    }

    private fun clearLiveDraft() {
        currentDraftText = ""
        chatAdapter.setDraft(null)
        updateEmptyHint()
    }

    private fun setSourceStatus(text: String) {
        if (text.isBlank()) {
            tvSourceState.visibility = View.GONE
            tvSourceState.text = ""
        } else {
            tvSourceState.visibility = View.VISIBLE
            tvSourceState.text = text
        }
    }

    private fun stopPipeline() {
        pipeline?.stop()
        pipeline = null
        vad?.release()
        vad = null
    }

    // ══════════════════════ 引擎回调（实时草稿与定稿流） ══════════════════════

    override fun onDraft(text: String, ms: Long, audioSec: Double) {
        runOnUiThread {
            if (!isCaptureActive()) return@runOnUiThread
            currentDraftText = text
            if (currentDraftWallTime.isEmpty()) currentDraftWallTime = nowClock()
            chatAdapter.setDraft(buildDraftItem(text, speaking = true))
            floatingOverlay?.updateDraft(text)
            updateEmptyHint()
            scrollToLatest()
            lastInferText = "推理 ${ms}ms"
            lastRtfText = "RTF ${Fmt.rtf(ms, audioSec)}"
            updateTelemetryFooter()
        }
    }

    override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) {
        onFinalDetailed(text, startSec, endSec, ms, "", null)
    }

    override fun onFinalDetailed(
        text: String,
        startSec: Double,
        endSec: Double,
        ms: Long,
        detectedLang: String,
        capturedSide: SpeakerSide?
    ) {
        if (autotest) {
            autotestLog(
                "FINAL seg=${String.format(Locale.US, "%.2f", startSec)}-${String.format(Locale.US, "%.2f", endSec)}" +
                    " sec=${String.format(Locale.US, "%.2f", endSec - startSec)} ms=$ms" +
                    " rtf=${String.format(Locale.US, "%.3f", ms / 1000.0 / (endSec - startSec).coerceAtLeast(0.001))}" +
                    " rssMB=${rssMb()} text=$text"
            )
        }
        runOnUiThread {
            val s = settings
            val spec = if (s.model.isCloud) s.model else (engine.spec ?: s.model)
            val route: RouteDecision? = if (s.bilingualMode) {
                val manual = if (BilingualRouter.shouldShowDualButtons(s.kind, s.bilingualConfig)) {
                    // 使用音频提交时快照的 capturedSide，彻底杜绝切换 A↔B 时的异步串台；
                    // 若模型不支持该侧语种（如 Canary 的 zh），回退由文字体系自动兜底判别。
                    val candidateSide = capturedSide ?: activeSpeakerSide
                    val candidateLang = if (candidateSide == SpeakerSide.A) s.bilingualLangA else s.bilingualLangB
                    if (BilingualRouter.isSideSupported(s.kind, candidateLang)) candidateSide else null
                } else null
                BilingualRouter.route(
                    text = text,
                    config = s.bilingualConfig,
                    translateEngine = s.translateEngine,
                    asrLang = detectedLang,
                    manualSide = manual
                )
            } else null

            val idNum = ++seq
            val wall = currentDraftWallTime.ifBlank { nowClock() }
            val normLang = route?.detectedLang?.takeIf { it.isNotBlank() }
                ?: detectedLang.takeIf { it.isNotBlank() }
                ?: LangPolicy.badge(s.kind, s.languageLock, s.language).takeIf { it != "auto" }
                ?: ""
            val cleanText = TextNormalize.normalize(text, language = normLang, kind = spec.kind)
            val line = FinalLine(
                id = "f$idNum",
                startSec = startSec,
                endSec = endSec,
                text = cleanText.ifBlank { text },
                model = spec.short,
                language = if (route != null) "${route.detectedLang} → ${route.targetLang}" else LangPolicy.badge(s.kind, s.languageLock, s.language),
                inferMs = ms,
                targetLang = route?.targetLang ?: "",
                speakerSide = route?.side?.name ?: ""
            )

            val shouldTranslate = s.autoTranslate || s.bilingualMode
            val warning = if (route != null && !route.translationSupported) {
                route.warning ?: BilingualRouter.OPUS_WARNING
            } else null

            val finalItem = ChatItem.FinalItem(
                idNum = idNum,
                line = line,
                wallTime = wall,
                route = route,
                translating = warning == null && shouldTranslate,
                warning = warning,
                suggestedEngine = if (warning != null) route?.suggestedEngine else null
            )

            chatAdapter.addFinal(finalItem)
            floatingOverlay?.addFinal(
                id = line.id,
                sourceText = line.text,
                langTag = line.language,
                translating = warning == null && shouldTranslate
            )
            persistCurrentSession()

            // 连续录音中自动准备下一句草稿气泡；已停止则移除草稿气泡
            currentDraftText = ""
            if (isCaptureActive()) {
                currentDraftWallTime = nowClock()
                chatAdapter.setDraft(buildDraftItem("", speaking = false))
            } else {
                currentDraftWallTime = ""
                chatAdapter.setDraft(null)
            }

            updateEmptyHint()
            scrollToLatest()

            lastInferText = "推理 ${ms}ms"
            lastRtfText = "RTF ${Fmt.rtf(ms, endSec - startSec)}"
            updateTelemetryFooter()

            if (warning == null && shouldTranslate) {
                translateItem(line, route?.detectedLang, route?.targetLang)
            }
        }
    }

    override fun onLevel(level: Float, speaking: Boolean) {
        runOnUiThread {
            btnRecord.setAudioLevel(level, speaking)
            if (lastSpeaking != speaking) {
                lastSpeaking = speaking
                if (isCaptureActive()) {
                    if (currentDraftWallTime.isEmpty()) currentDraftWallTime = nowClock()
                    chatAdapter.setDraft(buildDraftItem(currentDraftText, speaking = speaking))
                }
            }
        }
    }

    override fun onInfo(msg: String) {
        // 推理完成日志只记日志，不污染极简界面
        if (msg.isNotBlank()) android.util.Log.d("ASR", "info: $msg")
    }

    override fun onFinalPending(pending: Boolean) {
        runOnUiThread {
            finalPending = pending
            if (!settings.model.isCloud) return@runOnUiThread
            if (pending) {
                if (currentDraftWallTime.isEmpty()) currentDraftWallTime = nowClock()
                chatAdapter.setDraft(buildDraftItem(currentDraftText, speaking = true))
                updateEmptyHint()
                scrollToLatest()
            } else if (isCaptureActive()) {
                chatAdapter.setDraft(buildDraftItem(currentDraftText, speaking = lastSpeaking == true))
            } else if (currentDraftText.isBlank()) {
                clearLiveDraft()
            }
        }
    }

    // ══════════════════════ 翻译任务与气泡交互 ══════════════════════

    private fun mtReady(e: OrtMt.Engine): Boolean = ortMt.ready && mtEngine == e

    private fun ensureMt(e: OrtMt.Engine): Boolean {
        mtEngine = e
        val ok = ortMt.ensure(e, settings.threads)
        runOnUiThread {
            tvGeminiState.text = if (ok) {
                "本地引擎已就绪 ${ortMt.loadMs} ms · ${e.short}"
            } else {
                "本地引擎加载失败：${ortMt.loadError}"
            }
        }
        if (autotest) autotestLog("MT_LOAD ${e.short} ok=$ok ms=${ortMt.loadMs} err=${ortMt.loadError}")
        return ok
    }

    private fun translateItem(
        line: FinalLine,
        srcLangOverride: String? = null,
        tgtLangOverride: String? = null
    ) {
        chatAdapter.updateFinal(line.id) {
            it.copy(translating = true, error = null, warning = null, suggestedEngine = null)
        }
        val history = chatAdapter.finalLines()
            .filter { it.id != line.id }
            .takeLast(settings.contextSentences)
            .map { it.text }
        val effectiveSrc = srcLangOverride?.takeIf { it.isNotBlank() } ?: settings.language
        val effectiveTgt = tgtLangOverride?.takeIf { it.isNotBlank() } ?: settings.targetLang

        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val engineId = FreeTranslateParse.normalize(settings.translateEngine)
            val r = if (FreeTranslateParse.isLocal(engineId)) {
                val mt = OrtMt.Engine.of(if (engineId == FreeTranslateParse.LOCAL_OPUS) "opus" else "nllb")
                withContext(Dispatchers.IO) {
                    if (!mtReady(mt)) ensureMt(mt)
                    val res = ortMt.translate(line.text, srcLang = effectiveSrc, tgtLang = effectiveTgt)
                    GeminiClient.Result(
                        ok = res.ok,
                        correctedSource = res.intermediate ?: "",
                        translation = res.translation,
                        error = res.error ?: "",
                        ms = res.ms,
                        model = res.engine,
                        target = effectiveTgt,
                        status = 0
                    )
                }
            } else if (FreeTranslateParse.needsKey(engineId)) {
                val geminiSource = if (settings.bilingualMode || !srcLangOverride.isNullOrBlank()) effectiveSrc else null
                gemini.translate(
                    line.text,
                    settings,
                    history,
                    targetLangOverride = effectiveTgt,
                    sourceLangOverride = geminiSource
                )
            } else {
                freeTranslate.translate(line.text, settings, sourceLangOverride = effectiveSrc, targetLangOverride = effectiveTgt)
            }

            if (!isActive) return@launch
            if (chatAdapter.indexOfFinal(line.id) < 0) return@launch

            if (r.ok) {
                chatAdapter.updateFinal(line.id) { item ->
                    item.copy(
                        line = item.line.copy(translation = r.translation, correctedSource = r.correctedSource),
                        translating = false,
                        error = null
                    )
                }
                floatingOverlay?.updateTranslation(line.id, r.translation)
                persistCurrentSession()
                tvGeminiState.text = "上次翻译 ${r.ms} ms · ${r.model} → ${r.target}"
                if (autotest) {
                    autotestLog(
                        "TRANSLATION $engineId ms=${r.ms} src=${line.text.take(40)} mid=${r.correctedSource.take(70)} text=${r.translation.take(80)}"
                    )
                }
            } else {
                chatAdapter.updateFinal(line.id) { item ->
                    item.copy(translating = false, error = r.error)
                }
                floatingOverlay?.markTranslationFailed(line.id)
                if (autotest) autotestLog("TRANSLATION $engineId FAILED ${r.error.take(120)}")
            }
        }
        translateJobs.add(job)
        job.invokeOnCompletion { translateJobs.remove(job) }
        job.start()
    }

    private fun showBubbleMenu(item: ChatItem.FinalItem) {
        val hasTx = item.line.translation.isNotBlank()
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions.add("复制原文" to { copyText(item.line.text, "已复制原文") })
        if (hasTx) {
            actions.add("复制译文" to { copyText(item.line.translation, "已复制译文") })
            actions.add("复制双语" to { copyText("${item.line.text}\n${item.line.translation}", "已复制双语") })
        }
        actions.add("删除该条" to {
            chatAdapter.removeFinal(item.line.id)
            updateEmptyHint()
            persistCurrentSession()
        })

        AlertDialog.Builder(this)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .show()
    }

    private fun copyText(text: String, toastMsg: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("plume", text))
        toast(toastMsg)
    }

    private fun confirmClearFinals() {
        if (chatAdapter.isEmpty()) {
            toast("当前没有记录")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空所有记录？")
            .setMessage("将清空主界面中的所有转写与译文气泡，无法撤销。")
            .setPositiveButton("清空") { _, _ ->
                clearFinals()
                drawerLayout.closeDrawer(GravityCompat.END)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun clearFinals() {
        cancelTranslations()
        chatAdapter.clearAll()
        currentDraftText = ""
        currentDraftWallTime = ""
        if (currentSessionId.isNotBlank()) {
            sessionStore.delete(currentSessionId)
        }
        currentSessionId = sessionStore.newId()
        currentSessionCreatedMs = System.currentTimeMillis()
        currentSessionCustomTitle = null
        refreshHistoryList()
        updateEmptyHint()
    }

    // ══════════════════════ 左侧历史对话管理 ══════════════════════

    private fun restoreLatestSessionOrFresh() {
        val summaries = sessionStore.listSummaries()
        val latest = summaries.firstOrNull()?.let { sessionStore.load(it.id) }
        if (latest != null && latest.turns.isNotEmpty()) {
            loadSessionIntoUi(latest)
        } else {
            currentSessionId = sessionStore.newId()
            currentSessionCreatedMs = System.currentTimeMillis()
            currentSessionCustomTitle = null
        }
        refreshHistoryList()
    }

    private fun startNewSession() {
        persistCurrentSession()
        if (isCaptureActive()) {
            pipeline?.flush()
            stopAllSources(keepPendingDraft = false)
        }
        cancelTranslations()
        chatAdapter.clearAll()
        currentDraftText = ""
        currentDraftWallTime = ""
        currentSessionId = sessionStore.newId()
        currentSessionCreatedMs = System.currentTimeMillis()
        currentSessionCustomTitle = null
        refreshHistoryList()
        updateEmptyHint()
        drawerLayout.closeDrawer(GravityCompat.START)
        toast("已新建对话")
    }

    private fun openSession(sessionId: String) {
        if (sessionId == currentSessionId) {
            drawerLayout.closeDrawer(GravityCompat.START)
            return
        }
        persistCurrentSession()
        if (isCaptureActive()) {
            pipeline?.flush()
            stopAllSources(keepPendingDraft = false)
        }
        cancelTranslations()
        val loaded = sessionStore.load(sessionId) ?: run {
            toast("该历史对话已不存在")
            refreshHistoryList()
            return
        }
        loadSessionIntoUi(loaded)
        refreshHistoryList()
        updateEmptyHint()
        scrollToLatest()
        drawerLayout.closeDrawer(GravityCompat.START)
    }

    private fun loadSessionIntoUi(session: ChatSession) {
        currentSessionId = session.id
        currentSessionCreatedMs = if (session.createdAtMs > 0L) session.createdAtMs else System.currentTimeMillis()
        currentSessionCustomTitle = if (session.customTitle) session.title else null
        val restored = session.turns.mapIndexed { idx, turn ->
            val idNum = (idx + 1).toLong()
            ChatItem.FinalItem(
                idNum = idNum,
                line = turn.toFinalLine(),
                wallTime = turn.wallTime.ifBlank { nowClock() },
                route = turn.toRouteDecision(),
                translating = false,
                translationRevealed = turn.translation.isNotBlank()
            )
        }
        seq = restored.size.toLong()
        chatAdapter.replaceFinals(restored)
    }

    private fun persistCurrentSession() {
        if (!::sessionStore.isInitialized || !::chatAdapter.isInitialized) return
        val finals = chatAdapter.allFinals()
        if (finals.isEmpty()) return
        if (currentSessionId.isBlank()) {
            currentSessionId = sessionStore.newId()
            currentSessionCreatedMs = System.currentTimeMillis()
        }
        val turns = finals.map { item ->
            SavedTurn.fromFinalLine(
                line = item.line,
                wallTime = item.wallTime,
                detectedLang = item.route?.detectedLang ?: ""
            )
        }
        val title = currentSessionCustomTitle?.takeIf { it.isNotBlank() } ?: SessionStore.autoTitle(turns)
        val hasBilingual = finals.any { it.route != null } || settings.bilingualMode
        val session = ChatSession(
            id = currentSessionId,
            title = title,
            createdAtMs = currentSessionCreatedMs,
            updatedAtMs = System.currentTimeMillis(),
            bilingualMode = hasBilingual,
            langA = settings.bilingualLangA,
            langB = settings.bilingualLangB,
            customTitle = !currentSessionCustomTitle.isNullOrBlank(),
            turns = turns
        )
        runCatching {
            persistExecutor.execute {
                runCatching { sessionStore.save(session) }
            }
        }
    }

    private fun refreshHistoryList() {
        if (!::sessionAdapter.isInitialized) return
        val list = sessionStore.listSummaries()
        sessionAdapter.submit(list, currentSessionId)
        tvHistoryEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showSessionMenu(summary: SessionSummary) {
        val actions = arrayOf("导出为 TXT", "导出为 SRT", "重命名", "删除该对话")
        AlertDialog.Builder(this)
            .setTitle(summary.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> sessionStore.load(summary.id)?.let { exportLines(it.turns.map { t -> t.toFinalLine() }, srt = false) }
                    1 -> sessionStore.load(summary.id)?.let { exportLines(it.turns.map { t -> t.toFinalLine() }, srt = true) }
                    2 -> showRenameSessionDialog(summary)
                    3 -> confirmDeleteSession(summary)
                }
            }
            .show()
    }

    private fun showRenameSessionDialog(summary: SessionSummary) {
        val input = EditText(this).apply {
            setText(summary.title)
            setSelection(summary.title.length)
            setSingleLine(true)
            Ui.pad(this, 16, 12, 16, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名对话")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val newTitle = input.text.toString().trim()
                if (newTitle.isNotEmpty()) {
                    val loaded = sessionStore.load(summary.id)
                    if (loaded != null) {
                        sessionStore.save(loaded.copy(title = newTitle, customTitle = true))
                        if (summary.id == currentSessionId) currentSessionCustomTitle = newTitle
                        refreshHistoryList()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteSession(summary: SessionSummary) {
        AlertDialog.Builder(this)
            .setTitle("删除对话？")
            .setMessage("确定删除「${summary.title}」吗？此操作无法撤销。")
            .setPositiveButton("删除") { _, _ ->
                sessionStore.delete(summary.id)
                if (summary.id == currentSessionId) {
                    cancelTranslations()
                    chatAdapter.clearAll()
                    currentSessionId = sessionStore.newId()
                    currentSessionCreatedMs = System.currentTimeMillis()
                    currentSessionCustomTitle = null
                    updateEmptyHint()
                }
                refreshHistoryList()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showTopExportMenu() {
        val lines = chatAdapter.finalLines()
        if (lines.isEmpty()) {
            toast("当前还没有可导出的对话记录")
            return
        }
        val items = arrayOf("导出为 TXT 文本", "导出为 SRT 双语字幕", "复制全部对话")
        AlertDialog.Builder(this)
            .setTitle("导出当前对话")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> exportLines(lines, srt = false)
                    1 -> exportLines(lines, srt = true)
                    2 -> {
                        val txt = SrtExport.toTxt(lines, true, "语笔转写")
                        copyText(txt, "已复制全部对话")
                    }
                }
            }
            .show()
    }

    private fun cancelTranslations() {
        for (job in translateJobs) job.cancel()
        translateJobs.clear()
    }

    private fun export(srt: Boolean) {
        exportLines(chatAdapter.finalLines(), srt)
    }

    private fun exportLines(lines: List<FinalLine>, srt: Boolean) {
        if (lines.isEmpty()) {
            toast("还没有定稿记录")
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val tierLabel = TierPreset.asrTitle(TierPreset.asrTierOf(settings.modelId))
        val body = if (srt) SrtExport.toSrt(lines, true) else SrtExport.toTxt(lines, true, "语笔转写 · $tierLabel · $stamp")
        val name = "plume-$stamp.${if (srt) "srt" else "txt"}"
        val f = File(getExternalFilesDir("exports") ?: cacheDir, name)
        f.parentFile?.mkdirs()
        f.writeText(body)
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, "导出 $name"))
    }

    // ══════════════════════ 连接测试 ══════════════════════

    private fun testGemini() {
        prefs.geminiKey = etKey.text.toString()
        settings = settings.copy(proxyUrl = etProxy.text.toString().trim())
        saveSettings()
        if (settings.model.isCloud) {
            if (prefs.hasKey()) setState("云端就绪", Ui.Tone.OK) else setState("需填 Key", Ui.Tone.WARN)
            updateTierSlidersUi()
        }
        setTestPill(Ui.Tone.ACCENT, "测试中…")
        tvGeminiState.text = "正在测试连接…"
        lifecycleScope.launch {
            val engineId = FreeTranslateParse.normalize(settings.translateEngine)
            if (FreeTranslateParse.needsKey(engineId) || settings.model.isCloud) {
                val p = gemini.testConnection(settings)
                setTestPill(if (p.reachable) Ui.Tone.OK else Ui.Tone.ERR, if (p.reachable) "正常 · 测试" else "异常 · 重试")
                tvGeminiState.text = "${p.message} · ${p.ms} ms · 代理：${p.proxy}"
                tvGeminiState.setTextColor(Ui.color(this@MainActivity, if (p.reachable) R.color.status_ready else R.color.status_warning))
            } else {
                val p = freeTranslate.probe(settings)
                setTestPill(if (p.ok) Ui.Tone.OK else Ui.Tone.ERR, if (p.ok) "正常 · 测试" else "异常 · 重试")
                tvGeminiState.text = "${FreeTranslateParse.label(engineId)}：${p.message} · ${p.ms} ms"
                tvGeminiState.setTextColor(Ui.color(this@MainActivity, if (p.ok) R.color.status_ready else R.color.status_warning))
            }
        }
    }

    // ══════════════════════ 设置回填 UI ══════════════════════

    private fun applySettingsToUi() {
        val s = settings
        syncingUi = true
        try {
            swRolling.isChecked = s.rollingPreview
            sbPreview.progress = ((s.previewIntervalMs - 200) / 100).coerceIn(0, 13)
            tvPreviewVal.text = "${s.previewIntervalMs} ms"
            sbVadThr.progress = ((s.vadThreshold - 0.1f) * 100).toInt().coerceIn(0, 80)
            tvVadThrVal.text = String.format(Locale.US, "%.2f", s.vadThreshold)
            sbVadSil.progress = ((s.vadMinSilence - 0.2f) * 100).toInt().coerceIn(0, 130)
            tvVadSilVal.text = String.format(Locale.US, "%.2f s", s.vadMinSilence)
            sbVadMax.progress = ((s.vadMaxSpeech - 5f) * 10).toInt().coerceIn(0, 200)
            tvVadMaxVal.text = "${s.vadMaxSpeech.toInt()} s"
            swDiarization.isChecked = s.diarizationEnabled
            val clusterPos = diarizationClusterValues.indexOf(s.diarizationNumClusters).coerceAtLeast(0)
            spDiarizationClusters.setSelection(clusterPos, false)
            updateDiarizationUi()

            swLangLock.isChecked = s.languageLock
            etPrompt.setText(s.prompt)

            swAutoTranslate.isChecked = s.autoTranslate
            swOverviewTranslate.isChecked = s.autoTranslate
            spEngine.setSelection(engineIds.indexOf(FreeTranslateParse.normalize(s.translateEngine)).coerceAtLeast(0), false)
            spTarget.setSelection(targetCodes.indexOf(s.targetLang).coerceAtLeast(0), false)
            spGeminiModel.setSelection(Gemini.MODELS.indexOf(s.geminiModel).coerceAtLeast(0), false)
            sbCtx.progress = s.contextSentences.coerceIn(0, 10)
            tvCtxVal.text = "${s.contextSentences} 句"
            etProxy.setText(s.proxyUrl)
            etKey.setText(prefs.geminiKey)
            etKey.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD

            updateInputSourceUi()
            updateTranslateVisibility()
            updateTranslateStatusUi()
            buildLangChips()
            buildThreadChips()
            updateBilingualUi(s)
            updateOverviewSummaries()
            updateTierSlidersUi()
        } finally {
            syncingUi = false
        }
    }

    // ══════════════════════ 内存遥测与工具 ══════════════════════

    private val memTick = object : Runnable {
        override fun run() {
            lifecycleScope.launch {
                val bytes = withContext(Dispatchers.IO) { readRss() }
                lastRssText = "RSS ${Fmt.mb(bytes)}"
                updateTelemetryFooter()
            }
            ui.postDelayed(this, 1800)
        }
    }

    private fun startMemLoop() {
        ui.postDelayed(memTick, 900)
    }

    private val rssSplit = Regex("\\s+")

    private fun readRss(): Long = runCatching {
        val line = File("/proc/self/status").useLines { lines -> lines.firstOrNull { it.startsWith("VmRSS:") } }
        line?.substringAfter("VmRSS:")
            ?.trim()
            ?.split(rssSplit)
            ?.firstOrNull()
            ?.toLongOrNull()
            ?.times(1024)
            ?: 0L
    }.getOrDefault(0L)

    private fun rssMb(): Long = readRss() / (1024 * 1024)

    private fun autotestLog(line: String) {
        runCatching {
            File(filesDir, "autotest.txt").appendText(line + "\n")
            android.util.Log.i("ASR", "AUTOTEST $line")
        }
    }

    private fun resetClock() {
        audioSec = 0.0
    }

    private fun nowClock(): String = wallTimeFmt.format(Date())

    private fun updateEmptyHint() {
        tvEmptyHint.visibility = if (chatAdapter.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun scrollToLatest() {
        val count = chatAdapter.itemCount
        if (count > 0) {
            rvChat.post { rvChat.smoothScrollToPosition(count - 1) }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun engineShortLabel(id: String): String = when (id) {
        FreeTranslateParse.LOCAL_NLLB -> "本地 NLLB"
        FreeTranslateParse.LOCAL_OPUS -> "本地 OPUS"
        FreeTranslateParse.GEMINI -> "Gemini"
        FreeTranslateParse.GOOGLE -> "Google"
        FreeTranslateParse.MYMEMORY -> "MyMemory"
        else -> FreeTranslateParse.label(id)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::swipeDetector.isInitialized &&
            !drawerLayout.isDrawerOpen(GravityCompat.END) &&
            !drawerLayout.isDrawerOpen(GravityCompat.START)
        ) {
            swipeDetector.onTouchEvent(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun showLanguagePickerDialog() {
        val langs = LangPolicy.langsFor(settings.kind)
        if (langs.isEmpty()) return
        val labels = langs.map { LangPolicy.label(it) }.toTypedArray()
        val checked = langs.indexOf(settings.language).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("选择输出语言")
            .setSingleChoiceItems(labels, checked) { dlg, which ->
                val code = langs.getOrNull(which) ?: return@setSingleChoiceItems
                dlg.dismiss()
                if (code != settings.language || !settings.languageLock) {
                    settings = settings.copy(language = code, languageLock = true).sanitized()
                    saveSettings()
                    applySettingsToUi()
                    onLanguageChanged()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun totalDeviceRamMb(): Int = runCatching {
        val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return 0
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        (mi.totalMem / (1024L * 1024L)).toInt()
    }.getOrDefault(0)

    private fun updateDiarizationUi() {
        if (!::tvDiarizationState.isInitialized) return
        val downloading = diarizationDownloadJob != null
        val installed = DiarizationModels.isInstalled(models.root)
        val warn = if (settings.diarizationEnabled) {
            DiarizationModels.ramWarning(settings.model, totalDeviceRamMb())
        } else {
            null
        }
        if (!downloading) {
            pbDiarizationDownload.visibility = View.GONE
            val baseText = if (installed) {
                "分离模型已就绪（Pyannote-3.0 + 3D-Speaker，约 ${DiarizationModels.ESTIMATED_RAM_MB} MB 内存，跑完自动释放）"
            } else {
                "未安装分离模型（合计约 ${DiarizationDownload.TOTAL_APPROX_MB} MB，支持国内镜像断点续传与 SHA-256 校验）"
            }
            tvDiarizationState.text = if (warn != null) "$baseText\n⚠ $warn" else baseText
            tvDiarizationState.setTextColor(
                Ui.color(this, if (warn != null) R.color.status_warning else R.color.text_muted)
            )
            btnDiarizationAction.text = if (installed) {
                "删除分离模型"
            } else {
                "一键下载分离模型（~${DiarizationDownload.TOTAL_APPROX_MB} MB）"
            }
            btnDiarizationAction.setTextColor(
                Ui.color(this, if (installed) R.color.text_secondary else R.color.status_ready)
            )
        } else {
            pbDiarizationDownload.visibility = View.VISIBLE
            btnDiarizationAction.text = "取消下载"
            btnDiarizationAction.setTextColor(Ui.color(this, R.color.status_warning))
        }
    }

    private fun onDiarizationActionClick() {
        val activeJob = diarizationDownloadJob
        if (activeJob != null) {
            activeJob.cancel()
            return
        }
        if (DiarizationModels.isInstalled(models.root)) {
            AlertDialog.Builder(this)
                .setTitle("删除说话人分离模型")
                .setMessage("删除后将释放约 ${DiarizationDownload.TOTAL_APPROX_MB} MB 存储空间，可随时重新下载。")
                .setPositiveButton("删除") { _, _ ->
                    diarizer.release()
                    models.deleteDiarization()
                    updateDiarizationUi()
                    toast("已删除说话人分离模型")
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        pbDiarizationDownload.progress = 0
        pbDiarizationDownload.visibility = View.VISIBLE
        tvDiarizationState.setTextColor(Ui.color(this, R.color.text_muted))
        tvDiarizationState.text = "准备下载说话人分离两件套…"
        val job = models.downloadDiarization(
            preferChinaMirrors = true,
            onProgress = { p ->
                runOnUiThread {
                    pbDiarizationDownload.visibility = View.VISIBLE
                    pbDiarizationDownload.progress = p.overallPercent
                    val detail = if (p.stage.isNotBlank()) " · ${p.stage}" else ""
                    tvDiarizationState.text = "${p.stepText}（${p.overallPercent}%）$detail"
                }
            },
            onDone = { ok, msg ->
                runOnUiThread {
                    diarizationDownloadJob = null
                    updateDiarizationUi()
                    toast(msg)
                    if (ok && !settings.diarizationEnabled) {
                        settings = settings.copy(diarizationEnabled = true).sanitized()
                        saveSettings()
                        applySettingsToUi()
                    }
                }
            }
        )
        diarizationDownloadJob = job.start()
        updateDiarizationUi()
    }

    private fun resetDiarizationBuffer() {
        synchronized(diarizationBufLock) {
            diarizationChunks.clear()
            diarizationSamples = 0
        }
    }

    private fun appendDiarizationAudio(pcm: ShortArray) {
        if (!settings.diarizationEnabled || pcm.isEmpty()) return
        synchronized(diarizationBufLock) {
            val remaining = MAX_DIARIZATION_SAMPLES - diarizationSamples
            if (remaining <= 0) return
            val slice = if (pcm.size <= remaining) pcm.copyOf() else pcm.copyOf(remaining)
            diarizationChunks.add(slice)
            diarizationSamples += slice.size
        }
    }

    private fun snapshotDiarizationAudio(): FloatArray {
        synchronized(diarizationBufLock) {
            if (diarizationSamples <= 0) return FloatArray(0)
            val out = FloatArray(diarizationSamples)
            var offset = 0
            for (c in diarizationChunks) {
                for (i in c.indices) {
                    out[offset + i] = c[i] / 32768f
                }
                offset += c.size
            }
            return out
        }
    }

    private fun triggerDiarizationIfReady(sourceTag: String) {
        val s = settings
        if (!s.diarizationEnabled) return
        if (!DiarizationModels.isInstalled(models.root)) return
        val pcm = snapshotDiarizationAudio()
        if (pcm.size < 16000) return
        diarizationJob?.cancel()
        diarizationJob = lifecycleScope.launch {
            // 等待刚 flush 出的最后一条定稿落入 ChatAdapter
            delay(350L)
            val lines = chatAdapter.finalLines()
            if (lines.isEmpty()) return@launch
            setSourceStatus("$sourceTag · 正在标注说话人…")
            val labeled = withContext(Dispatchers.IO) {
                val ok = diarizer.load(
                    modelsRoot = models.root,
                    threads = s.threads.coerceAtMost(4),
                    numClusters = s.diarizationNumClusters,
                    threshold = s.diarizationThreshold
                )
                if (!ok) return@withContext null
                try {
                    val segs = diarizer.diarize(pcm)
                    if (segs.isEmpty()) return@withContext null
                    SpeakerAssigner.assign(lines, segs)
                } finally {
                    // 跑完立即释放 ~260 MB 说话人分离模型内存，不影响后续 ASR 运行
                    diarizer.release()
                }
            }
            if (labeled != null) {
                chatAdapter.applySpeakerLabels(labeled)
                persistCurrentSession()
                val summary = SpeakerAssigner.summarize(labeled)
                    .joinToString(" · ") { "${it.label} ${it.utteranceCount}句" }
                setSourceStatus(if (summary.isNotBlank()) "说话人标注：$summary" else "$sourceTag · 转写完成")
            } else {
                setSourceStatus("$sourceTag · 转写完成")
            }
        }
    }

    // ══════════════════════ 全局实时同传悬浮窗 ══════════════════════

    private fun currentOverlaySource(): OverlaySource = when {
        playback?.isRunning == true -> OverlaySource.SYSTEM
        mic?.isRunning == true -> OverlaySource.MIC
        selectedSource == InputSource.SYSTEM -> OverlaySource.SYSTEM
        else -> OverlaySource.MIC
    }

    private fun ensureOverlayController(): FloatingSubtitleController {
        floatingOverlay?.let { return it }
        return FloatingSubtitleController(
            ctx = applicationContext,
            onToggleRecord = {
                ui.post {
                    if (isCaptureActive()) {
                        if (mic?.isRunning == true) pipeline?.flush()
                        stopAllSources(keepPendingDraft = currentDraftText.isNotBlank())
                    } else if (currentOverlaySource() == OverlaySource.SYSTEM) {
                        bringAppToFront()
                        openSystemCapture()
                    } else {
                        toggleMic()
                    }
                }
            },
            onSwitchSource = { next ->
                ui.post {
                    val wasRecording = isCaptureActive()
                    if (wasRecording) stopAllSources()
                    selectedSource = if (next == OverlaySource.SYSTEM) InputSource.SYSTEM else InputSource.MIC
                    updateInputSourceUi()
                    floatingOverlay?.updateRecording(false, next)
                    if (next == OverlaySource.SYSTEM) {
                        bringAppToFront()
                        openSystemCapture()
                    } else {
                        toggleMic()
                    }
                }
            },
            onOpenApp = { ui.post { bringAppToFront() } },
            onClosed = { ui.post { toast("已关闭同传悬浮窗") } }
        ).also { floatingOverlay = it }
    }

    private fun bringAppToFront() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    private fun toggleFloatingOverlay() {
        val ctrl = ensureOverlayController()
        if (ctrl.isShowing) {
            ctrl.hide()
            toast("已关闭同传悬浮窗")
            return
        }
        if (!ctrl.canDrawOverlays()) {
            AlertDialog.Builder(this)
                .setTitle("开启同传悬浮窗")
                .setMessage("需要授予「悬浮窗 / 显示在其他应用上层」权限，用于看视频、网课、会议或外放通话时实时显示双语字幕。")
                .setPositiveButton("去授权") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivityForResult(intent, REQ_OVERLAY)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        ctrl.show(initialRecording = isCaptureActive(), initialSource = currentOverlaySource())
        toast("已开启同传悬浮窗（可拖动，点「—」收起为边缘胶囊）")
    }

    override fun onDestroy() {
        activityDestroyed = true
        modelLoadGen++
        persistCurrentSession()
        runCatching {
            persistExecutor.shutdown()
            persistExecutor.awaitTermination(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        runCatching { modelLoadExecutor.shutdownNow() }
        pendingDownloadJob?.cancel()
        pendingDownloadJob = null
        cancelTranslations()
        diarizationJob?.cancel()
        diarizationDownloadJob?.cancel()
        diarizationDownloadJob = null
        floatingOverlay?.hide()
        floatingOverlay = null
        onboarding?.dismiss()
        if (::importController.isInitialized) importController.dismiss()
        if (::inlineModels.isInitialized) inlineModels.cancelAll()
        stopAllSources()
        stopPipeline()
        if (::ortMt.isInitialized) ortMt.close()
        diarizer.close()
        engine.release()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ══════════════════════ 权限与结果回调（规避 activity 1.9 + fragment 1.1 越界） ══════════════════════

    private fun pickAudioFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("audio/*")
        startActivityForResult(intent, REQ_FILE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_MIC -> if (granted) startMic() else toast("没有麦克风权限")
            REQ_NOTIFY -> {}
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FILE -> if (resultCode == RESULT_OK) data?.data?.let { startFileStreaming(it) }
            REQ_PROJ -> if (resultCode == RESULT_OK && data != null) startPlaybackCapture(data) else toast("未授予内录权限")
            REQ_OVERLAY -> {
                val ctrl = ensureOverlayController()
                if (ctrl.canDrawOverlays()) {
                    ctrl.show(initialRecording = isCaptureActive(), initialSource = currentOverlaySource())
                    toast("同传悬浮窗已开启")
                } else {
                    toast("未授予悬浮窗权限")
                }
            }
            REQ_IMPORT_PACK -> if (resultCode == RESULT_OK && data != null) {
                val uris = ArrayList<Uri>()
                data.data?.let { uris += it }
                val clip = data.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i)?.uri?.let { uris += it }
                    }
                }
                if (uris.isNotEmpty()) importController.enqueueUris(uris)
            }
        }
    }

    abstract class SimpleSeek : SeekBar.OnSeekBarChangeListener {
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) { onStopTrackingChange() }
        open fun onStopTrackingChange() {}
    }

    abstract class SimpleItemSelected : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) {}
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            onSelected(position)
        }
        abstract fun onSelected(position: Int)
    }

    companion object {
        private const val DRAWER_OVERVIEW = 0
        private const val DRAWER_MODELS = 1
        private const val DRAWER_PARAMS = 2

        private const val REQ_MIC = 2001
        private const val REQ_NOTIFY = 2002
        private const val REQ_FILE = 2010
        private const val REQ_PROJ = 2011
        private const val REQ_IMPORT_PACK = 2012
        private const val REQ_OVERLAY = 2013

        /** 说话人分离最多缓存 10 分钟 16 kHz 单声道 PCM（约 38 MB），关闭开关时零开销 */
        private const val MAX_DIARIZATION_SAMPLES = 16000 * 60 * 10
    }
}
