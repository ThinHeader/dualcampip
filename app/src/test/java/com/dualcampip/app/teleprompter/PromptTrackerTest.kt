package com.dualcampip.app.teleprompter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptTokenizerTest {
    @Test
    fun splitsChinesePerCharacterAndKeepsOffsets() {
        val raw = "你好，世界"
        val tokens = ScriptTokenizer.tokenize(raw)

        assertEquals(listOf("你", "好", "世", "界"), tokens.map { it.text })
        assertEquals("你", raw.substring(tokens[0].start, tokens[0].end))
        assertEquals("界", raw.substring(tokens[3].start, tokens[3].end))
    }

    @Test
    fun groupsLatinWordsAndLowercasesThem() {
        val tokens = ScriptTokenizer.tokenize("Hello, WORLD 2026")

        assertEquals(listOf("hello", "world", "2026"), tokens.map { it.text })
    }

    @Test
    fun skipsPunctuationAndWhitespaceButKeepsOriginalIndices() {
        val raw = "第一句。\n第二句！"
        val tokens = ScriptTokenizer.tokenize(raw)

        assertEquals(listOf("第", "一", "句", "第", "二", "句"), tokens.map { it.text })
        assertEquals(5, tokens[3].start)
        assertTrue(raw.substring(tokens[3].start, tokens[3].end) == "第")
    }
}

class PromptTrackerTest {
    private val script = "今天我们来聊聊提词器怎么用"

    @Test
    fun advancesThroughAGrowingPartialResult() {
        val tracker = PromptTracker(script)

        val first = tracker.update("今天我们来聊聊提词器")
        assertTrue(first.advanced)
        assertEquals(10, first.cursor)

        val second = tracker.update("今天我们来聊聊提词器怎么用")
        assertEquals(13, second.cursor)
        assertTrue(tracker.finished)
    }

    @Test
    fun toleratesOneWrongCharacter() {
        val tracker = PromptTracker("提词器会根据你说话的进度自动滚动")

        val match = tracker.update("提词器会跟据你说话进度自动滚动")

        assertTrue(match.advanced)
        assertTrue("score=${match.score}", match.score > 0.7f)
        assertEquals(16, match.cursor)
    }

    @Test
    fun ignoresUnrelatedSpeech() {
        val tracker = PromptTracker(script)

        val match = tracker.update("今天天气不错")

        assertFalse(match.advanced)
        assertEquals(0, match.cursor)
    }

    @Test
    fun repeatedPartialDoesNotMoveTwice() {
        val tracker = PromptTracker(script)
        tracker.update("今天我们来聊聊提词器")
        val before = tracker.cursor

        val repeat = tracker.update("今天我们来聊聊提词器")

        assertFalse(repeat.advanced)
        assertEquals(before, tracker.cursor)
    }

    @Test
    fun neverMovesBackwards() {
        val tracker = PromptTracker(script)
        tracker.update("今天我们来聊聊提词器")
        val advanced = tracker.cursor

        tracker.update("不好意思说错了")

        assertEquals(advanced, tracker.cursor)
    }

    @Test
    fun manualSeekAndStepStayInsideTheScript() {
        val tracker = PromptTracker(script)

        tracker.seekTo(5)
        assertEquals(5, tracker.cursor)

        tracker.step(-2)
        assertEquals(3, tracker.cursor)

        tracker.step(-100)
        assertEquals(0, tracker.cursor)

        tracker.seekTo(999)
        assertEquals(13, tracker.cursor)
    }

    @Test
    fun tracksLatinWords() {
        val tracker = PromptTracker("Hello world, this is a test")

        val match = tracker.update("hello world this is")

        assertEquals(4, match.cursor)
        assertTrue(match.advanced)
    }

    @Test
    fun advancesOnAShortFinalRemainder() {
        val tracker = PromptTracker("好的")

        val match = tracker.update("好的")

        assertEquals(2, match.cursor)
        assertTrue(match.advanced)
    }
}
