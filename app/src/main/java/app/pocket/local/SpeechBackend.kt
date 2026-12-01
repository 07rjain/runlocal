package app.pocket.local

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class SpeechCancellation {
    private val cancelled = AtomicBoolean(false)
    fun cancel() { cancelled.set(true) }
    fun isCancelled(): Boolean = cancelled.get()
}

data class SpeechSynthesisResult(val loadMs: Long, val generationMs: Long, val frames: Long, val sampleRate: Int)

/** Implement a new adapter here for each validated model family; shared UI and playback stay unchanged. */
interface SpeechBackend : AutoCloseable {
    fun synthesize(
        spec: SpeechModelSpec,
        voice: String,
        text: String,
        output: File,
        cancellation: SpeechCancellation,
        backend: ProcessingBackend = ProcessingBackend.CPU
    ): SpeechSynthesisResult

    override fun close() {}
}

object SpeechBackends {
    fun create(context: Context, id: String): SpeechBackend = when (id) {
        SpeechModelCatalog.WOOF_BACKEND -> WoofSpeechBackend(context)
        SpeechModelCatalog.KITTEN_PICO_BACKEND -> KittenPicoBackend(SpeechModelStore(context))
        RecipeAdapter.KOKORO.backend, RecipeAdapter.PIPER.backend -> SherpaTtsBackend(SpeechModelStore(context))
        RecipeAdapter.BLUE.backend -> BlueSpeechBackend(context)
        else -> error("This speech runtime is not bundled in this app version.")
    }
}

private class KittenPicoBackend(private val store: SpeechModelStore) : SpeechBackend {
    private val engine = KittenPicoEngine()
    override fun synthesize(
        spec: SpeechModelSpec,
        voice: String,
        text: String,
        output: File,
        cancellation: SpeechCancellation,
        backend: ProcessingBackend
    ): SpeechSynthesisResult =
        engine.synthesize(store.modelDirectory(spec), voice, text, output, cancellation::isCancelled, backend)

    override fun close() = engine.close()
}
