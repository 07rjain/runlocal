package app.pocket.local

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.runBlocking

internal const val LITE_RT_OCR_CONTEXT_TOKENS = 4096
internal const val LITE_RT_OCR_OUTPUT_TOKENS = 2048
internal const val LITE_RT_OCR_MAX_EDGE = 1120
private const val MAX_OCR_CHARS = 64_000

/** Task prompts supported by PaddleOCR-VL and compatible LiteRT-LM OCR vision models. */
enum class LiteRtOcrMode(val title: String, val prompt: String) {
    TEXT("Text (OCR)", "OCR:"),
    TABLE("Table", "Table Recognition:"),
    FORMULA("Formula (LaTeX)", "Formula Recognition:"),
    CHART("Chart", "Chart Recognition:"),
    SEAL("Seal / stamp", "Seal Recognition:");

    companion object {
        fun fromName(value: String?): LiteRtOcrMode = entries.firstOrNull { it.name == value } ?: TEXT
    }
}

internal fun liteRtOcrEngineConfig(
    modelId: String,
    modelFile: File,
    backend: ProcessingBackend,
    cacheRoot: File
): EngineConfig {
    val cache = File(cacheRoot, "litert-${TextRuntimeInfo.VERSION}/ocr/$modelId/${backend.name.lowercase()}").apply { mkdirs() }
    val runtimeBackend = if (backend == ProcessingBackend.CPU) {
        Backend.CPU(threadCount = optimalCpuThreads(min = 2, max = 6))
    } else {
        Backend.GPU()
    }
    return EngineConfig(
        modelPath = modelFile.absolutePath,
        backend = runtimeBackend,
        visionBackend = runtimeBackend,
        maxNumTokens = LITE_RT_OCR_CONTEXT_TOKENS,
        maxNumImages = 1,
        cacheDir = cache.absolutePath
    )
}

internal fun encodeOcrBitmapPng(bitmap: Bitmap): ByteArray {
    val flattened = if (bitmap.hasAlpha()) {
        Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also { canvasBitmap ->
            val canvas = Canvas(canvasBitmap)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(bitmap, 0f, 0f, null)
        }
    } else {
        null
    }
    return try {
        val target = flattened ?: bitmap
        ByteArrayOutputStream().also { out ->
            check(target.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Could not encode the selected image." }
        }.toByteArray()
    } finally {
        flattened?.recycle()
    }
}

/**
 * Owned by the :ocr process's serial worker. Keeps one LiteRT-LM vision Engine warm across images
 * and opens a fresh single-turn Conversation per image so no prior page leaks into the next scan.
 * Any error or cancellation invalidates the cached Engine; GPU failures never silently fall back to CPU.
 */
internal class LiteRtOcrCache(private val cacheRoot: File) : AutoCloseable {
    private var cachedKey: String? = null
    private var cachedEngine: Engine? = null

    private fun engineFor(modelId: String, modelFile: File, backend: ProcessingBackend): Engine {
        val key = "${modelFile.absolutePath}:${backend.name}"
        cachedEngine?.takeIf { cachedKey == key && it.isInitialized() }?.let { return it }
        close()
        val engine = Engine(liteRtOcrEngineConfig(modelId, modelFile, backend, cacheRoot))
        try {
            engine.initialize()
        } catch (error: Throwable) {
            if (engine.isInitialized()) runCatching { engine.close() }.onFailure { error.addSuppressed(it) }
            throw error
        }
        cachedEngine = engine
        cachedKey = key
        return engine
    }

    fun read(
        spec: SpeechModelSpec,
        modelFile: File,
        bitmap: Bitmap,
        mode: LiteRtOcrMode,
        backend: ProcessingBackend,
        cancel: AtomicBoolean
    ): String {
        if (cancel.get()) throw CancellationException()
        val png = encodeOcrBitmapPng(bitmap)
        if (cancel.get()) throw CancellationException()
        return try {
            val engine = engineFor(spec.id, modelFile, backend)
            if (cancel.get()) throw CancellationException()
            val config = ConversationConfig(
                samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
                maxOutputToken = LITE_RT_OCR_OUTPUT_TOKENS,
                thinkingConfig = ThinkingConfig(false)
            )
            val input = Contents.of(Content.ImageBytes(png), Content.Text(mode.prompt))
            val output = StringBuilder()
            engine.createConversation(config).use { conversation ->
                runBlocking {
                    conversation.sendMessageAsync(input).buffer(Channel.UNLIMITED).collect { message ->
                        if (cancel.get()) {
                            runCatching { conversation.cancelProcess() }
                            throw CancellationException()
                        }
                        val delta = message.contents.contents
                            .filterIsInstance<Content.Text>()
                            .joinToString("") { it.text }
                        if (delta.isNotEmpty()) {
                            output.append(delta)
                            if (output.length >= MAX_OCR_CHARS) {
                                runCatching { conversation.cancelProcess() }
                            }
                        }
                    }
                }
            }
            if (cancel.get()) throw CancellationException()
            output.toString().take(MAX_OCR_CHARS).trim()
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } catch (error: Throwable) {
            close()
            throw IllegalStateException(explainTextFailure(error, backend).message, error)
        }
    }

    override fun close() {
        val current = cachedEngine
        cachedEngine = null
        cachedKey = null
        if (current != null) runCatching { current.close() }
    }
}
