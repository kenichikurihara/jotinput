package com.example.myasr

import com.example.myasr.context.ime.domain.EditorBridge
import com.example.myasr.context.ime.domain.StreamingPrefixAligner
import com.example.myasr.context.ime.domain.VoiceTouchInputArbitrator
import com.example.myasr.context.speech.domain.EnglishVoicePostProcessor
import com.example.myasr.context.speech.domain.JapanesePunctuationEngine
import com.example.myasr.context.speech.infrastructure.AudioRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingPrefixAlignerTest {

    private class MockEditorBridge : EditorBridge {
        var committedText: String = ""
        var composingSpan: String = ""
        val fullVisibleText: String get() = committedText + composingSpan

        override fun beginBatchEdit(): Boolean = true
        override fun endBatchEdit(): Boolean = true
        override fun setComposingText(text: String, newCursorPosition: Int): Boolean {
            composingSpan = text
            return true
        }
        override fun commitText(text: String, newCursorPosition: Int): Boolean {
            committedText += text
            composingSpan = ""
            return true
        }
        override fun finishComposingText(): Boolean {
            committedText += composingSpan
            composingSpan = ""
            return true
        }
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0 && committedText.isNotEmpty()) {
                val keep = (committedText.length - beforeLength).coerceAtLeast(0)
                committedText = committedText.substring(0, keep)
            }
            return true
        }
        override fun getTextBeforeCursor(length: Int, flags: Int): String {
            val combined = fullVisibleText
            return if (combined.length <= length) combined else combined.takeLast(length)
        }
        override fun getSelectedText(flags: Int): String? = null
    }

    @Test
    fun `BizReach exact reproduction aligns past upstream mutation without duplicating`() {
        val committed =
            "ビズリーチはたくさんの会社からセキュリティーチェックシートを受け取って返信していたしまた使用しているたくさんの再発業者に対して"
        val mutatedPrefix =
            "ビズリーチはたくさんの会社からセキュリティーチェックシートを受け取って返信していたしまた使用しているたくさんの左圧業者に対して"
        val tail = "セキュリティーチェックシートを送っていた"
        val currentFullText = mutatedPrefix + tail

        val alignedEnd = StreamingPrefixAligner.alignCommittedPrefixEnd(committed, currentFullText)
        assertEquals(mutatedPrefix.length, alignedEnd)
        assertEquals(tail, currentFullText.substring(alignedEnd))
    }

    @Test
    fun `BizReach multi-step continuation continues freezing uncommitted tail after mutation`() {
        val editor = MockEditorBridge()
        val arbitrator = VoiceTouchInputArbitrator()
        val genId = arbitrator.streamingGenerationId

        val initial =
            "ビズリーチはたくさんの会社からセキュリティーチェックシートを受け取って返信していたしまた使用しているたくさんの再発業者に対して"
        val stepsBeforeMutation = listOf(
            initial + "セキュリティーチェックシート",
            initial + "セキュリティーチェックシートを",
            initial + "セキュリティーチェックシートを送"
        )
        for (raw in stepsBeforeMutation) {
            val proj = arbitrator.projectUncommittedTail(raw)
            arbitrator.recordUncommittedTailHistory(proj.uncommittedTail)
            val (tailFrozen, tailActive) = JapanesePunctuationEngine.extractMorphemeAwareFreezePrefix(
                history = arbitrator.streamingInferenceHistory,
                currentFormatted = proj.uncommittedTail,
                minConsecutiveSteps = 3,
                protectTrailingChars = 12
            )
            val fullFrozen = if (tailFrozen.isNotEmpty()) raw.substring(0, proj.effectiveStart + tailFrozen.length) else ""
            arbitrator.onStreamingStepResult(editor, raw, genId, fullFrozen, tailActive)
        }
        assertEquals(initial, arbitrator.streamingCommittedPrefix)
        assertEquals(initial, editor.committedText)

        val mutatedBase =
            "ビズリーチはたくさんの会社からセキュリティーチェックシートを受け取って返信していたしまた使用しているたくさんの左圧業者に対して"
        val continuationSteps = listOf(
            mutatedBase + "セキュリティーチェックシートを送って",
            mutatedBase + "セキュリティーチェックシートを送っていた",
            mutatedBase + "セキュリティーチェックシートを送っていたのです",
            mutatedBase + "セキュリティーチェックシートを送っていたのです。"
        )
        for (raw in continuationSteps) {
            val proj = arbitrator.projectUncommittedTail(raw)
            assertFalse(
                "Uncommitted tail must not re-include ビズリーチは",
                proj.uncommittedTail.contains("ビズリーチ")
            )
            arbitrator.recordUncommittedTailHistory(proj.uncommittedTail)
            val (tailFrozen, tailActive) = JapanesePunctuationEngine.extractMorphemeAwareFreezePrefix(
                history = arbitrator.streamingInferenceHistory,
                currentFormatted = proj.uncommittedTail,
                minConsecutiveSteps = 3,
                protectTrailingChars = 12
            )
            val fullFrozen = if (tailFrozen.isNotEmpty()) raw.substring(0, proj.effectiveStart + tailFrozen.length) else ""
            arbitrator.onStreamingStepResult(editor, raw, genId, fullFrozen, tailActive)
        }

        arbitrator.commitActiveStreamingComposing(editor)
        val finalText = editor.fullVisibleText
        assertEquals(1, finalText.split("ビズリーチ").size - 1)
        assertEquals(initial + "セキュリティーチェックシートを送っていたのです。", finalText)
    }

    @Test
    fun `length-changing upstream mutations align cleanly to post-mutation boundary`() {
        val committedShorter = "使用しているたくさんのサース業者に対して"
        val longerFull = "使用しているたくさんの再発業者に対してセキュリティーチェック"
        val end1 = StreamingPrefixAligner.alignCommittedPrefixEnd(committedShorter, longerFull)
        assertEquals("使用しているたくさんの再発業者に対して".length, end1)
        assertEquals("セキュリティーチェック", longerFull.substring(end1))

        val committedLonger = "使用しているたくさんの再発業者に対して"
        val shorterFull = "使用しているたくさんのサース業者に対してセキュリティーチェック"
        val end2 = StreamingPrefixAligner.alignCommittedPrefixEnd(committedLonger, shorterFull)
        assertEquals("使用しているたくさんのサース業者に対して".length, end2)
        assertEquals("セキュリティーチェック", shorterFull.substring(end2))
    }

    @Test
    fun `upstream punctuation insertion and deletion align cleanly`() {
        val noCommaCommitted = "昨日は天気が良かったので"
        val withCommaFull = "昨日は天気が良かったので、家族と一緒に"
        val endInsert = StreamingPrefixAligner.alignCommittedPrefixEnd(noCommaCommitted, withCommaFull)
        assertEquals(noCommaCommitted.length, endInsert)
        assertEquals("、家族と一緒に", withCommaFull.substring(endInsert))

        val commaCommitted = "昨日は天気が、"
        val noCommaFull = "昨日は天気が良い"
        val endDelete1 = StreamingPrefixAligner.alignCommittedPrefixEnd(commaCommitted, noCommaFull)
        assertEquals("昨日は天気が".length, endDelete1)
        assertEquals("良い", noCommaFull.substring(endDelete1))

        val periodCommitted = "お疲れ様です。"
        val linkedFull = "お疲れ様ですが、確認をお願いします"
        val endDelete2 = StreamingPrefixAligner.alignCommittedPrefixEnd(periodCommitted, linkedFull)
        assertEquals("お疲れ様です".length, endDelete2)
        assertEquals("が、確認をお願いします", linkedFull.substring(endDelete2))
    }

    @Test
    fun `mutation at very end of committedPrefix does not skip or repeat tail`() {
        val committed = "使用しているたくさんの再発"
        val current = "使用しているたくさんの左圧業者に対して"
        val alignedEnd = StreamingPrefixAligner.alignCommittedPrefixEnd(committed, current)
        assertEquals("使用しているたくさんの左圧".length, alignedEnd)
        assertEquals("業者に対して", current.substring(alignedEnd))
    }

    @Test
    fun `repeated phrase inside utterance anchors at first occurrence`() {
        val committed = "たくさんの会社からセキュリティーチェックシートを受け取ってまた多くの会社に"
        val mutated = "多くの会社からセキュリティーチェックシートを受け取ってまた多くの会社にセキュリティーチェックシートを送っていた"
        val alignedEnd = StreamingPrefixAligner.alignCommittedPrefixEnd(committed, mutated)
        assertEquals("多くの会社からセキュリティーチェックシートを受け取ってまた多くの会社に".length, alignedEnd)
        assertEquals("セキュリティーチェックシートを送っていた", mutated.substring(alignedEnd))
    }

    @Test
    fun `transient shorter ASR decode produces empty tail without repeating`() {
        val editor = MockEditorBridge()
        val arbitrator = VoiceTouchInputArbitrator()
        val genId = arbitrator.streamingGenerationId

        val initial = "今日は天気が良いですね"
        arbitrator.onStreamingStepResult(editor, initial, genId, "今日は天気が", "良いですね")
        assertEquals("今日は天気が", arbitrator.streamingCommittedPrefix)

        // Transient shrink shorter than committedPrefix
        arbitrator.onStreamingStepResult(editor, "今日は天気", genId, "", "")
        assertEquals("", editor.composingSpan)
        assertEquals("今日は天気が", editor.fullVisibleText)
    }

    @Test
    fun `English streaming handles comma insertion case flip word spaces and pinned base context`() {
        val editor = MockEditorBridge()
        editor.commitText("Prior sentence.", 1)
        val arbitrator = VoiceTouchInputArbitrator()
        val genId = arbitrator.streamingGenerationId

        val baseCtx = arbitrator.resolveStreamingBaseContext(editor)
        assertEquals("Prior sentence.", baseCtx)
        arbitrator.lockStreamingBaseContextIfUnset(baseCtx)

        // Step 1-3: EnglishVoicePostProcessor adds single leading space after period
        val s1 = EnglishVoicePostProcessor.format("Hello world this is a test", baseCtx)
        assertEquals(" Hello world this is a test", s1)

        for (step in listOf(
            " Hello world this is a",
            " Hello world this is a test",
            " Hello world this is a test case"
        )) {
            val proj = arbitrator.projectUncommittedTail(step)
            arbitrator.recordUncommittedTailHistory(proj.uncommittedTail)
            val (tailFrozen, tailActive) = EnglishVoicePostProcessor.extractWordAwareFreezePrefix(
                history = arbitrator.streamingInferenceHistory,
                currentFormatted = proj.uncommittedTail,
                minConsecutiveSteps = 3,
                protectTrailingChars = 12
            )
            val fullFrozen = if (tailFrozen.isNotEmpty()) step.substring(0, proj.effectiveStart + tailFrozen.length) else ""
            arbitrator.onStreamingStepResult(editor, step, genId, fullFrozen, tailActive)
        }
        assertEquals(" Hello world this is", arbitrator.streamingCommittedPrefix)
        // Base context remains pinned (does NOT re-read "Prior sentence. Hello world this is...")
        assertEquals("Prior sentence.", arbitrator.resolveStreamingBaseContext(editor))

        // Upstream comma insertion + capitalization flip inside frozen prefix
        val drifted = " hello, world this is a test case working"
        val projAfterDrift = arbitrator.projectUncommittedTail(drifted)
        assertEquals(" a test case working", projAfterDrift.uncommittedTail)
        arbitrator.onStreamingStepResult(editor, drifted, genId, "", "")
        assertEquals("Prior sentence. Hello world this is a test case working", editor.fullVisibleText)
    }

    @Test
    fun `hasStreamingSessionOutput detects frozen prefix even when active composing is empty`() {
        val editor = MockEditorBridge()
        val arbitrator = VoiceTouchInputArbitrator()
        val genId = arbitrator.streamingGenerationId

        arbitrator.onStreamingStepResult(editor, "今日は天気が", genId, "今日は天気が", "")
        assertFalse(arbitrator.isStreamingComposing())
        assertTrue(arbitrator.hasStreamingSessionOutput())
        assertEquals("今日は天気が", editor.committedText)
        assertEquals("", editor.composingSpan)

        // Committing active streaming composing with empty active span cleans up state cleanly
        arbitrator.commitActiveStreamingComposing(editor)
        assertFalse(arbitrator.hasStreamingSessionOutput())
        assertEquals("今日は天気が", editor.fullVisibleText)
    }

    @Test
    fun `AudioRecorder tryRolloverStreamingUtteranceIfQuiet succeeds only when silent and no new speech arrived`() {
        val recorder = AudioRecorder(sampleRate = 16000)
        recorder.isStreamingMode = true

        val speechChunk = ShortArray(1024) { idx ->
            (Math.sin(2.0 * Math.PI * 440.0 * idx / 16000.0) * 8000).toInt().toShort()
        }
        val silenceChunk = ShortArray(1024) { 0 }

        // 1. Feed 1.5s speech + 1.0s silence
        repeat(24) { recorder.feedAudioData(speechChunk, speechChunk.size) }
        repeat(16) { recorder.feedAudioData(silenceChunk, silenceChunk.size) }

        val snap1 = recorder.getSnapshotWithMetadata()
        assertTrue(snap1.audioDurationMs >= 2000L)
        assertTrue(snap1.trailingSilenceMs >= 900L)
        assertTrue(snap1.lastSpeechEndSampleIndex > 0L)

        // 2. Simulate new speech arriving WHILE ASR ran on snap1 -> rollover MUST abort!
        recorder.feedAudioData(speechChunk, speechChunk.size)
        val aborted = recorder.tryRolloverStreamingUtteranceIfQuiet(
            expectedLastSpeechCursor = snap1.lastSpeechEndSampleIndex,
            minSilenceMs = 900L
        )
        assertFalse("Rollover must abort if new speech arrived after snapshot", aborted)
        assertTrue("Unflushed speech must be preserved after aborted rollover", recorder.hasUnflushedSpeech())

        // 3. Feed 1.0s silence again and take fresh snapshot -> rollover MUST succeed!
        repeat(16) { recorder.feedAudioData(silenceChunk, silenceChunk.size) }
        val snap2 = recorder.getSnapshotWithMetadata()
        val rolledOver = recorder.tryRolloverStreamingUtteranceIfQuiet(
            expectedLastSpeechCursor = snap2.lastSpeechEndSampleIndex,
            minSilenceMs = 900L
        )
        assertTrue("Rollover must succeed when silence meets threshold and no new speech arrived", rolledOver)
        assertFalse("Buffer must be cleared after rollover", recorder.hasUnflushedSpeech())
        assertTrue(recorder.getSnapshotSamples().isEmpty())
    }
}
