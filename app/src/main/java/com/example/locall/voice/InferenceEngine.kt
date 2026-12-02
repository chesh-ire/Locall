package com.example.locall.voice

import android.content.Context

/**
 * The on-device LLM, as the rest of the app sees it.
 *
 * This is the seam between feature code (email, music, research, agent, assistant, …) and the native
 * llama.cpp bridge. Everything a feature needs to drive generation lives here; the concrete
 * production implementation is [LlmBridge] (a JNI-backed singleton). Depending on this interface
 * instead of the `LlmBridge` object lets a feature be unit-tested with a fake engine — no native
 * library, no model file, no [Context].
 *
 * Benchmark-only, handle-based entry points (loadWithCtx/generateBenchmark/countTokens/…) are
 * intentionally NOT part of this surface; they remain on [LlmBridge] for the Perf Lab harnesses.
 */
interface InferenceEngine {

    /** True once a model/context is resident and generation can run. */
    val isLoaded: Boolean

    /** Human-readable one-line summary of the most recent generation (tokens, tok/s, prefill, RSS). */
    val lastStats: String

    /** Extract (if needed) and load the production model. Idempotent and safe to call concurrently. */
    suspend fun ensureLoaded(context: Context, onStatus: (String) -> Unit = {})

    /**
     * Request that an in-flight generation stop as soon as possible. Safe to call from any thread
     * (e.g. a UI "Stop" button) while a generate* call is running; the current call returns the text
     * produced so far. A no-op if nothing is generating.
     */
    fun requestCancel()

    suspend fun generateJson(
        systemPrompt: String,
        transcript: String,
        decodeThreads: Int = 0,
        tag: String = "json",
    ): String

    suspend fun generateWithGrammar(
        systemPrompt: String,
        userPrompt: String,
        grammar: String,
        temperature: Float = 0.2f,
        maxTokens: Int = 120,
        decodeThreads: Int = 0,
        tag: String = "grammar",
    ): String

    suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
        temperature: Float = 0.6f,
        maxTokens: Int = 80,
        decodeThreads: Int = 0,
        tag: String = "text",
    ): String

    /**
     * Like [generateText], but invokes [onToken] with each decoded piece as it is produced, then
     * returns the full text. The concatenation of the [onToken] pieces equals the return value.
     * [onToken] is called on the inference thread — callers that touch UI must hop to the main thread.
     *
     * The default implementation is non-streaming (runs [generateText] and emits the whole result once),
     * so test fakes need not implement it; the production [LlmBridge] overrides it with a true per-token
     * native stream.
     */
    suspend fun generateTextStreaming(
        systemPrompt: String,
        userPrompt: String,
        temperature: Float = 0.5f,
        maxTokens: Int = 160,
        decodeThreads: Int = 0,
        tag: String = "text.stream",
        onToken: (String) -> Unit,
    ): String {
        val out = generateText(systemPrompt, userPrompt, temperature, maxTokens, decodeThreads, tag)
        if (out.isNotEmpty()) onToken(out)
        return out
    }

    suspend fun generateStructured(
        systemPrompt: String,
        userPrompt: String,
        temperature: Float = 0.3f,
        maxTokens: Int = 320,
        decodeThreads: Int = 0,
        tag: String = "structured",
    ): String

    suspend fun generateReply(
        instruction: String,
        decodeThreads: Int = 0,
        memoryContext: String = "",
        tag: String = "reply",
    ): String
}
