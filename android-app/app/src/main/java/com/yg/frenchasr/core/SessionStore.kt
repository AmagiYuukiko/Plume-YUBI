package com.yg.frenchasr.core

import java.io.File
import java.util.UUID

/** 持久化的一条定稿对话记录（含双语路由元数据与展示时间） */
data class SavedTurn(
    val id: String,
    val startSec: Double,
    val endSec: Double,
    val text: String,
    val translation: String = "",
    val correctedSource: String = "",
    val model: String = "",
    val language: String = "",
    val inferMs: Long = 0L,
    val targetLang: String = "",
    val speakerSide: String = "",
    val speakerLabel: String = "",
    val wallTime: String = "",
    val detectedLang: String = ""
) {
    fun toFinalLine(): FinalLine = FinalLine(
        id = id,
        startSec = startSec,
        endSec = endSec,
        text = text,
        translation = translation,
        correctedSource = correctedSource,
        model = model,
        language = language,
        inferMs = inferMs,
        targetLang = targetLang,
        speakerSide = speakerSide,
        speakerLabel = speakerLabel
    )

    fun toRouteDecision(): RouteDecision? {
        val side = when (speakerSide) {
            SpeakerSide.A.name -> SpeakerSide.A
            SpeakerSide.B.name -> SpeakerSide.B
            else -> null
        } ?: return null
        val det = detectedLang.ifBlank { language.substringBefore("→").trim() }
        val tgt = targetLang.ifBlank { language.substringAfter("→", "").trim() }
        return RouteDecision(
            side = side,
            detectedLang = det,
            targetLang = tgt,
            detectionSource = BilingualRouter.SOURCE_MANUAL,
            translationSupported = true
        )
    }

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "startSec" to startSec,
        "endSec" to endSec,
        "text" to text,
        "translation" to translation,
        "correctedSource" to correctedSource,
        "model" to model,
        "language" to language,
        "inferMs" to inferMs.toDouble(),
        "targetLang" to targetLang,
        "speakerSide" to speakerSide,
        "speakerLabel" to speakerLabel,
        "wallTime" to wallTime,
        "detectedLang" to detectedLang
    )

    companion object {
        fun fromFinalLine(line: FinalLine, wallTime: String, detectedLang: String = ""): SavedTurn =
            SavedTurn(
                id = line.id,
                startSec = line.startSec,
                endSec = line.endSec,
                text = line.text,
                translation = line.translation,
                correctedSource = line.correctedSource,
                model = line.model,
                language = line.language,
                inferMs = line.inferMs,
                targetLang = line.targetLang,
                speakerSide = line.speakerSide,
                speakerLabel = line.speakerLabel,
                wallTime = wallTime,
                detectedLang = detectedLang
            )

        fun fromMap(m: Map<*, *>): SavedTurn? {
            val text = (m["text"] as? String) ?: return null
            fun s(k: String) = (m[k] as? String) ?: ""
            fun d(k: String) = (m[k] as? Double) ?: 0.0
            return SavedTurn(
                id = s("id").ifBlank { "f1" },
                startSec = d("startSec"),
                endSec = d("endSec"),
                text = text,
                translation = s("translation"),
                correctedSource = s("correctedSource"),
                model = s("model"),
                language = s("language"),
                inferMs = d("inferMs").toLong(),
                targetLang = s("targetLang"),
                speakerSide = s("speakerSide"),
                speakerLabel = s("speakerLabel"),
                wallTime = s("wallTime"),
                detectedLang = s("detectedLang")
            )
        }
    }
}

/** 一段完整的历史对话会话 */
data class ChatSession(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val bilingualMode: Boolean = false,
    val langA: String = "zh",
    val langB: String = "fr",
    val customTitle: Boolean = false,
    val turns: List<SavedTurn> = emptyList()
)

/** 历史列表展示用的轻量摘要 */
data class SessionSummary(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
    val turnCount: Int,
    val bilingualMode: Boolean,
    val langA: String,
    val langB: String
)

