package com.example.myasr

import com.example.myasr.context.speech.domain.StreamingVadProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * P0-1: Acoustic Robustness & Adaptive VAD Stress Evaluation.
 *
 * Feeds real 16kHz PCM speech from `eval/audio/item_0001..0010.wav` (with synthetic
 * fallback only if WAV assets are missing) mixed with controlled pink-ish noise at
 * clean / 20dB / 10dB / 5dB SNR, pure ambient noise, and typing-suppressed impulses
 * directly into the real production `StreamingVadProcessor`.
 */
class AcousticRobustnessEvaluationTest {

    private val sampleRate = 16000
    private val chunkSize = 1024

    private fun resolveRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "docs/manifest.yaml").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("Cannot locate repo root from ${System.getProperty("user.dir")}")
    }

    private fun readWavPcm16(file: File): ShortArray {
        val bytes = file.readBytes()
        // Parse standard RIFF/WAVE header to find 'data' chunk
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            offset += 8
            if (id == "data") {
                val end = minOf(bytes.size, offset + size)
                val samples = ShortArray((end - offset) / 2)
                ByteBuffer.wrap(bytes, offset, samples.size * 2)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                    .get(samples)
                return samples
            }
            offset += size + (size and 1)
        }
        throw IllegalArgumentException("No data chunk found in WAV: ${file.absolutePath}")
    }

    private fun loadSpeechClips(): List<ShortArray> {
        val repoRoot = resolveRepoRoot()
        val wavs = (1..10).map { File(repoRoot, String.format("eval/audio/item_%04d.wav", it)) }
            .filter { it.isFile }
        if (wavs.isNotEmpty()) {
            return wavs.map { readWavPcm16(it) }
        }
        // Fallback synthetic voiced signal if WAV assets are absent in a minimal checkout
        return (1..5).map { idx ->
            ShortArray(sampleRate * 2) { n ->
                val env = if (n in 1600 until (sampleRate * 2 - 1600)) 1.0 else 0.0
                (env * 5000.0 * sin(2.0 * PI * (220.0 + idx * 25.0) * n / sampleRate)).toInt().toShort()
            }
        }
    }

    private fun rms(samples: ShortArray): Double {
        if (samples.isEmpty()) return 0.0
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s.toDouble()
        return sqrt(sum / samples.size)
    }

    private fun mixNoiseSnr(signal: ShortArray, snrDb: Double, seed: Long): ShortArray {
        val rng = Random(seed)
        val sigRms = rms(signal)
        if (sigRms <= 1e-6) return signal.copyOf()
        val noise = DoubleArray(signal.size)
        var prev = 0.0
        var sumSq = 0.0
        for (i in signal.indices) {
            prev = 0.65 * prev + 0.35 * rng.nextGaussian()
            noise[i] = prev
            sumSq += prev * prev
        }
        val noiseRms = sqrt(sumSq / noise.size).coerceAtLeast(1e-9)
        val scale = (sigRms / 10.0.pow(snrDb / 20.0)) / noiseRms
        return ShortArray(signal.size) { i ->
            (signal[i] + noise[i] * scale).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private fun feedToVad(vad: StreamingVadProcessor, samples: ShortArray, trailingSilenceMs: Int = 700): Int {
        var captured = 0
        vad.reset()
        vad.onSpeechChunkCaptured = { captured++ }
        val silenceSamples = ShortArray((sampleRate * trailingSilenceMs) / 1000)
        val full = ShortArray(samples.size + silenceSamples.size)
        System.arraycopy(samples, 0, full, 0, samples.size)
        var offset = 0
        while (offset < full.size) {
            val end = minOf(full.size, offset + chunkSize)
            val chunk = full.copyOfRange(offset, end)
            vad.processSamples(chunk, chunk.size)
            offset = end
        }
        return captured
    }

    @Test
    fun testVadMaintainsHighRecallUnderControlledNoise() {
        val clips = loadSpeechClips()
        val vad = StreamingVadProcessor(sampleRate = sampleRate)

        for (snr in listOf(Double.POSITIVE_INFINITY, 20.0, 10.0, 5.0)) {
            var detected = 0
            for ((idx, clip) in clips.withIndex()) {
                val input = if (snr.isInfinite()) clip else mixNoiseSnr(clip, snr, 5000L + idx)
                val chunks = feedToVad(vad, input)
                if (chunks > 0) detected++
            }
            val recallPct = 100.0 * detected / clips.size
            val label = if (snr.isInfinite()) "clean" else "${snr.toInt()}dB"
            println("[AcousticRobustness] SNR=$label recall=$detected/${clips.size} (${String.format("%.1f", recallPct)}%) finalFloor=${vad.noiseFloor}")
            assertTrue("Noise floor must stay bounded (<= 0.035f), was ${vad.noiseFloor}", vad.noiseFloor <= 0.035f)
            if (snr >= 10.0) {
                assertTrue("Speech recall at SNR=$label ($recallPct%) must be >= 90%", recallPct >= 90.0)
            }
        }
    }

    @Test
    fun testPureAmbientNoiseAndTypingImpulsesTriggerZeroFalseChunks() {
        val vad = StreamingVadProcessor(sampleRate = sampleRate)
        var falseTriggers = 0

        for (trial in 0 until 8) {
            val rng = Random(9100L + trial)
            val amp = 240.0 + trial * 30.0
            var prev = 0.0
            val ambient = ShortArray(sampleRate * 4) {
                prev = 0.70 * prev + 0.30 * rng.nextGaussian() * amp
                prev.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            if (feedToVad(vad, ambient, trailingSilenceMs = 500) > 0) {
                falseTriggers++
            }
        }

        // Keystroke impulse bursts while typing suppression is active
        vad.reset()
        var impulseChunks = 0
        vad.onSpeechChunkCaptured = { impulseChunks++ }
        val impulse = ShortArray(chunkSize) { 10000 }
        val silence = ShortArray(chunkSize) { 0 }
        repeat(5) {
            vad.notifyUserTyping(durationMs = 500L)
            vad.processSamples(impulse, impulse.size)
            vad.processSamples(impulse, impulse.size)
            repeat(8) { vad.processSamples(silence, silence.size) }
        }
        falseTriggers += impulseChunks

        assertEquals("Ambient noise & suppressed keystroke impulses must cause 0 false triggers", 0, falseTriggers)
    }
}
