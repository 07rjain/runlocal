package app.pocket.local

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.Locale

/** Explicit user choice. GPU errors never silently change the requested backend. */
enum class ProcessingBackend(val title: String) {
    CPU("CPU only"), GPU("Use GPU");
    companion object {
        fun fromPreference(value: String?): ProcessingBackend = entries.firstOrNull { it.name == value } ?: CPU
    }
}

/** Describes whether a model's bundled runtime supports hardware GPU acceleration. */
data class ProcessorSupport(
    val supportsGpu: Boolean,
    val gpuEngine: String,
    val cpuOnlyReason: String = ""
)

fun processorSupportFor(modelKey: String, isGguf: Boolean = false, speechBackend: String? = null, textAdapter: String? = null): ProcessorSupport = when {
    modelKey.startsWith("text:") && textAdapter == LoyalGguf.adapter ->
        ProcessorSupport(false, "", "Loyal 6GB ternary (TQ1_0) runs on multi-threaded ARM64 CPU kernels with zero-copy mmap streaming.")
    modelKey.startsWith("text:") && isGguf -> ProcessorSupport(true, "OpenCL GPU (llama.cpp)")
    modelKey.startsWith("text:") -> ProcessorSupport(true, "LiteRT-LM GPU delegate")
    modelKey.startsWith("image:") -> ProcessorSupport(true, "OpenCL GPU (stable-diffusion.cpp)")
    modelKey.startsWith("speech:") -> when (speechBackend) {
        SpeechModelCatalog.WOOF_BACKEND -> ProcessorSupport(false, "", "Underdog Woof runs on multi-threaded native ARM NEON CPU kernels.")
        SpeechModelCatalog.KITTEN_PICO_BACKEND, RecipeAdapter.BLUE.backend -> ProcessorSupport(true, "Android NNAPI GPU/NPU (ONNX Runtime)")
        RecipeAdapter.KOKORO.backend, RecipeAdapter.PIPER.backend -> ProcessorSupport(true, "Android NNAPI GPU/NPU (sherpa-onnx)")
        else -> ProcessorSupport(false, "", "This voice runtime uses CPU processing.")
    }
    modelKey.startsWith("transcription:") -> ProcessorSupport(true, "Android NNAPI GPU/NPU (sherpa-onnx)")
    modelKey.startsWith("world:") -> ProcessorSupport(true, "Android NNAPI GPU/NPU (ONNX Runtime)")
    modelKey == RecognitionMode.MIRAGE_KEY -> ProcessorSupport(false, "", "Cactus Mirage uses a prebuilt CPU-only ARM64 library.")
    modelKey.startsWith("ocr:") -> when (speechBackend) {
        RecipeAdapter.LITERT_OCR.backend -> ProcessorSupport(true, "LiteRT-LM GPU delegate")
        else -> ProcessorSupport(false, "", "Tesseract LSTM uses CPU processing.")
    }
    else -> ProcessorSupport(false, "", "Select an installed model to configure its processor.")
}

internal fun processingPreferenceKey(modelKey: String): String = when {
    // Share one processor setting across voices belonging to the same downloaded voice model.
    modelKey.startsWith("speech:") -> {
        val parts = modelKey.split(':')
        if (parts.size >= 2) "speech:${parts[1]}" else modelKey
    }
    else -> modelKey
}

internal fun readProcessorPreference(context: Context, modelKey: String, support: ProcessorSupport): ProcessingBackend {
    if (!support.supportsGpu || modelKey.isBlank()) return ProcessingBackend.CPU
    val prefs = context.getSharedPreferences("processing", Context.MODE_PRIVATE)
    val key = processingPreferenceKey(modelKey)
    val saved = prefs.getString(key, null) ?: prefs.getString(modelKey, null)
    return ProcessingBackend.fromPreference(saved)
}

internal fun writeProcessorPreference(context: Context, modelKey: String, backend: ProcessingBackend) {
    val prefs = context.getSharedPreferences("processing", Context.MODE_PRIVATE)
    prefs.edit().putString(processingPreferenceKey(modelKey), backend.name).apply()
}

internal fun optimalCpuThreads(min: Int = 2, max: Int = 6): Int {
    val cores = Runtime.getRuntime().availableProcessors()
    return (if (cores > 4) cores - 2 else cores).coerceIn(min, max)
}

internal fun atomicWriteBytes(file: File, bytes: ByteArray) {
    val atomic = AtomicFile(file)
    val output = atomic.startWrite()
    try {
        output.write(bytes)
        atomic.finishWrite(output)
    } catch (error: Exception) {
        atomic.failWrite(output)
        throw error
    }
}

internal fun formatStorageSize(bytes: Long): String = when {
    bytes < 0 -> "Size unavailable"
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    else -> "${bytes / (1024 * 1024)} MB"
}

data class TextFailure(val summary: String, val action: String, val details: String) {
    val message: String get() = "$summary\n\n$action"
}

fun explainTextFailure(error: Throwable, backend: ProcessingBackend): TextFailure {
    val details = generateSequence(error) { it.cause }.take(5).mapNotNull { it.message }.distinct().joinToString("\n").ifBlank { error.javaClass.simpleName }
    val lower = details.lowercase()
    val (summary, action) = when {
        "returned no answer text" in lower ->
            "The model finished without a final answer." to "Try a shorter question or start a new chat."
        listOf("out of memory", "not enough memory", "bad_alloc", "cannot allocate", "allocation failed").any { it in lower } ->
            "There is not enough memory to run this model." to "Close other apps or choose a smaller model. GPU processing also uses phone memory."
        listOf("context length", "maximum number of tokens", "max_num_tokens", "context window", "kv cache is full", "input is too long").any { it in lower } ->
            "This conversation exceeds the model’s context limit." to "Start a new chat or send a shorter message. Your saved conversation is kept."
        backend == ProcessingBackend.GPU && listOf("opencl", "gpu", "delegate", "egl", "gl_", "vulkan", "nnapi").any { it in lower } ->
            "GPU processing could not start or finish on this phone." to "Choose CPU only in processor settings and retry. GPU support depends on the model and phone driver. RunLocal has not switched to CPU automatically."
        listOf("failed to load model from buffer", "unimplemented", "unsupported", "invalid model", "model format").any { it in lower } ->
            "The runtime could not read this model or execute one of its operations." to "This build includes LiteRT-LM ${TextRuntimeInfo.VERSION} and llama.cpp. The model must support that runtime and ${backend.title}. If the file is incomplete, add its Hugging Face link again. A different prompt will not fix a model-loading error."
        backend == ProcessingBackend.GPU ->
            "The model failed while using GPU processing." to "Try CPU only in processor settings. RunLocal has not switched processors automatically."
        else -> "The model could not finish on the CPU." to "Check that the model supports CPU execution and fits the phone’s memory. Your conversation is kept; you can select another model or retry."
    }
    return TextFailure(summary, action, details)
}

object TextRuntimeInfo { const val VERSION = "0.19.1" }