/**
 * 纯 Kotlin 本地历史对话存储（每条会话一个 JSON 文件，原子写入防损坏，零 Android 依赖可单测）。
 */
class SessionStore(private val dir: File) {

    fun newId(): String = "s_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().take(6)

    fun save(session: ChatSession) {
        if (!dir.exists()) dir.mkdirs()
        val safeId = sanitizeId(session.id)
        val target = File(dir, "$safeId.json")
        val tmp = File(dir, "$safeId.json.tmp")
        val json = serialize(session)
        tmp.writeText(json, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(json, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun load(id: String): ChatSession? {
        val f = File(dir, "${sanitizeId(id)}.json")
        if (!f.isFile) return null
        val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        return deserialize(raw)
    }

    fun delete(id: String): Boolean {
        val f = File(dir, "${sanitizeId(id)}.json")
        return !f.exists() || f.delete()
    }

    fun listSummaries(): List<SessionSummary> {
        if (!dir.isDirectory) return emptyList()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        val out = ArrayList<SessionSummary>(files.size)
        for (f in files) {
            val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val s = deserialize(raw) ?: continue
            out.add(
                SessionSummary(
                    id = s.id,
                    title = s.title.ifBlank { autoTitle(s.turns) },
                    updatedAtMs = s.updatedAtMs,
                    turnCount = s.turns.size,
                    bilingualMode = s.bilingualMode,
                    langA = s.langA,
                    langB = s.langB
                )
            )
        }
        out.sortByDescending { it.updatedAtMs }
        return out
    }

    companion object {
        private val SAFE_ID_REGEX = Regex("[^A-Za-z0-9_-]")

        fun sanitizeId(id: String): String =
            id.replace(SAFE_ID_REGEX, "").ifBlank { "session" }.take(64)

        fun autoTitle(turns: List<SavedTurn>): String {
            val first = turns.firstOrNull { it.text.isNotBlank() }?.text?.trim().orEmpty()
            if (first.isEmpty()) return "新对话"
            val singleLine = first.replace('\n', ' ').replace('\r', ' ').trim()
            return if (singleLine.length > 22) singleLine.take(22) + "…" else singleLine
        }

        fun serialize(session: ChatSession): String {
            val map = linkedMapOf<String, Any?>(
                "id" to session.id,
                "title" to session.title,
                "createdAtMs" to session.createdAtMs.toDouble(),
                "updatedAtMs" to session.updatedAtMs.toDouble(),
                "bilingualMode" to session.bilingualMode,
                "langA" to session.langA,
                "langB" to session.langB,
                "customTitle" to session.customTitle,
                "turns" to session.turns.map { it.toMap() }
            )
            return MiniJson.stringify(map)
        }

        fun deserialize(json: String): ChatSession? {
            val o = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return null
            val id = (o["id"] as? String)?.takeIf { it.isNotBlank() } ?: return null
            val title = (o["title"] as? String) ?: ""
            val created = (o["createdAtMs"] as? Double)?.toLong() ?: 0L
            val updated = (o["updatedAtMs"] as? Double)?.toLong() ?: created
            val bi = (o["bilingualMode"] as? Boolean) ?: false
            val langA = (o["langA"] as? String) ?: "zh"
            val langB = (o["langB"] as? String) ?: "fr"
            val customTitle = (o["customTitle"] as? Boolean) ?: false
            val rawTurns = (o["turns"] as? List<*>) ?: emptyList<Any?>()
            val turns = rawTurns.mapNotNull { (it as? Map<*, *>)?.let { m -> SavedTurn.fromMap(m) } }
            return ChatSession(
                id = id,
                title = title.ifBlank { autoTitle(turns) },
                createdAtMs = created,
                updatedAtMs = updated,
                bilingualMode = bi,
                langA = langA,
                langB = langB,
                customTitle = customTitle,
                turns = turns
            )
        }
    }
}
