package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun saveLoadListAndDeleteRoundTrip() {
        val store = SessionStore(tmp.newFolder("sessions"))
        val t1 = SavedTurn(
            id = "f1",
            startSec = 0.0,
            endSec = 2.4,
            text = "您好，先生，请问有什么可以帮您？",
            translation = "Bonjour monsieur, comment puis-je vous aider ?",
            model = "Cohere",
            language = "zh → fr",
            inferMs = 310L,
            targetLang = "fr",
            speakerSide = "A",
            wallTime = "11:38",
            detectedLang = "zh"
        )
        val t2 = SavedTurn(
            id = "f2",
            startSec = 3.0,
            endSec = 5.1,
            text = "Bonjour, je cherche la salle B.",
            translation = "你好，我在找 B 会议室。",
            model = "Cohere",
            language = "fr → zh",
            inferMs = 290L,
            targetLang = "zh",
            speakerSide = "B",
            wallTime = "11:39",
            detectedLang = "fr"
        )

        val older = ChatSession(
            id = "s_old",
            title = "旧对话",
            createdAtMs = 1000L,
            updatedAtMs = 2000L,
            bilingualMode = false,
            turns = listOf(t1)
        )
        val newer = ChatSession(
            id = "s_new",
            title = SessionStore.autoTitle(listOf(t1, t2)),
            createdAtMs = 3000L,
            updatedAtMs = 5000L,
            bilingualMode = true,
            langA = "zh",
            langB = "fr",
            turns = listOf(t1, t2)
        )
        store.save(older)
        store.save(newer)

        val list = store.listSummaries()
        assertEquals(2, list.size)
        assertEquals("s_new", list[0].id)
        assertEquals(2, list[0].turnCount)
        assertTrue(list[0].bilingualMode)
        assertEquals("s_old", list[1].id)

        val loaded = store.load("s_new")
        assertNotNull(loaded)
        assertEquals(2, loaded!!.turns.size)
        assertEquals("zh", loaded.turns[0].detectedLang)
        assertEquals(SpeakerSide.A, loaded.turns[0].toRouteDecision()?.side)
        assertEquals(SpeakerSide.B, loaded.turns[1].toRouteDecision()?.side)
        assertEquals("fr", loaded.turns[0].toRouteDecision()?.targetLang)
        assertEquals("zh", loaded.turns[1].toRouteDecision()?.targetLang)

        assertTrue(store.delete("s_old"))
        assertNull(store.load("s_old"))
        assertEquals(1, store.listSummaries().size)
    }

    @Test
    fun autoTitleTruncatesLongTextAndHandlesEmpty() {
        assertEquals("新对话", SessionStore.autoTitle(emptyList()))
        val longTurn = SavedTurn("f1", 0.0, 1.0, "这是一段非常非常长的测试语音转写句子用来验证自动截断标题逻辑")
        val title = SessionStore.autoTitle(listOf(longTurn))
        assertTrue(title.endsWith("…"))
        assertEquals(23, title.length)
    }
}
