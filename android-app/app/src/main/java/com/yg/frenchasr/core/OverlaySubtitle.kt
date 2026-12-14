package com.yg.frenchasr.core

/**
 * 全局实时同传悬浮窗的纯 Kotlin 状态机（零 Android 依赖，可直接 JVM 单测）。
 *
 * 设计目标：
 *  - 展开态显示最多 2 条最新双语字幕（原文 + 译文）以及实时推理草稿；
 *  - 收起态缩为边缘呼吸胶囊，自动吸附左右屏幕边缘；
 *  - 当系统内录被目标 App（如微信语音/运营商通话）静音拦截时，展示一键切麦克风的引导横幅；
 *  - 所有拖拽坐标与吸附位置在纯逻辑层钳位，避免把浮窗拖出屏幕找不回来。
 */
enum class OverlayTheme {
    /** 曜石磨砂黑：看视频/网课/会议时对比度高、不刺眼 */
    DARK_FROST,
    /** 暖纸磨砂白：延续 Plume 主界面视觉风格 */
    PAPER_LIGHT;

    fun toggled(): OverlayTheme = if (this == DARK_FROST) PAPER_LIGHT else DARK_FROST
}

enum class OverlaySource(val label: String) {
    SYSTEM("系统内录"),
    MIC("麦克风")
}

data class OverlayEntry(
    val id: String,
    val sourceText: String,
    val translation: String = "",
    val langTag: String = "",
    val translating: Boolean = false
)

data class OverlayPosition(val x: Int, val y: Int)

data class OverlayState(
    val visible: Boolean = false,
    val collapsed: Boolean = false,
    val recording: Boolean = false,
    val theme: OverlayTheme = OverlayTheme.DARK_FROST,
    val source: OverlaySource = OverlaySource.MIC,
    val entries: List<OverlayEntry> = emptyList(),
    val draftText: String = "",
    val silenceHint: String? = null
) {
    /** 当前应展示在字幕区的最新定稿（最多保留 2 条，避免遮挡视频/会议界面） */
    val hasContent: Boolean get() = entries.isNotEmpty() || draftText.isNotBlank()

    /** 收起胶囊上的极简状态文案 */
    fun pillLabel(): String = when {
        !recording -> "语笔 · 待机"
        draftText.isNotBlank() -> "正在同传…"
        source == OverlaySource.SYSTEM -> "内录同传中"
        else -> "同传聆听中"
    }
}

object OverlayReducer {

    const val MAX_ENTRIES = 2

    fun onDraft(state: OverlayState, text: String): OverlayState {
        val clean = text.trim()
        return state.copy(
            draftText = clean,
            silenceHint = if (clean.isNotEmpty()) null else state.silenceHint
        )
    }

    fun onFinal(
        state: OverlayState,
        id: String,
        sourceText: String,
        langTag: String = "",
        translating: Boolean = false
    ): OverlayState {
        val clean = sourceText.trim()
        if (clean.isEmpty()) return state
        val existingIdx = state.entries.indexOfFirst { it.id == id }
        val next = if (existingIdx >= 0) {
            val updated = state.entries.toMutableList()
            val prev = updated[existingIdx]
            updated[existingIdx] = prev.copy(
                sourceText = clean,
                langTag = langTag.trim(),
                translating = translating
            )
            updated
        } else {
            (state.entries + OverlayEntry(
                id = id,
                sourceText = clean,
                langTag = langTag.trim(),
                translating = translating
            )).takeLast(MAX_ENTRIES)
        }
        return state.copy(entries = next, draftText = "", silenceHint = null)
    }

    fun onTranslation(state: OverlayState, id: String, translation: String): OverlayState {
        val clean = translation.trim()
        val idx = state.entries.indexOfFirst { it.id == id }
        if (idx < 0) return state
        val updated = state.entries.toMutableList()
        updated[idx] = updated[idx].copy(translation = clean, translating = false)
        return state.copy(entries = updated)
    }

    fun onTranslationFailed(state: OverlayState, id: String): OverlayState {
        val idx = state.entries.indexOfFirst { it.id == id }
        if (idx < 0) return state
        val updated = state.entries.toMutableList()
        updated[idx] = updated[idx].copy(translating = false)
        return state.copy(entries = updated)
    }

    fun onRecordingChanged(state: OverlayState, recording: Boolean, source: OverlaySource): OverlayState =
        state.copy(
            recording = recording,
            source = source,
            draftText = if (recording) state.draftText else "",
            silenceHint = if (!recording || source == OverlaySource.MIC) null else state.silenceHint
        )

    fun onSilenceWarning(state: OverlayState, hint: String): OverlayState {
        if (state.source != OverlaySource.SYSTEM) return state
        return state.copy(silenceHint = hint.trim().ifEmpty { null })
    }

    fun toggleTheme(state: OverlayState): OverlayState = state.copy(theme = state.theme.toggled())

    fun toggleCollapsed(state: OverlayState): OverlayState = state.copy(collapsed = !state.collapsed)

    fun clearTranscript(state: OverlayState): OverlayState =
        state.copy(entries = emptyList(), draftText = "", silenceHint = null)

    /** 将浮窗左上角坐标钳位到安全可视区域内，避免拖出屏幕外。 */
    fun clampPosition(
        x: Int,
        y: Int,
        viewWidth: Int,
        viewHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        marginPx: Int = 0,
        topInsetPx: Int = 0
    ): OverlayPosition {
        val maxX = (screenWidth - viewWidth - marginPx).coerceAtLeast(marginPx)
        val maxY = (screenHeight - viewHeight - marginPx).coerceAtLeast(topInsetPx + marginPx)
        return OverlayPosition(
            x = x.coerceIn(marginPx, maxX),
            y = y.coerceIn(topInsetPx + marginPx, maxY)
        )
    }

    /** 收起为胶囊后，按水平中心偏向自动吸附到左边缘或右边缘。 */
    fun snapToEdge(
        x: Int,
        y: Int,
        viewWidth: Int,
        viewHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        marginPx: Int,
        topInsetPx: Int = 0
    ): OverlayPosition {
        val clamped = clampPosition(x, y, viewWidth, viewHeight, screenWidth, screenHeight, marginPx, topInsetPx)
        val centerX = clamped.x + viewWidth / 2
        val snappedX = if (centerX < screenWidth / 2) {
            marginPx
        } else {
            (screenWidth - viewWidth - marginPx).coerceAtLeast(marginPx)
        }
        return OverlayPosition(snappedX, clamped.y)
    }
}
