package app.pocket.local

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal val recognitionWorker = Executors.newSingleThreadExecutor()

/** Owned by the :ocr process's serial worker; caches loaded transcription and OCR sessions across requests. */
internal class RecognitionEngine(private val context: Context) : AutoCloseable {
    private val recipes = SpeechModelStore(context)
    private val sherpaCache = SherpaRecognizerCache()
    private val liteRtOcr = LiteRtOcrCache(context.cacheDir)
    private var cachedTessKey: String? = null
    private var cachedTess: TessBaseAPI? = null

    fun transcribeRecording(
        audio: File,
        spec: SpeechModelSpec,
        cancel: AtomicBoolean,
        backend: ProcessingBackend = ProcessingBackend.CPU
    ): String {
        checkRecipe(spec)
        return sherpaCache.transcribe(spec, recipes.modelDirectory(spec), audio, cancel::get, backend)
    }

    fun transcribe(
        uri: Uri,
        spec: SpeechModelSpec,
        cancel: AtomicBoolean,
        backend: ProcessingBackend = ProcessingBackend.CPU
    ): String {
        checkRecipe(spec)
        val audio = File.createTempFile("transcription-", ".wav", context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                audio.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var bytes = 0L
                    while (true) {
                        if (cancel.get()) throw CancellationException()
                        val read = input.read(buffer)
                        if (read < 0) break
                        bytes += read
                        require(bytes <= 24 * MIB) { "Choose a WAV file under 24 MB." }
                        output.write(buffer, 0, read)
                    }
                }
            } ?: error("The audio file could not be opened.")
            return sherpaCache.transcribe(spec, recipes.modelDirectory(spec), audio, cancel::get, backend)
        } finally { audio.delete() }
    }

    private fun checkRecipe(spec: SpeechModelSpec) {
        check(recipes.installed(spec)) { "Download this model in Models before using it." }
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        check(!memory.lowMemory && memory.availMem > spec.memoryBytes) { "Close other apps to free memory before using this model." }
    }

    private fun tesseractFor(spec: SpeechModelSpec): TessBaseAPI {
        val dir = recipes.modelDirectory(spec).absolutePath
        val key = "$dir:${spec.language}"
        cachedTess?.takeIf { cachedTessKey == key }?.let { return it }
        cachedTess?.recycle()
        cachedTess = null
        cachedTessKey = null
        val tess = TessBaseAPI()
        if (!tess.init(dir, spec.language)) {
            tess.recycle()
            error("Could not open this Tesseract language pack.")
        }
        cachedTess = tess
        cachedTessKey = key
        return tess
    }

    fun readImage(
        uri: Uri,
        cancel: AtomicBoolean,
        spec: SpeechModelSpec?,
        backend: ProcessingBackend = ProcessingBackend.CPU,
        ocrMode: LiteRtOcrMode = LiteRtOcrMode.TEXT
    ): String {
        val isLiteRtOcr = spec?.backend == RecipeAdapter.LITERT_OCR.backend
        if (!isLiteRtOcr) {
            require(backend == ProcessingBackend.CPU) {
                "This OCR engine uses CPU processing. Choose CPU only for this model."
            }
        }
        if (spec != null) checkRecipe(spec)
        else check(MirageModel.installed(context)) { "Install Mirage before reading an image." }
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        check(!memory.lowMemory && memory.availMem > MirageModel.memoryMinimum) { "Close other apps to free memory before reading this image." }

        val encoded = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (cancel.get()) throw CancellationException()
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 24 * 1024 * 1024) { "Choose an image under 24 MB." }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: error("The selected image could not be opened.")

        val maxEdge = if (isLiteRtOcr) LITE_RT_OCR_MAX_EDGE else MirageNative.maxEdge
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(encoded))) { decoder, info, _ ->
            val largest = maxOf(info.size.width, info.size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (largest > maxEdge) {
                val scale = maxEdge.toDouble() / largest
                decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1),
                    (info.size.height * scale).roundToInt().coerceAtLeast(1))
            }
        }
        return try {
            if (spec != null) {
                if (isLiteRtOcr) {
                    return liteRtOcr.read(spec, recipes.file(spec, spec.files.single()), bitmap, ocrMode, backend, cancel)
                }
                require(spec.backend == RecipeAdapter.TESSERACT.backend)
                val tess = tesseractFor(spec)
                if (cancel.get()) throw CancellationException()
                tess.setImage(bitmap)
                return tess.getUTF8Text().orEmpty().trim()
            }
            val width = bitmap.width
            val height = bitmap.height
            val rgb = ByteArray(width * height * 3)
            val row = IntArray(width)
            var offset = 0
            for (y in 0 until height) {
                if (cancel.get()) throw CancellationException()
                bitmap.getPixels(row, 0, width, 0, y, width, 1)
                for (pixel in row) {
                    val alpha = pixel ushr 24
                    val r = (pixel ushr 16) and 255
                    val g = (pixel ushr 8) and 255
                    val b = pixel and 255
                    if (alpha == 255) {
                        rgb[offset++] = r.toByte()
                        rgb[offset++] = g.toByte()
                        rgb[offset++] = b.toByte()
                    } else {
                        // Composite transparency onto white so transparent pixels do not become black text.
                        rgb[offset++] = (255 - (255 - r) * alpha / 255).toByte()
                        rgb[offset++] = (255 - (255 - g) * alpha / 255).toByte()
                        rgb[offset++] = (255 - (255 - b) * alpha / 255).toByte()
                    }
                }
            }
            if (cancel.get()) throw CancellationException()
            MirageNative.read(MirageModel.file(context), rgb, width, height)
        } finally {
            bitmap.recycle()
        }
    }

    override fun close() {
        sherpaCache.close()
        liteRtOcr.close()
        cachedTess?.recycle()
        cachedTess = null
        cachedTessKey = null
    }
}
