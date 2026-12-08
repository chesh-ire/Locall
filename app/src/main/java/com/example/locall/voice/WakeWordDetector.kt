package com.example.locall.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.sqrt

class WakeWordDetector(
    modelsDir: File,
    private val threshold: Float = 0.5f,
    /** int16 RMS below which a chunk counts as silence for the energy gate. Tune from the WakeWord log. */
    private val gateRms: Double = 60.0,
) {
    companion object {
        private const val TAG = "WakeWord"
        const val CHUNK_SAMPLES = 1280
        private const val MEL_BINS = 32
        private const val EMB_WINDOW = 76
        private const val EMB_DIM = 96
        private const val WW_WINDOW = 16
        /** ~1.5 s at 80 ms/chunk: keep scoring this long after the last loud chunk. */
        private const val HANGOVER_CHUNKS = 19
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    private val sessionOpts = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(1)
        setInterOpNumThreads(1)
    }

    private val melSession = loadSession(File(modelsDir, "melspectrogram.onnx"))
    private val embSession = loadSession(File(modelsDir, "embedding_model.onnx"))
    private val wwSession = loadSession(File(modelsDir, "hey_locall.onnx"))

    private val melInput = melSession.inputNames.first()
    private val embInput = embSession.inputNames.first()
    private val wwInput = wwSession.inputNames.first()

    // ── Energy gate ───────────────────────────────────────────────────────────────────────────────
    // The embedding + wake-word models (2 of the 3 ONNX runs per 80 ms chunk) are skipped while the
    // room is silent. The cheap mel model always runs so the mel stream stays continuous: the first
    // embedding computed at speech onset still sees the real ~0.76 s of audio before it (a quiet
    // lead-in like the "h" of "hey" is not lost). After the last loud chunk the gate stays open for
    // HANGOVER_CHUNKS so a word's tail and a short pause inside "hey … locall" are scored normally.
    // The threshold is absolute (int16 RMS), not adaptive: it only rejects near-silence, so in a
    // noisy room the gate simply stays open (no savings, but no lost detections).
    private var hangover = 0

    /** RMS of the most recent chunk (int16 units) — for logging / threshold tuning. */
    var lastRms = 0.0
        private set

    /** Chunks whose embedding + wake-word inference was skipped by the gate (since construction). */
    var gatedChunks = 0L
        private set

    // ── Preallocated buffers (no per-chunk allocation) ────────────────────────────────────────────
    private fun directFloats(n: Int): FloatBuffer =
        ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private val audioIn = directFloats(CHUNK_SAMPLES)
    private val embIn = directFloats(EMB_WINDOW * MEL_BINS)
    private val wwIn = directFloats(WW_WINDOW * EMB_DIM)
    private val audioShape = longArrayOf(1, CHUNK_SAMPLES.toLong())
    private val embShape = longArrayOf(1, EMB_WINDOW.toLong(), MEL_BINS.toLong(), 1)
    private val wwShape = longArrayOf(1, WW_WINDOW.toLong(), EMB_DIM.toLong())

    /** Sliding window of the last EMB_WINDOW mel frames, row-major, oldest first. */
    private val melWin = FloatArray(EMB_WINDOW * MEL_BINS)
    private var melFilled = 0                     // frames currently valid (≤ EMB_WINDOW)
    private var melOut = FloatArray(16 * MEL_BINS) // scratch for the mel model output; grows if needed

    /** Sliding window of the last WW_WINDOW embeddings, row-major, oldest first. */
    private val embWin = FloatArray(WW_WINDOW * EMB_DIM)
    private var embFilled = 0

    init {
        Log.i(TAG, "ORT sessions ready: melInput=$melInput embInput=$embInput wwInput=$wwInput gateRms=$gateRms")
    }

    fun feed(chunk: ShortArray): Float? {
        require(chunk.size == CHUNK_SAMPLES) { "feed() expects $CHUNK_SAMPLES samples, got ${chunk.size}" }

        // 1) Mel — always. Also accumulate energy for the gate in the same pass.
        audioIn.clear()
        var sumSq = 0.0
        for (s in chunk) {
            audioIn.put(s.toFloat())
            sumSq += s.toDouble() * s
        }
        audioIn.rewind()
        lastRms = sqrt(sumSq / CHUNK_SAMPLES)

        val melFrames = OnnxTensor.createTensor(env, audioIn, audioShape).use { t ->
            melSession.run(mapOf(melInput to t)).use { r ->
                val fb = (r[0] as OnnxTensor).floatBuffer
                val n = fb.remaining()
                if (melOut.size < n) melOut = FloatArray(n)
                fb.get(melOut, 0, n)
                n / MEL_BINS
            }
        }
        appendMel(melFrames)

        // 2) Gate the expensive models on energy.
        if (lastRms >= gateRms) hangover = HANGOVER_CHUNKS
        else if (hangover > 0) hangover--
        if (hangover == 0) {
            gatedChunks++
            return null
        }

        if (melFilled < EMB_WINDOW) return null

        // 3) Embedding over the last EMB_WINDOW mel frames → append to the embedding window.
        embIn.clear(); embIn.put(melWin); embIn.rewind()
        System.arraycopy(embWin, EMB_DIM, embWin, 0, (WW_WINDOW - 1) * EMB_DIM)
        OnnxTensor.createTensor(env, embIn, embShape).use { t ->
            embSession.run(mapOf(embInput to t)).use { r ->
                (r[0] as OnnxTensor).floatBuffer.get(embWin, (WW_WINDOW - 1) * EMB_DIM, EMB_DIM)
            }
        }
        if (embFilled < WW_WINDOW) embFilled++
        if (embFilled < WW_WINDOW) return null

        // 4) Wake-word classifier over the last WW_WINDOW embeddings.
        wwIn.clear(); wwIn.put(embWin); wwIn.rewind()
        return OnnxTensor.createTensor(env, wwIn, wwShape).use { t ->
            wwSession.run(mapOf(wwInput to t)).use { r ->
                (r[0] as OnnxTensor).floatBuffer.get(0)
            }
        }
    }

    /** Shift [melWin] left by [frames] rows and write the new (normalized) frames from [melOut] at the end. */
    private fun appendMel(frames: Int) {
        if (frames <= 0) return
        val keep = minOf(frames, EMB_WINDOW)
        val srcFrame0 = frames - keep             // if a chunk ever yields > EMB_WINDOW frames, keep the newest
        System.arraycopy(melWin, keep * MEL_BINS, melWin, 0, (EMB_WINDOW - keep) * MEL_BINS)
        val dst0 = (EMB_WINDOW - keep) * MEL_BINS
        for (i in 0 until keep * MEL_BINS) {
            melWin[dst0 + i] = melOut[srcFrame0 * MEL_BINS + i] / 10f + 2f
        }
        melFilled = minOf(EMB_WINDOW, melFilled + keep)
    }

    fun isWake(score: Float?) = score != null && score >= threshold

    fun close() {
        melSession.close(); embSession.close(); wwSession.close()
        sessionOpts.close()
    }

    private fun loadSession(f: File): OrtSession {
        require(f.exists()) { "Missing wake-word model: ${f.absolutePath}" }
        return env.createSession(f.absolutePath, sessionOpts)
    }
}
