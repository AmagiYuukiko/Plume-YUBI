package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlaySubtitleTest {

    @Test
    fun `final entries cap at two and update translation by id`() {
        var s = OverlayState(visible = true, recording = true, source = OverlaySource.SYSTEM)
        s = OverlayReducer.onDraft(s, "Bonjour tout le")
        assertEquals("Bonjour tout le", s.draftText)
        assertTrue(s.hasContent)

        s = OverlayReducer.onFinal(s, "f1", "Bonjour tout le monde.", langTag = "FR → ZH", translating = true)
        assertEquals("", s.draftText)
        assertEquals(1, s.entries.size)
        assertTrue(s.entries[0].translating)

        s = OverlayReducer.onTranslation(s, "f1", "大家好。")
        assertEquals("大家好。", s.entries[0].translation)
        assertFalse(s.entries[0].translating)

        s = OverlayReducer.onFinal(s, "f2", "Comment ça va ?", translating = true)
        s = OverlayReducer.onFinal(s, "f3", "Très bien, merci.", translating = true)
        assertEquals(2, s.entries.size)
        assertEquals(listOf("f2", "f3"), s.entries.map { it.id })

        // Updating an evicted id is a safe no-op
        val before = s
        s = OverlayReducer.onTranslation(s, "f1", "stale")
        assertEquals(before, s)
    }

    @Test
    fun `silence warning only applies to system capture and clears on speech or switch to mic`() {
        var s = OverlayState(visible = true, recording = true, source = OverlaySource.SYSTEM)
        s = OverlayReducer.onSilenceWarning(s, "当前应用禁止内录，点此切外放麦克风")
        assertEquals("当前应用禁止内录，点此切外放麦克风", s.silenceHint)

        // Switching to mic clears silence hint
        val micState = OverlayReducer.onRecordingChanged(s, recording = true, source = OverlaySource.MIC)
        assertNull(micState.silenceHint)

        // Mic mode ignores system silence warnings
        val ignored = OverlayReducer.onSilenceWarning(micState, "should ignore")
        assertNull(ignored.silenceHint)

        // Incoming speech draft also clears silence hint
        val resumed = OverlayReducer.onDraft(s, "Hello")
        assertNull(resumed.silenceHint)
    }

    @Test
    fun `theme and collapsed toggle cleanly`() {
        var s = OverlayState(recording = true, source = OverlaySource.SYSTEM)
        assertEquals(OverlayTheme.DARK_FROST, s.theme)
        assertEquals("内录同传中", s.pillLabel())

        s = OverlayReducer.toggleTheme(s)
        assertEquals(OverlayTheme.PAPER_LIGHT, s.theme)

        s = OverlayReducer.toggleCollapsed(s)
        assertTrue(s.collapsed)
        s = OverlayReducer.onRecordingChanged(s, recording = false, source = OverlaySource.SYSTEM)
        assertEquals("语笔 · 待机", s.pillLabel())
    }

    @Test
    fun `clampPosition and snapToEdge keep overlay inside screen bounds`() {
        val clamped = OverlayReducer.clampPosition(
            x = -200, y = 3000,
            viewWidth = 300, viewHeight = 140,
            screenWidth = 1080, screenHeight = 2400,
            marginPx = 24, topInsetPx = 80
        )
        assertEquals(OverlayPosition(24, 2400 - 140 - 24), clamped)

        val snapLeft = OverlayReducer.snapToEdge(
            x = 200, y = 500,
            viewWidth = 220, viewHeight = 80,
            screenWidth = 1080, screenHeight = 2400,
            marginPx = 20, topInsetPx = 60
        )
        assertEquals(OverlayPosition(20, 500), snapLeft)

        val snapRight = OverlayReducer.snapToEdge(
            x = 700, y = 500,
            viewWidth = 220, viewHeight = 80,
            screenWidth = 1080, screenHeight = 2400,
            marginPx = 20, topInsetPx = 60
        )
        assertEquals(OverlayPosition(1080 - 220 - 20, 500), snapRight)
    }
}
