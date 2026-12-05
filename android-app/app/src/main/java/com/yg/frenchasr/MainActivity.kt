package com.yg.frenchasr

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.k2fsa.sherpa.onnx.Vad
import com.yg.frenchasr.asr.Pipeline
import com.yg.frenchasr.asr.SherpaEngine
import com.yg.frenchasr.audio.CaptureService
import com.yg.frenchasr.audio.FileStreamer
import com.yg.frenchasr.audio.MicCapture
import com.yg.frenchasr.audio.PlaybackCapture
import com.yg.frenchasr.cloud.GeminiClient
import com.yg.frenchasr.cloud.FreeTranslate
import com.yg.frenchasr.cloud.ModelManager
import com.yg.frenchasr.cloud.OrtMt
import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.FinalLine
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.Gemini
import com.yg.frenchasr.core.FreeTranslateParse
import com.yg.frenchasr.core.Hotwords
import com.yg.frenchasr.core.LangDecision
import com.yg.frenchasr.core.LangPolicy
import com.yg.frenchasr.core.ModelSpec
import com.yg.frenchasr.core.ModelSpecs
import com.yg.frenchasr.core.Prefs
import com.yg.frenchasr.core.SrtExport
import com.yg.frenchasr.core.Ui
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), Pipeline.Listener {

    private lateinit var prefs: Prefs
    private lateinit var engine: SherpaEngine
    private lateinit var models: ModelManager
    private lateinit var gemini: GeminiClient
    private lateinit var freeTranslate: FreeTranslate
    private lateinit var ortMt: OrtMt
    private var mtEngine = OrtMt.Engine.NONE
    private lateinit var fileStreamer: FileStreamer

    private var pipeline: Pipeline? = null
    private var vad: Vad? = null
    private var mic: MicCapture? = null
    private var playback: PlaybackCapture? = null

    private var settings: AsrSettings = AsrSettings()
    private val finals = ArrayList<FinalLine>()
    private var seq = 0
    private var audioSec = 0.0
    private var modelLoading = false
    private var autotest = false
    private var autotestChecked = false
    private var autotestStarted = false

    private lateinit var tvState: TextView
    private lateinit var tvModel: TextView
    private lateinit var tvModelHint: TextView
    private lateinit var tvSourceState: TextView
    private lateinit var tvThreadHint: TextView
    private lateinit var rowThreads: LinearLayout
    private lateinit var rowLangQuick: LinearLayout
    private lateinit var swRolling: Switch
    private lateinit var sbPreview: SeekBar
    private lateinit var tvPreviewLabel: TextView
    private lateinit var sbVadThr: SeekBar
    private lateinit var tvVadThrLabel: TextView
    private lateinit var sbVadSil: SeekBar
    private lateinit var tvVadSilLabel: TextView
    private lateinit var sbVadMax: SeekBar
    private lateinit var tvVadMaxLabel: TextView
    private lateinit var swLangLock: Switch
    private lateinit var spLang: Spinner
    private lateinit var tvLangNote: TextView
    private lateinit var etPrompt: EditText
    private lateinit var tvPromptSupport: TextView
    private lateinit var swAutoTranslate: Switch
    private lateinit var spEngine: Spinner
    private lateinit var spTarget: Spinner
    private lateinit var spGeminiModel: Spinner
    private lateinit var sbCtx: SeekBar
    private lateinit var tvCtxLabel: TextView
    private lateinit var etKey: EditText
    private lateinit var etProxy: EditText
    private lateinit var tvGeminiState: TextView
    private lateinit var pbLevel: ProgressBar
    private lateinit var tvVad: TextView
    private lateinit var dotVad: View
    private lateinit var tvInfer: TextView
    private lateinit var tvRtf: TextView
    private lateinit var tvMem: TextView
    private lateinit var etDraft: EditText
    private lateinit var listFinals: LinearLayout
    private lateinit var tvSub: TextView
    private lateinit var chkPlaySound: CheckBox
    private lateinit var spSpeed: Spinner
    private var pages: List<View> = emptyList()
    private var navItems: List<View> = emptyList()
    private var navIcons: List<ImageView> = emptyList()
    private var navLabels: List<TextView> = emptyList()
    private var currentPage = 0

    private val ui = Handler(Looper.getMainLooper())
    private val targetCodes = Gemini.TARGETS.keys.toList()
    private val engineIds = FreeTranslateParse.ENGINE_IDS
    private val speeds = listOf(1.0, 2.0, 4.0)
    private val speedLabels = arrayOf("1x 实时", "2x", "4x 基准")

    private val REQ_MIC = 2001
    private val REQ_NOTIFY = 2002
    private val REQ_FILE = 2010
    private val REQ_PROJ = 2011

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        android.util.Log.i("ASR", "onCreate; pageSize=" + android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) + " abi=" + Build.SUPPORTED_ABIS.joinToString(","))
        try {
            System.loadLibrary("sherpa-onnx-jni")
            android.util.Log.i("ASR", "so loaded ok")
        } catch (t: Throwable) {
            android.util.Log.e("ASR", "so load failed", t)
        }
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        engine = SherpaEngine()
        models = ModelManager(this)
        fileStreamer = FileStreamer(this)
        gemini = GeminiClient { prefs.geminiKey }
        freeTranslate = FreeTranslate()
        ortMt = OrtMt(models.root)
        ortMt.trace = { line -> if (autotest) autotestLog(line) }
        settings = prefs.settings

        bindViews()
        initPages()
        applyWindowInsets()
        buildThreadChips()
        buildLangChips()
        bindSettings()
        bindModelList()
        applySettingsToUi()
        updateModelCard()
        showEmptyFinals(true)
        startMemLoop()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }

        // 启动即尝试加载上次选择的模型（已安装才加载）
        autotest = intent?.getBooleanExtra("autotest", false) == true || File(filesDir, "autotest.flag").exists()
        val st = models.status(settings.model)
        if (st.state == ModelManager.State.READY) {
            reloadModel()
        } else {
            setState("未安装", Ui.Tone.WARN)
            tvModelHint.text = "请先在「模型管理」里下载，或用电脑 adb push 到 Android/data/${packageName}/files/models/"
        }
        tvSub.text = "${getString(R.string.app_name)} · ${Build.MANUFACTURER} ${Build.MODEL}"
    }

    override fun onResume() {
        super.onResume()
        // 自检触发：只要 files/autotest.flag 存在，进入前台就自动跑一遍内置法语示例
        if (!autotestChecked) {
            autotestChecked = true
            autotest = autotest || File(filesDir, "autotest.flag").exists() || intent?.getBooleanExtra("autotest", false) == true
            android.util.Log.i("ASR", "autotest=" + autotest + " ready=" + engine.ready)
            if (autotest) {
                autotestLog("BOOT ready=" + engine.ready + " model=" + (engine.spec?.id ?: "-") + " threads=" + engine.threads)
                if (engine.ready) startAutotest()
            }
        }
    }

    private fun startAutotest() {
        if (autotestStarted) return
        autotestStarted = true
        autotestLog(
            "MODEL_READY model=" + (engine.spec?.id ?: "-") + " threads=" + engine.threads +
                " loadMs=" + engine.loadMs + " rssMB=" + rssMb()
        )
        runOnUiThread { startSample() }
    }

    // ---------------- 视图 ----------------

    /**
     * 系统栏内边距：targetSdk 35 会强制 edge-to-edge，内容默认会钻到状态栏与手势条下面。
     * 这里把 inset 加到滚动内容的 padding 上，页面顶部/底部永远不会被系统栏压住。
     */
    private fun applyWindowInsets() {
        val appBar = findViewById<View>(R.id.appBar)
        val navBar = findViewById<View>(R.id.navBar)
        val baseTop = Ui.dim(this, R.dimen.page_pad_top)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.appRoot)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            appBar.updatePadding(top = baseTop + bars.top)
            navBar.updatePadding(bottom = bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(findViewById(R.id.appRoot))
    }

    // ---------------- 分页 ----------------

    /** 四页同时存在、只切可见性：引擎与识别会话不受切页影响，状态天然共享 */
    private fun initPages() {
        pages = listOf(
            findViewById(R.id.pageTranscribe),
            findViewById(R.id.pageModels),
            findViewById(R.id.pageLang),
            findViewById(R.id.pageParams)
        )
        navItems = listOf(
            findViewById(R.id.navTranscribe),
            findViewById(R.id.navModels),
            findViewById(R.id.navLang),
            findViewById(R.id.navParams)
        )
        val icons = listOf(
            findViewById<ImageView>(R.id.navTranscribeIcon),
            findViewById<ImageView>(R.id.navModelsIcon),
            findViewById<ImageView>(R.id.navLangIcon),
            findViewById<ImageView>(R.id.navParamsIcon)
        )
        val labels = listOf(
            findViewById<TextView>(R.id.navTranscribeLabel),
            findViewById<TextView>(R.id.navModelsLabel),
            findViewById<TextView>(R.id.navLangLabel),
            findViewById<TextView>(R.id.navParamsLabel)
        )
        navIcons = icons
        navLabels = labels
        navItems.forEachIndexed { i, item -> item.setOnClickListener { setPage(i) } }
        setPage(0)
    }

    private fun setPage(index: Int) {
        val titles = listOf("转写", "模型与输入", "翻译", "切句与参数")
        pages.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        navItems.forEachIndexed { i, item ->
            val on = i == index
            navIcons[i].setColorFilter(Ui.color(this, if (on) R.color.accent else R.color.text_dim))
            Ui.textSize(navLabels[i], R.dimen.fs_micro)
            navLabels[i].setTextColor(Ui.color(this, if (on) R.color.accent else R.color.text_dim))
            navLabels[i].typeface = android.graphics.Typeface.create(
                if (on) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL
            )
            item.isSelected = on
        }
        findViewById<TextView>(R.id.tvTitle).text = titles.getOrElse(index) { "转写" }
        // 换页回到该页顶部，避免沿用上一页/上次的滚动位置
        (pages[index] as? android.view.ViewGroup)?.let { host ->
            for (i in 0 until host.childCount) {
                (host.getChildAt(i) as? android.widget.ScrollView)?.scrollTo(0, 0)
            }
            if (host is android.widget.ScrollView) host.scrollTo(0, 0)
        }
        currentPage = index
    }

    /** 顶栏状态胶囊：颜色只表达状态，文字只描述状态 */
    private fun setState(text: String, tone: Ui.Tone = Ui.Tone.NEUTRAL) {
        if (!::tvState.isInitialized) return
        Ui.pill(tvState, tone, text)
    }

    private fun bindViews() {
        tvState = findViewById(R.id.tvState)
        tvModel = findViewById(R.id.tvModel)
        tvModelHint = findViewById(R.id.tvModelHint)
        tvSourceState = findViewById(R.id.tvSourceState)
        tvThreadHint = findViewById(R.id.tvThreadHint)
        rowThreads = findViewById(R.id.rowThreads)
        rowLangQuick = findViewById(R.id.rowLangQuick)
        swRolling = findViewById(R.id.swRolling)
        sbPreview = findViewById(R.id.sbPreview)
        tvPreviewLabel = findViewById(R.id.tvPreviewLabel)
        sbVadThr = findViewById(R.id.sbVadThr)
        tvVadThrLabel = findViewById(R.id.tvVadThrLabel)
        sbVadSil = findViewById(R.id.sbVadSil)
        tvVadSilLabel = findViewById(R.id.tvVadSilLabel)
        sbVadMax = findViewById(R.id.sbVadMax)
        tvVadMaxLabel = findViewById(R.id.tvVadMaxLabel)
        swLangLock = findViewById(R.id.swLangLock)
        spLang = findViewById(R.id.spLang)
        tvLangNote = findViewById(R.id.tvLangNote)
        etPrompt = findViewById(R.id.etPrompt)
        tvPromptSupport = findViewById(R.id.tvPromptSupport)
        swAutoTranslate = findViewById(R.id.swAutoTranslate)
        spTarget = findViewById(R.id.spTarget)
        spEngine = findViewById(R.id.spEngine)
        spGeminiModel = findViewById(R.id.spGeminiModel)
        sbCtx = findViewById(R.id.sbCtx)
        tvCtxLabel = findViewById(R.id.tvCtxLabel)
        etKey = findViewById(R.id.etKey)
        etProxy = findViewById(R.id.etProxy)
        tvGeminiState = findViewById(R.id.tvGeminiState)
        pbLevel = findViewById(R.id.pbLevel)
        tvVad = findViewById(R.id.tvVad)
        dotVad = findViewById(R.id.dotVad)
        tvInfer = findViewById(R.id.tvInfer)
        tvRtf = findViewById(R.id.tvRtf)
        tvMem = findViewById(R.id.tvMem)
        etDraft = findViewById(R.id.etDraft)
        listFinals = findViewById(R.id.listFinals)
        tvSub = findViewById(R.id.tvSub)
        chkPlaySound = findViewById(R.id.chkPlaySound)
        spSpeed = findViewById(R.id.spSpeed)

        spSpeed.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, speedLabels)
        spTarget.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, targetCodes.map { "${Gemini.targetName(it)} ($it)" })
        spEngine.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, engineIds.map { engineShortLabel(it) })
        spGeminiModel.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Gemini.MODELS)
        spLang.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, LangPolicy.langsFor(settings.kind).map { LangPolicy.label(it) })
    }

    private fun chip(text: String, selected: Boolean, onClick: (TextView) -> Unit): TextView {
        val tv = TextView(this)
        tv.text = text
        Ui.textSize(tv, R.dimen.fs_label)
        tv.setBackgroundResource(R.drawable.bg_chip)
        tv.gravity = android.view.Gravity.CENTER
        tv.maxLines = 1
        tv.isSingleLine = true
        tv.minHeight = Ui.dim(this, R.dimen.chip_h)
        Ui.pad(tv, 10, 6, 10, 6)
        Ui.chipText(tv, selected)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.marginEnd = Ui.dim(this, R.dimen.chip_gap)
        tv.layoutParams = lp
        tv.isClickable = true
        tv.isFocusable = true
        tv.setOnClickListener { onClick(tv) }
        return tv
    }

    private fun buildThreadChips() {
        rowThreads.removeAllViews()
        for (t in listOf(1, 2, 4, 6, 8)) {
            rowThreads.addView(chip("$t", settings.threads == t) {
                settings = settings.copy(threads = t).sanitized()
                saveSettings()
                buildThreadChips()
                reloadModel()
            }.apply { contentDescription = "${t} 线程" })
        }
    }

    private fun buildLangChips() {
        rowLangQuick.removeAllViews()
        for (code in LangPolicy.quickFor(settings.kind)) {
            rowLangQuick.addView(chip(LangPolicy.label(code), settings.language == code) {
                settings = settings.copy(language = code, languageLock = true).sanitized()
                saveSettings()
                applySettingsToUi()
                onLanguageChanged()
            })
        }
    }

    private fun bindModelList() {
        findViewById<Button>(R.id.btnManageModels).setOnClickListener { showModelDialog() }
        findViewById<Button>(R.id.btnReloadModel).setOnClickListener { reloadModel() }
        findViewById<Button>(R.id.btnMic).setOnClickListener { toggleMic() }
        findViewById<Button>(R.id.btnFile).setOnClickListener { pickAudioFile() }
        findViewById<Button>(R.id.btnSystem).setOnClickListener { openSystemCapture() }
        findViewById<Button>(R.id.btnSample).setOnClickListener { startSample() }
        findViewById<Button>(R.id.btnPickFile).setOnClickListener { pickAudioFile() }
        findViewById<Button>(R.id.btnTestGemini).setOnClickListener { testGemini() }
        findViewById<Button>(R.id.btnFlush).setOnClickListener { pipeline?.flush() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { clearFinals() }
        findViewById<Button>(R.id.btnCopy).setOnClickListener { copyAll() }
        findViewById<Button>(R.id.btnTxt).setOnClickListener { export(false) }
        findViewById<Button>(R.id.btnSrt).setOnClickListener { export(true) }
    }

    private fun bindSettings() {
        swRolling.setOnCheckedChangeListener { _, v ->
            settings = settings.copy(rollingPreview = v)
            saveSettings(); reloadModel()
        }
        sbPreview.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                settings = settings.copy(previewIntervalMs = 200 + p * 100).sanitized()
                Ui.labelValue(tvPreviewLabel, "草稿间隔", "${settings.previewIntervalMs} ms")
                if (fromUser) saveSettings()
            }
            override fun onStopTrackingChange() { reloadModel() }
        })
        sbVadThr.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                settings = settings.copy(vadThreshold = 0.1f + p / 100f).sanitized()
                Ui.labelValue(tvVadThrLabel, "VAD 阈值", String.format(Locale.US, "%.2f", settings.vadThreshold))
                if (fromUser) saveSettings()
            }
            override fun onStopTrackingChange() { reloadModel() }
        })
        sbVadSil.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                settings = settings.copy(vadMinSilence = 0.2f + p / 100f).sanitized()
                Ui.labelValue(tvVadSilLabel, "静音停顿", String.format(Locale.US, "%.2f s", settings.vadMinSilence))
                if (fromUser) saveSettings()
            }
            override fun onStopTrackingChange() { reloadModel() }
        })
        sbVadMax.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                settings = settings.copy(vadMaxSpeech = 5f + p / 10f).sanitized()
                Ui.labelValue(tvVadMaxLabel, "最大句长", "${settings.vadMaxSpeech.toInt()} s")
                if (fromUser) saveSettings()
            }
            override fun onStopTrackingChange() { reloadModel() }
        })
        sbCtx.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                settings = settings.copy(contextSentences = p)
                Ui.labelValue(tvCtxLabel, "附加上下文句数", "$p")
                if (fromUser) saveSettings()
            }
        })
        swLangLock.setOnCheckedChangeListener { _, v ->
            settings = settings.copy(languageLock = v).sanitized()
            saveSettings(); applySettingsToUi(); onLanguageChanged()
        }
        spLang.onItemSelectedListener = object : SimpleItemSelected() {
            override fun onSelected(pos: Int) {
                val code = LangPolicy.langsFor(settings.kind).getOrNull(pos) ?: return
                if (code == settings.language) return
                settings = settings.copy(language = code).sanitized()
                saveSettings(); applySettingsToUi(); onLanguageChanged()
            }
        }
        etPrompt.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) applyPrompt()
        }
        swAutoTranslate.setOnCheckedChangeListener { _, v ->
            settings = settings.copy(autoTranslate = v)
            saveSettings()
        }
        spEngine.onItemSelectedListener = object : SimpleItemSelected() {
            override fun onSelected(pos: Int) {
                settings = settings.copy(translateEngine = engineIds[pos])
                saveSettings()
                val needsKey = FreeTranslateParse.needsKey(settings.translateEngine)
                etKey.isEnabled = needsKey
                spGeminiModel.isEnabled = needsKey
                etKey.alpha = if (needsKey) 1f else 0.4f
                spGeminiModel.alpha = if (needsKey) 1f else 0.4f
                if (FreeTranslateParse.isLocal(settings.translateEngine)) {
                    val mt = OrtMt.Engine.of(
                        if (settings.translateEngine == FreeTranslateParse.LOCAL_OPUS) "opus" else "nllb"
                    )
                    val installed = ortMt.isInstalled(mt)
                    val sizeMb = if (installed) ortMt.requiredBytes(mt) / 1048576 else 0
                    if (installed) {
                        Ui.statusWithNote(
                            tvGeminiState,
                            "本地模型已就位 ${sizeMb} MB",
                            FreeTranslateParse.hint(settings.translateEngine),
                            Ui.Tone.OK
                        )
                    } else {
                        Ui.statusWithNote(
                            tvGeminiState,
                            "本地模型未安装",
                            "把电脑上 models/onnx/ 用 adb push 到 Android/data/com.yg.frenchasr/files/models/onnx/",
                            Ui.Tone.WARN
                        )
                    }
                } else {
                    Ui.statusWithNote(
                        tvGeminiState,
                        FreeTranslateParse.label(settings.translateEngine),
                        FreeTranslateParse.hint(settings.translateEngine),
                        Ui.Tone.NEUTRAL
                    )
                }
            }
        }
        spTarget.onItemSelectedListener = object : SimpleItemSelected() {
            override fun onSelected(pos: Int) {
                settings = settings.copy(targetLang = targetCodes[pos])
                saveSettings()
            }
        }
        spGeminiModel.onItemSelectedListener = object : SimpleItemSelected() {
            override fun onSelected(pos: Int) {
                settings = settings.copy(geminiModel = Gemini.MODELS[pos])
                saveSettings()
            }
        }
        etKey.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                prefs.geminiKey = etKey.text.toString()
                tvGeminiState.text = "Key：${prefs.maskedKey()}"
            }
        }
        etProxy.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                settings = settings.copy(proxyUrl = etProxy.text.toString().trim())
                saveSettings()
            }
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

    // ---------------- 模型 ----------------

    private fun updateModelCard() {
        val spec = settings.model
        val st = models.status(spec)
        tvModel.text = spec.label
        val langText = when {
            !spec.lockedLanguages -> "语言：自动检测"
            settings.langDecision.lockSupported -> "语言：锁定 ${LangPolicy.label(settings.language)}"
            else -> "语言：锁定 ${LangPolicy.label(settings.language)}（该模型不支持，忽略）"
        }
        val sizeText = when (st.state) {
            ModelManager.State.READY -> "已就绪 · ${Fmt.mb(st.bytes)}"
            ModelManager.State.PARTIAL -> "不完整 · 需重新下载"
            ModelManager.State.MISSING -> "未安装"
        }
        tvModelHint.text = "$sizeText · $langText · 线程 ${settings.threads}"
        tvPromptSupport.text = "提示词支持：" + when (spec.promptSupport) {
            "full" -> "本地热词 + Gemini 上下文（per-stream，即时生效）"
            "partial" -> "本地热词（Parakeet 需重建）+ Gemini 上下文"
            else -> "仅 Gemini 上下文（该模型本身不支持热词）"
        }
    }

    private fun reloadModel(onReady: (() -> Unit)? = null) {
        if (modelLoading) return
        val s = settings
        if (models.status(s.model).state != ModelManager.State.READY) {
            updateModelCard()
            setState("未安装", Ui.Tone.WARN)
            return
        }
        modelLoading = true
        stopPipeline()
        setState("加载中", Ui.Tone.ACCENT)
        android.util.Log.i("ASR", "load begin: " + s.modelId + " threads=" + s.threads + " lang=" + s.engineLanguage)
        Thread({
            val ok = try {
                engine.ensure(s.modelId, models.root, s.threads, s.engineLanguage, s.hotwords, assets)
            } catch (t: Throwable) {
                android.util.Log.e("ASR", "load failed", t)
                false
            }
            android.util.Log.i("ASR", "load done ok=" + ok + " ms=" + engine.loadMs + " err=" + engine.loadError)
            runOnUiThread {
                modelLoading = false
                if (ok) {
                    setState("已就绪", Ui.Tone.OK)
                    rebuildPipeline()
                    onReady?.invoke()
                    if (autotest) startAutotest()
                } else {
                    setState("失败", Ui.Tone.ERR)
                    tvModelHint.text = engine.loadError ?: "未知错误"
                }
                updateModelCard()
            }
        }, "model-load").start()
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
        pipeline = Pipeline(engine, v, s, this).also { it.start() }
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
            Thread {
                val ok = engine.ensure(s.modelId, models.root, s.threads, s.engineLanguage, s.hotwords, assets)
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
        tvPromptSupport.text = "提示词支持：" + when (s.model.promptSupport) {
            "full" -> "已注入 ${list.size} 个热词（per-stream，无需重载）"
            "partial" -> "已注入 ${list.size} 个热词（Parakeet 需重建，自动处理）"
            else -> "该模型不支持本地热词，仅用于 Gemini 上下文"
        }
        if (engine.ready && s.model.promptSupport != "none") {
            Thread {
                val ok = engine.ensure(s.modelId, models.root, s.threads, s.engineLanguage, s.hotwords, assets)
                if (!ok || s.model.promptSupport == "partial") {
                    runOnUiThread { rebuildPipeline() }
                }
            }.start()
        }
    }

    // ---------------- 采集 ----------------

    private fun toggleMic() {
        if (mic?.isRunning == true) {
            stopAllSources()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        startMic()
    }

    private fun startMic() {
        if (pipeline == null) { toast("模型未就绪"); return }
        stopAllSources()
        CaptureService.start(this, "麦克风实时转写中")
        val m = MicCapture({ pcm -> pipeline?.accept(pcm) }, { err -> runOnUiThread { toast(err) } })
        if (m.start()) {
            mic = m
            tvSourceState.text = "麦克风采集中…"
        } else {
            CaptureService.stop(this)
        }
    }

    private fun startSample() {
        if (pipeline == null) { toast("模型未就绪"); return }
        stopAllSources()
        try {
            val decoded = fileStreamer.decodeAsset("french_demo.wav")
            streamDecoded(decoded)
        } catch (t: Throwable) {
            toast("内置音频加载失败：${t.message}")
        }
    }

    private fun startFileStreaming(uri: Uri) {
        if (pipeline == null) { toast("模型未就绪"); return }
        stopAllSources()
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        tvSourceState.text = "解码中…"
        Thread {
            val decoded = runCatching { fileStreamer.decode(uri) }
            runOnUiThread {
                if (decoded.isSuccess) streamDecoded(decoded.getOrThrow())
                else toast("解码失败：${decoded.exceptionOrNull()?.message}")
            }
        }.start()
    }

    private fun streamDecoded(decoded: FileStreamer.Decoded) {
        resetClock()
        val speed = speeds[spSpeed.selectedItemPosition.coerceIn(0, speeds.size - 1)]
        tvSourceState.text = "${decoded.displayName} · ${String.format(Locale.US, "%.1f", decoded.durationSec)}s · ${decoded.sourceRate}Hz→16k · ${if (speed > 1) "${speed.toInt()}x 基准" else "1x"}"
        pipeline?.reset()
        fileStreamer.startStreaming(
            decoded,
            speed,
            chkPlaySound.isChecked,
            onChunk = { pcm -> pipeline?.accept(pcm) },
            onProgress = { },
            onDone = {
                pipeline?.flush()
                if (autotest) autotestLog("SOURCE_DONE rssMB=" + rssMb())
                runOnUiThread { tvSourceState.text = "${decoded.displayName} · 播放完毕" }
            }
        )
    }

    private fun openSystemCapture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            toast("系统内录需要 Android 10+")
            return
        }
        if (pipeline == null) { toast("模型未就绪"); return }
        val mgr = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJ)
    }

    private fun startPlaybackCapture(resultData: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        stopAllSources()
        val mgr = getSystemService(MediaProjectionManager::class.java)
        val projection = mgr.getMediaProjection(RESULT_OK, resultData) ?: run { toast("无法获取投屏授权"); return }
        CaptureService.start(this, "系统声音内录中")
        val p = PlaybackCapture(this, { pcm -> pipeline?.accept(pcm) }, { err -> runOnUiThread { toast(err) } })
        if (p.start(projection)) {
            playback = p
            tvSourceState.text = "系统内录中（只捕获允许被录的 App）"
        } else {
            CaptureService.stop(this)
        }
    }

    private fun stopAllSources() {
        mic?.stop(); mic = null
        playback?.stop(); playback = null
        fileStreamer.stopStreaming()
        CaptureService.stop(this)
        tvSourceState.text = "未开始"
        pbLevel.progress = 0
        dotVad.setBackgroundResource(R.drawable.bg_dot)
    }

    private fun stopPipeline() {
        pipeline?.stop()
        pipeline = null
        vad?.release()
        vad = null
    }

    // ---------------- 引擎回调 ----------------

    override fun onDraft(text: String, ms: Long, audioSec: Double) {
        runOnUiThread {
            etDraft.setText(text)
            tvInfer.text = "推理 ${ms} ms"
            tvRtf.text = "RTF " + Fmt.rtf(ms, audioSec)
        }
    }

    override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) {
        if (autotest) {
            autotestLog(
                "FINAL seg=" + String.format(Locale.US, "%.2f", startSec) + "-" + String.format(Locale.US, "%.2f", endSec) +
                    " sec=" + String.format(Locale.US, "%.2f", endSec - startSec) + " ms=" + ms +
                    " rtf=" + String.format(Locale.US, "%.3f", ms / 1000.0 / (endSec - startSec).coerceAtLeast(0.001)) +
                    " rssMB=" + rssMb() + " text=" + text
            )
        }
        runOnUiThread {
            etDraft.setText("")
            val spec = engine.spec ?: settings.model
            val line = FinalLine(
                id = "f${++seq}",
                startSec = startSec,
                endSec = endSec,
                text = text,
                model = spec.short,
                language = if (settings.kind == com.yg.frenchasr.core.ModelKind.COHERE || settings.kind == com.yg.frenchasr.core.ModelKind.WHISPER) LangPolicy.label(settings.language) else "auto",
                inferMs = ms
            )
            finals.add(line)
            renderFinal(line)
            tvInfer.text = "推理 ${ms} ms"
            tvRtf.text = "RTF " + Fmt.rtf(ms, endSec - startSec)
        }
    }

    override fun onLevel(level: Float, speaking: Boolean) {
        runOnUiThread {
            pbLevel.progress = (level.coerceIn(0f, 1f) * 100).toInt()
            tvVad.text = if (speaking) "说话中" else "静音"
            tvVad.setTextColor(ContextCompat.getColor(this, if (speaking) R.color.ok else R.color.text_dim))
            dotVad.setBackgroundResource(if (speaking) R.drawable.bg_dot_on else R.drawable.bg_dot)
        }
    }

    override fun onInfo(msg: String) {
        runOnUiThread { if (msg.isNotBlank()) tvSourceState.text = msg }
    }

    // ---------------- 结果渲染 / 导出 ----------------

    private fun renderFinal(line: FinalLine) {
        // 条目：次级底 + 左侧主色细轨，和卡片分开；时间/元信息在上，正文居中，译文单独成块
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_final)
            Ui.pad(this, 14, 12, 14, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dim(this@MainActivity, R.dimen.space_2)
            }
        }
        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val head = TextView(this).apply {
            text = "${Fmt.clock(line.startSec)}–${Fmt.clock(line.endSec)}"
            setTextColor(Ui.color(this@MainActivity, R.color.text_soft))
            Ui.textSize(this, R.dimen.fs_label)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tag = TextView(this).apply {
            text = "${line.model} · ${line.language}"
            setTextColor(Ui.color(this@MainActivity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
        }
        headRow.addView(head)
        headRow.addView(tag)
        val body = TextView(this).apply {
            text = line.text
            setTextColor(Ui.color(this@MainActivity, R.color.text))
            Ui.textSize(this, R.dimen.fs_body)
            setLineSpacing(Ui.dp(this@MainActivity, 4f).toFloat(), 1f)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_2), 0, 0)
        }
        val meta = TextView(this).apply {
            text = "句长 ${String.format(Locale.US, "%.1f", line.endSec - line.startSec)}s · ${line.inferMs} ms · RTF ${Fmt.rtf(line.inferMs, line.endSec - line.startSec)}"
            setTextColor(Ui.color(this@MainActivity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_1), 0, 0)
        }
        // 译文块：独立底色 + 「译」标记，不再靠蓝色字与原文区分
        val txWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundResource(R.drawable.bg_card_soft)
            Ui.pad(this, 12, 10, 12, 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dim(this@MainActivity, R.dimen.space_2)
            }
        }
        val txLabel = TextView(this).apply {
            text = "译文"
            setTextColor(Ui.color(this@MainActivity, R.color.accent))
            Ui.textSize(this, R.dimen.fs_micro)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            letterSpacing = 0.08f
        }
        val tx = TextView(this).apply {
            setTextColor(Ui.color(this@MainActivity, R.color.text))
            Ui.textSize(this, R.dimen.fs_body_s)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_1), 0, 0)
            setLineSpacing(Ui.dp(this@MainActivity, 3f).toFloat(), 1f)
        }
        txWrap.addView(txLabel)
        txWrap.addView(tx)
        val retry = Button(this).apply {
            visibility = View.GONE
            text = "重试翻译"
            setTextColor(Ui.color(this@MainActivity, R.color.accent))
            Ui.textSize(this, R.dimen.fs_caption)
            setBackgroundResource(R.drawable.bg_btn_ghost)
            minHeight = Ui.dim(this@MainActivity, R.dimen.btn_h_sm)
            minWidth = 0
            Ui.pad(this, 8, 0, 8, 0)
        }
        card.addView(headRow); card.addView(body); card.addView(meta); card.addView(txWrap); card.addView(retry)
        showEmptyFinals(false)
        listFinals.addView(card, 0)
        tx.tag = line.id
        retry.setOnClickListener { translate(line, tx, retry) }
        if (settings.autoTranslate) translate(line, tx, retry)
    }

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

    /** 译文块显隐：连外层容器一起控制，空译文不占版面 */
    private fun showTx(tx: TextView, show: Boolean) {
        val wrap = tx.parent as? View
        wrap?.visibility = if (show) View.VISIBLE else View.GONE
        tx.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun translate(line: FinalLine, tx: TextView, retry: Button) {
        showTx(tx, true)
        tx.text = "翻译中…"
        tx.setTextColor(Ui.color(this, R.color.text_dim))
        retry.visibility = View.GONE
        val history = finals.filter { it.id != line.id }.takeLast(settings.contextSentences).map { it.text }
        lifecycleScope.launch {
            val engineId = FreeTranslateParse.normalize(settings.translateEngine)
            val r = if (FreeTranslateParse.isLocal(engineId)) {
                val mt = OrtMt.Engine.of(if (engineId == FreeTranslateParse.LOCAL_OPUS) "opus" else "nllb")
                withContext(Dispatchers.IO) {
                    if (!mtReady(mt)) ensureMt(mt)
                    val res = ortMt.translate(line.text)
                    com.yg.frenchasr.cloud.GeminiClient.Result(
                        ok = res.ok,
                        correctedSource = res.intermediate ?: "",
                        translation = res.translation,
                        error = res.error ?: "",
                        ms = res.ms,
                        model = res.engine,
                        target = settings.targetLang,
                        status = 0,
                    )
                }
            } else if (FreeTranslateParse.needsKey(engineId)) {
                gemini.translate(line.text, settings, history)
            } else {
                freeTranslate.translate(line.text, settings)
            }
            if (r.ok) {
                tx.setTextColor(Ui.color(this@MainActivity, R.color.text))
                tx.text = r.translation
                if (r.correctedSource.isNotBlank() && r.correctedSource.trim() != line.text.trim()) {
                    tx.text = "${r.translation}\n· 纠错：${r.correctedSource}"
                }
                val idx = finals.indexOfFirst { it.id == line.id }
                if (idx >= 0) finals[idx] = finals[idx].copy(translation = r.translation, correctedSource = r.correctedSource)
                tvGeminiState.text = "上次翻译 ${r.ms} ms · ${r.model} → ${r.target}"
                if (autotest) autotestLog("TRANSLATION ${engineId} ms=${r.ms} src=${line.text.take(40)} mid=${r.correctedSource.take(70)} text=${r.translation.take(80)}")
            } else {
                tx.setTextColor(Ui.color(this@MainActivity, R.color.err))
                tx.text = "翻译失败：${r.error}"
                retry.visibility = View.VISIBLE
                if (autotest) autotestLog("TRANSLATION ${engineId} FAILED ${r.error.take(120)}")
            }
        }
    }

    private fun clearFinals() {
        finals.clear()
        listFinals.removeAllViews()
        showEmptyFinals(true)
        etDraft.setText("")
    }

    private fun copyAll() {
        val text = SrtExport.toTxt(finals, true)
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("transcript", text))
        toast("已复制 ${finals.size} 条定稿")
    }

    private fun export(srt: Boolean) {
        if (finals.isEmpty()) { toast("还没有定稿"); return }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val body = if (srt) SrtExport.toSrt(finals, true) else SrtExport.toTxt(finals, true, "法语转写 · ${settings.model.short} · ${stamp}")
        val name = "french-asr-$stamp.${if (srt) "srt" else "txt"}"
        val f = File(getExternalFilesDir("exports") ?: cacheDir, name)
        f.parentFile?.mkdirs()
        f.writeText(body)
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = if (srt) "text/plain" else "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, "导出 $name"))
    }

    // ---------------- Gemini ----------------

    private fun testGemini() {
        prefs.geminiKey = etKey.text.toString()
        settings = settings.copy(proxyUrl = etProxy.text.toString().trim())
        saveSettings()
        tvGeminiState.text = "测试中…"
        lifecycleScope.launch {
            val engineId = FreeTranslateParse.normalize(settings.translateEngine)
            if (FreeTranslateParse.needsKey(engineId)) {
                val p = gemini.testConnection(settings)
                tvGeminiState.text = "${p.message} · ${p.ms} ms · 代理：${p.proxy} · Key：${prefs.maskedKey()}"
                tvGeminiState.setTextColor(ContextCompat.getColor(this@MainActivity, if (p.reachable) R.color.ok else R.color.err))
            } else {
                val p = freeTranslate.probe(settings)
                tvGeminiState.text = "${FreeTranslateParse.label(engineId)}：${p.message} · ${p.ms} ms · 代理：${p.proxy}"
                tvGeminiState.setTextColor(ContextCompat.getColor(this@MainActivity, if (p.ok) R.color.ok else R.color.err))
            }
        }
    }

    // ---------------- 状态 ----------------

    private fun applySettingsToUi() {
        val s = settings
        swRolling.isChecked = s.rollingPreview
        sbPreview.progress = ((s.previewIntervalMs - 200) / 100).coerceIn(0, 13)
        Ui.labelValue(tvPreviewLabel, "草稿间隔", "${s.previewIntervalMs} ms")
        sbVadThr.progress = ((s.vadThreshold - 0.1f) * 100).toInt().coerceIn(0, 80)
        Ui.labelValue(tvVadThrLabel, "VAD 阈值", String.format(Locale.US, "%.2f", s.vadThreshold))
        sbVadSil.progress = ((s.vadMinSilence - 0.2f) * 100).toInt().coerceIn(0, 130)
        Ui.labelValue(tvVadSilLabel, "静音停顿", String.format(Locale.US, "%.2f s", s.vadMinSilence))
        sbVadMax.progress = ((s.vadMaxSpeech - 5f) * 10).toInt().coerceIn(0, 200)
        Ui.labelValue(tvVadMaxLabel, "最大句长", "${s.vadMaxSpeech.toInt()} s")
        swLangLock.isChecked = s.languageLock
        spLang.setSelection(LangPolicy.langsFor(s.kind).indexOf(s.language).coerceAtLeast(0), false)
        val d: LangDecision = s.langDecision
        tvLangNote.text = d.note
        swLangLock.isEnabled = s.model.lockedLanguages
        etPrompt.setText(s.prompt)
        swAutoTranslate.isChecked = s.autoTranslate
        spEngine.setSelection(engineIds.indexOf(FreeTranslateParse.normalize(s.translateEngine)).coerceAtLeast(0), false)
        spTarget.setSelection(targetCodes.indexOf(s.targetLang).coerceAtLeast(0), false)
        spGeminiModel.setSelection(Gemini.MODELS.indexOf(s.geminiModel).coerceAtLeast(0), false)
        sbCtx.progress = s.contextSentences.coerceIn(0, 10)
        Ui.labelValue(tvCtxLabel, "附加上下文句数", "${s.contextSentences}")
        etProxy.setText(s.proxyUrl)
        etKey.setText(prefs.geminiKey)
        etKey.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val engineNeedsKey = FreeTranslateParse.needsKey(s.translateEngine)
        etKey.isEnabled = engineNeedsKey
        spGeminiModel.isEnabled = engineNeedsKey
        etKey.alpha = if (engineNeedsKey) 1f else 0.4f
        spGeminiModel.alpha = if (engineNeedsKey) 1f else 0.4f
        tvGeminiState.text = if (engineNeedsKey)
            "Key：${prefs.maskedKey()} · 模型 ${s.geminiModel} → ${Gemini.targetName(s.targetLang)}"
        else
            FreeTranslateParse.hint(s.translateEngine) + " → " + Gemini.targetName(s.targetLang)
        tvGeminiState.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
        buildLangChips()
        buildThreadChips()
    }

    private fun startMemLoop() {
        ui.postDelayed(object : Runnable {
            override fun run() {
                tvMem.text = "RSS " + Fmt.mb(readRss())
                ui.postDelayed(this, 1500)
            }
        }, 800)
    }

    private fun readRss(): Long {
        return runCatching {
            File("/proc/self/status").readLines()
                .firstOrNull { it.startsWith("VmRSS:") }
                ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.times(1024) ?: 0L
        }.getOrDefault(0L)
    }

    private fun rssMb(): Long = readRss() / (1024 * 1024)

    /** 无界面自检日志：adb 触发 --ez autotest true 后，把加载与定稿结果写到 filesDir/autotest.txt */
    private fun autotestLog(line: String) {
        runCatching {
            File(filesDir, "autotest.txt").appendText(line + "\n")
            android.util.Log.i("ASR", "AUTOTEST " + line)
        }
    }

    private fun resetClock() {
        audioSec = 0.0
        seq = 0
    }

    // ---------------- 模型管理对话框 ----------------

    /** 代码侧统一按钮工厂：颜色/字号/高度全部来自令牌 */
    private fun uiButton(text: String, primary: Boolean = false, small: Boolean = false): Button =
        Button(this).apply {
            this.text = text
            setBackgroundResource(if (primary) R.drawable.bg_btn_primary else R.drawable.bg_btn)
            setTextColor(Ui.color(this@MainActivity, if (primary) R.color.on_accent else R.color.text))
            Ui.textSize(this, R.dimen.fs_body_s)
            minHeight = Ui.dim(this@MainActivity, if (small) R.dimen.btn_h_sm else R.dimen.btn_h)
            minWidth = 0
            stateListAnimator = null
            Ui.pad(this, 12, 0, 12, 0)
        }

    private fun showModelDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            Ui.pad(this, 20, 16, 20, 8)
        }
        val intro = TextView(this).apply {
            text = "四个模型任选一个下载即可，不用全下：想最准用「Cohere」，想省内存用「Canary」，" +
                "要术语热词用「Qwen」，要事后精修用「Whisper」。卡片上先看标签和体积，点「详情」再看解释。\n" +
                "下载走 GitHub 直链，支持断点续传，可以随时取消、下次接着下。"
            setTextColor(Ui.color(this@MainActivity, R.color.text_soft))
            Ui.textSize(this, R.dimen.fs_body_s)
            setLineSpacing(Ui.dp(this@MainActivity, 3f).toFloat(), 1f)
        }
        box.addView(intro)
        val title = TextView(this).apply {
            text = "存放目录：${models.root.absolutePath}"
            setTextColor(Ui.color(this@MainActivity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_2), 0, 0)
        }
        box.addView(title)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(rows)

        fun refresh() {
            rows.removeAllViews()
            // 使用中的模型置顶，其次已下载好的，最后是还没下的
            val ordered = ModelSpecs.all.sortedWith(
                compareBy(
                    { if (it.id == settings.modelId) 0 else 1 },
                    { if (it.resolve(models.root) != null) 0 else 1 }
                )
            )
            for (spec in ordered) {
                rows.addView(modelRow(spec) { refresh() })
            }
        }
        refresh()

        // 模型列表较长，放进固定高度的可滚动容器，并常显滚动条
        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            scrollBarSize = (resources.displayMetrics.density * 6).toInt()
            isFillViewport = true
            addView(box)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.60f).toInt()
            )
        }

        AlertDialog.Builder(this)
            .setTitle("模型管理")
            .setView(scroller)
            .setPositiveButton("重新扫描") { _, _ -> refresh(); updateModelCard(); toast("已重新扫描目录") }
            .setNegativeButton("关闭", null)
            .show()
    }

    // 模型卡片：收起时只有「名字 + 标签 + 一行表现」，点「详情」才展开长文案
    private fun modelRow(spec: ModelSpec, onChange: () -> Unit): View {
        val st = models.status(spec)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            Ui.pad(this, 16, 14, 16, 14)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dim(this@MainActivity, R.dimen.space_3)
            }
        }

        // ① 名字 + 状态胶囊（同一行，省掉一整行）
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = spec.label
            setTextColor(Ui.color(this@MainActivity, R.color.text))
            Ui.textSize(this, R.dimen.fs_body)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val stateText = when (st.state) {
            ModelManager.State.READY -> "已就绪"
            ModelManager.State.PARTIAL -> "不完整"
            ModelManager.State.MISSING -> "未安装"
        }
        val status = TextView(this).apply {
            setBackgroundResource(if (st.state == ModelManager.State.READY) R.drawable.bg_pill_ok else R.drawable.bg_pill_warn)
            Ui.pill(this, if (st.state == ModelManager.State.READY) Ui.Tone.OK else Ui.Tone.WARN, stateText)
            Ui.textSize(this, R.dimen.fs_micro)
            Ui.pad(this, 8, 3, 8, 3)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = Ui.dim(this@MainActivity, R.dimen.space_2)
            }
        }
        head.addView(status)
        wrap.addView(head)

        // ② 标签行：最准 / 锁语言 / 3.5GB，扫一眼就能横向对比
        val tagsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_2), 0, 0)
        }
        for (tag in spec.tags) {
            tagsRow.addView(TextView(this).apply {
                text = tag
                setTextColor(Ui.color(this@MainActivity, R.color.accent))
                Ui.textSize(this, R.dimen.fs_micro)
                setBackgroundResource(R.drawable.bg_pill_accent)
                Ui.pad(this, 8, 3, 8, 3)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = Ui.dim(this@MainActivity, R.dimen.space_2) }
            })
        }
        if (spec.id == settings.modelId) {
            tagsRow.addView(TextView(this).apply {
                text = "当前"
                Ui.pill(this, Ui.Tone.OK, "当前")
                Ui.textSize(this, R.dimen.fs_micro)
                Ui.pad(this, 8, 3, 8, 3)
            })
        }
        wrap.addView(tagsRow)

        // ③ 一行表现：体积 · 内存 · 是否可锁语言
        wrap.addView(TextView(this).apply {
            text = spec.summaryText()
            setTextColor(Ui.color(this@MainActivity, R.color.text_soft))
            Ui.textSize(this, R.dimen.fs_body_s)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_2), 0, 0)
        })

        // ④ 详情开关 + 折叠区
        val detail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_2), 0, 0)
        }
        detail.addView(TextView(this).apply {
            text = spec.tagline
            setTextColor(Ui.color(this@MainActivity, R.color.text_soft))
            Ui.textSize(this, R.dimen.fs_body_s)
            setLineSpacing(Ui.dp(this@MainActivity, 2f).toFloat(), 1f)
        })
        detail.addView(TextView(this).apply {
            text = "压缩 ${spec.packedMb} MB → 解压后约 ${spec.unpackedMb} MB · ${spec.ramText()}"
            setTextColor(Ui.color(this@MainActivity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_1), 0, 0)
        })
        detail.addView(TextView(this).apply {
            text = spec.abilityText()
            setTextColor(Ui.color(this@MainActivity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_1), 0, 0)
        })
        detail.addView(TextView(this).apply {
            text = spec.note
            setTextColor(Ui.color(this@MainActivity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_1), 0, 0)
        })
        if (spec.ramMb >= 3000) {
            detail.addView(TextView(this).apply {
                text = "常驻内存约 ${(spec.ramMb / 1000.0)} GB，8 GB 机型可能被系统杀掉，建议 12 GB 以上再下"
                setTextColor(Ui.color(this@MainActivity, R.color.warn))
                Ui.textSize(this, R.dimen.fs_caption)
                setBackgroundResource(R.drawable.bg_pill_warn)
                Ui.pad(this, 10, 7, 10, 7)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Ui.dim(this@MainActivity, R.dimen.space_2)
                }
            })
        }

        val toggle = TextView(this).apply {
            text = "详情 ▾"
            setTextColor(Ui.color(this@MainActivity, R.color.accent))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_2), 0, 0)
            isClickable = true
            setOnClickListener {
                val show = detail.visibility != View.VISIBLE
                detail.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "收起 ▴" else "详情 ▾"
            }
        }
        wrap.addView(toggle)
        wrap.addView(detail)

        // ⑤ 操作按钮
        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_3), 0, 0)
        }
        val dlBtn = uiButton(
            when (st.state) {
                ModelManager.State.READY -> "重新下载"
                ModelManager.State.PARTIAL -> "继续下载"
                ModelManager.State.MISSING -> "下载"
            },
            primary = true, small = true
        )
        if (st.state != ModelManager.State.READY) {
            btns.addView(dlBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        } else {
            btns.addView(uiButton(if (spec.id == settings.modelId) "使用中" else "使用", primary = true, small = true).apply {
                isEnabled = spec.id != settings.modelId
                setOnClickListener {
                    settings = settings.copy(modelId = spec.id).sanitized()
                    saveSettings(); applySettingsToUi(); updateModelCard(); reloadModel()
                    onChange()
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            btns.addView(uiButton("删除", small = true).apply {
                setOnClickListener {
                    models.delete(spec); onChange(); updateModelCard(); toast("已删除 ${spec.short}")
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = Ui.dim(this@MainActivity, R.dimen.space_2)
            })
        }
        wrap.addView(btns)

        bindDownload(spec, status, dlBtn, onChange)
        return wrap
    }

    /** 下载按钮：未开始→下载；下载中→取消；失败→重试；完成后→重新下载 */
    private fun bindDownload(spec: ModelSpec, statusView: TextView, btn: Button, onChange: () -> Unit) {
        var job: ModelManager.Job? = null
        btn.setOnClickListener {
            val running = job
            if (running != null) {
                running.cancel()
                job = null
                btn.text = "继续下载"
                Ui.pill(statusView, Ui.Tone.WARN, "已取消（已下载部分会保留，可续传）")
                onChange()
                return@setOnClickListener
            }
            btn.text = "取消"
            Ui.pill(statusView, Ui.Tone.ACCENT, "准备下载…")
            job = models.download(
                spec,
                onProgress = { done, total, speed, stage ->
                    runOnUiThread {
                        val pct = if (total > 0) (done * 100 / total) else 0
                        Ui.pill(statusView, Ui.Tone.ACCENT, "$stage $pct% · ${Fmt.mb(done)} / ${if (total > 0) Fmt.mb(total) else "?"} · $speed")
                    }
                },
                onDone = { ok, msg ->
                    runOnUiThread {
                        job = null
                        btn.text = if (ok) "重新下载" else "重试"
                        Ui.pill(statusView, if (ok) Ui.Tone.OK else Ui.Tone.ERR, msg)
                        onChange(); updateModelCard()
                        if (ok) toast("${spec.short} 已就绪，点「使用」即可切换")
                    }
                }
            ).start()
        }
    }

    // ---------------- 小工具 ----------------

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** 定稿列表的空态：有记录时隐藏，全清空后显示，避免只有一行「定稿记录」标题 */
    private fun showEmptyFinals(show: Boolean) {
        val existing = listFinals.findViewWithTag<View>("finals-empty")
        if (show) {
            if (existing != null) return
            listFinals.addView(TextView(this).apply {
                tag = "finals-empty"
                text = "还没有定稿。说话或载入音频后，按「定稿当前句」或等 VAD 自动成句。"
                setTextColor(Ui.color(this@MainActivity, R.color.text_dim))
                Ui.textSize(this, R.dimen.fs_caption)
                setPadding(0, Ui.dim(this@MainActivity, R.dimen.space_1), 0, 0)
                setLineSpacing(Ui.dp(this@MainActivity, 3f).toFloat(), 1f)
            })
        } else {
            existing?.let { listFinals.removeView(it) }
        }
    }

    /** 下拉里用短名，避免「本地 NLLB-600M（离线，直译）」被截成「…（离..」 */
    private fun engineShortLabel(id: String): String = when (id) {
        FreeTranslateParse.LOCAL_NLLB -> "本地 NLLB-600M"
        FreeTranslateParse.LOCAL_OPUS -> "本地 OPUS-MT"
        FreeTranslateParse.GEMINI -> "Gemini 云端"
        FreeTranslateParse.GOOGLE -> "Google 免费"
        FreeTranslateParse.MYMEMORY -> "MyMemory 免费"
        else -> FreeTranslateParse.label(id)
    }

    override fun onDestroy() {
        stopAllSources()
        stopPipeline()
        engine.release()
        super.onDestroy()
    }

    // ---------------- 旧式结果回调（规避 activity 1.9 + fragment 1.1 组合下 registry requestCode 越界的崩溃） ----------------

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
        }
    }

    abstract class SimpleSeek : SeekBar.OnSeekBarChangeListener {
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) { onStopTrackingChange() }
        open fun onStopTrackingChange() {}
    }

    abstract class SimpleItemSelected : android.widget.AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
            onSelected(position)
        }
        abstract fun onSelected(position: Int)
    }
}
