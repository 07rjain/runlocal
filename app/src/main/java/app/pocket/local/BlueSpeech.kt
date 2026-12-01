package app.pocket.local

import android.content.Context
import android.system.Os
import com.google.gson.JsonParser
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Random
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Native Kotlin + ONNX Runtime + Rust polyg2p pipeline for BlueV3 English TTS.
 * Based on BlueTTS's MIT-licensed blue_onnx pipeline (commit 5a9d9a04df559499b9c12715ebe1780b0f7d588c).
 */
internal object BlueG2p {
    init { System.loadLibrary("pocket_blue") }
    external fun open(directory: String): Long
    external fun phonemize(handle: Long, text: String): String
    external fun close(handle: Long)
}

internal class BluePronunciation(directory: File) : AutoCloseable {
    private var handle: Long
    init {
        Os.setenv("POLYG2P_EN_MODEL", "large", true)
        handle = BlueG2p.open(directory.absolutePath)
    }
    fun pronounce(text: String): String = BlueG2p.phonemize(handle, text)
    override fun close() {
        if (handle != 0L) {
            BlueG2p.close(handle)
            handle = 0L
        }
    }
}

internal object BlueTextFrontend {
    private val bracketTag = Regex("\\[[^\\]]*]")
    private val camelAcronym = Regex("(?<=[a-z])(?=[A-Z]{2,}(?![A-Za-z]))")
    private val sentenceSplit = Regex("(?<=[.!?])\\s+")
    private val tsBoundary = Regex("ts(?=[^\\w]|$)")
    private val phonemeReplacements = listOf(
        "t\u0361s" to "ʦ", "t\u0361ʃ" to "ʧ", "tʃ" to "ʧ",
        "d\u0361ʒ" to "ʤ", "dʒ" to "ʤ", "d\u0361z" to "ʣ", "dz" to "ʣ"
    )

    fun parts(text: String, pronounce: (String) -> String): List<String> {
        val cleaned = camelAcronym.replace(bracketTag.replace(text, ""), " ")
        val result = mutableListOf<String>()
        for (sentence in sentenceSplit.split(cleaned)) {
            var pending = ""
            for (word in sentence.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }) {
                val phrase = if (pending.isEmpty()) word else "$pending $word"
                if (phrase.length > 160 && pending.isNotEmpty()) {
                    result.add(normalizeIpa(pronounce(pending)))
                    pending = word
                } else {
                    pending = phrase
                }
            }
            if (pending.isNotEmpty()) result.add(normalizeIpa(pronounce(pending)))
        }
        return result
    }

    fun normalizeIpa(value: String): String {
        var ipa = Normalizer.normalize(value, Normalizer.Form.NFD).trim()
        for ((orig, rep) in phonemeReplacements) ipa = ipa.replace(orig, rep)
        ipa = tsBoundary.replace(ipa, "ʦ")
        ipa = ipa.replace('“', '"').replace('”', '"').replace('‘', '\'').replace('’', '\'')
            .replace('–', '-').replace('—', '-')
        return if (ipa.isEmpty() || ipa.last() in ".,!?:;'\"") ipa else "$ipa."
    }
}

internal class BlueSpeechBackend(private val context: Context) : SpeechBackend {
    private class Loaded(
        val key: String,
        val pronunciation: BluePronunciation,
        val duration: LocalOrtSession,
        val encoder: LocalOrtSession,
        val flow: LocalOrtSession,
        val vocoder: LocalOrtSession,
        val vocab: Map<Char, Long>,
        val styleTtl: FloatArray,
        val styleDp: FloatArray,
        val speed: Float
    ) : AutoCloseable {
        override fun close() {
            runCatching { vocoder.close() }
            runCatching { flow.close() }
            runCatching { encoder.close() }
            runCatching { duration.close() }
            runCatching { pronunciation.close() }
        }
    }

    private var cached: Loaded? = null

    private fun load(directory: File, backend: ProcessingBackend, cancel: SpeechCancellation): Loaded {
        val cacheKey = "${directory.absolutePath}:${backend.name}"
        cached?.takeIf { it.key == cacheKey }?.let { return it }
        close()

        val vocabJson = File(directory, "vocab.json").reader(Charsets.UTF_8).use {
            JsonParser.parseReader(it).asJsonObject.getAsJsonObject("char_to_id")
        }
        val vocab = HashMap<Char, Long>(vocabJson.size() * 2)
        for ((k, v) in vocabJson.entrySet()) if (k.length == 1) vocab[k[0]] = v.asLong

        val voiceJson = File(directory, "voice.json").reader(Charsets.UTF_8).use {
            JsonParser.parseReader(it).asJsonObject
        }
        val styleTtl = flattenFloatJson(voiceJson.getAsJsonObject("style_ttl").get("data"), 1 * 50 * 256)
        val styleDp = flattenFloatJson(voiceJson.getAsJsonObject("style_dp").get("data"), 1 * 8 * 16)
        val speed = voiceJson.getAsJsonObject("speed_scale")?.get("en")?.asFloat ?: 1.0f
        require(speed in 0.25f..4.0f) { "Invalid BlueV3 voice speed." }

        val threads = optimalCpuThreads(min = 2, max = 4)
        val pronunciation = BluePronunciation(directory)
        val opened = mutableListOf<LocalOrtSession>()
        try {
            for (name in listOf("duration", "encoder", "flow", "vocoder")) {
                if (cancel.isCancelled()) throw CancellationException("Speech cancelled.")
                opened.add(LocalOrtSession(File(directory, "$name.onnx"), threads, backend))
            }
            return Loaded(cacheKey, pronunciation, opened[0], opened[1], opened[2], opened[3], vocab, styleTtl, styleDp, speed)
                .also { cached = it }
        } catch (error: Throwable) {
            opened.asReversed().forEach { runCatching { it.close() } }
            runCatching { pronunciation.close() }
            throw error
        }
    }

    override fun synthesize(
        spec: SpeechModelSpec,
        voice: String,
        text: String,
        output: File,
        cancellation: SpeechCancellation,
        backend: ProcessingBackend
    ): SpeechSynthesisResult {
        if (cancellation.isCancelled()) throw CancellationException("Speech cancelled.")
        val started = System.nanoTime()
        val directory = SpeechModelStore(context).modelDirectory(spec)
        val wasWarm = cached?.key == "${directory.absolutePath}:${backend.name}"
        val model = load(directory, backend, cancellation)
        val loaded = System.nanoTime()

        val rng = Random(0L)
        var frames = 0L
        val styleTtlShape = longArrayOf(1, 50, 256)
        val styleDpShape = longArrayOf(1, 8, 16)
        val scalarShape = longArrayOf(1)
        val totalStepArr = floatArrayOf(STEPS.toFloat())
        val cfgScaleArr = floatArrayOf(4.0f)

        RandomAccessFile(output, "rw").use { wav ->
            wav.setLength(0)
            wav.write(monoPcmWavHeader(SAMPLE_RATE, 0))
            for (ipa in BlueTextFrontend.parts(text, model.pronunciation::pronounce)) {
                if (cancellation.isCancelled()) throw CancellationException("Speech cancelled.")
                if (ipa.isEmpty()) continue
                val tagged = "<en>$ipa</en>"
                require(tagged.length <= 300) { "Use shorter sentences for BlueV3." }

                val ids = LongArray(tagged.length) { model.vocab[tagged[it]] ?: 0L }
                val textMask = FloatArray(ids.size) { 1.0f }
                val idsShape = longArrayOf(1, ids.size.toLong())
                val maskShape = longArrayOf(1, 1, ids.size.toLong())

                val durOut = model.duration.run(listOf(
                    OrtInput.Longs("text_ids", ids, idsShape),
                    OrtInput.Floats("text_mask", textMask, maskShape),
                    OrtInput.Floats("style_dp", model.styleDp, styleDpShape)
                ))[0].floats ?: error("BlueV3 duration predictor returned invalid output.")
                val duration = durOut[0] / model.speed
                require(duration.isFinite() && duration > 0f && duration <= 30f) { "BlueV3 returned an invalid speech duration." }

                val length = maxOf(1, ceil(duration.toDouble() * SAMPLE_RATE / 3072.0).toInt())
                var latent = FloatArray(144 * length) { rng.nextGaussian().toFloat() }
                val latentShape = longArrayOf(1, 144, length.toLong())
                val latentMask = FloatArray(length) { 1.0f }
                val latentMaskShape = longArrayOf(1, 1, length.toLong())

                val embTensor = model.encoder.run(listOf(
                    OrtInput.Longs("text_ids", ids, idsShape),
                    OrtInput.Floats("text_mask", textMask, maskShape),
                    OrtInput.Floats("style_ttl", model.styleTtl, styleTtlShape)
                ))[0]
                val embedding = embTensor.floats ?: error("BlueV3 encoder returned invalid output.")
                val embShape = embTensor.shape

                for (step in 0 until STEPS) {
                    if (cancellation.isCancelled()) throw CancellationException("Speech cancelled.")
                    val next = model.flow.run(listOf(
                        OrtInput.Floats("noisy_latent", latent, latentShape),
                        OrtInput.Floats("text_emb", embedding, embShape),
                        OrtInput.Floats("style_ttl", model.styleTtl, styleTtlShape),
                        OrtInput.Floats("latent_mask", latentMask, latentMaskShape),
                        OrtInput.Floats("text_mask", textMask, maskShape),
                        OrtInput.Floats("current_step", floatArrayOf(step.toFloat()), scalarShape),
                        OrtInput.Floats("total_step", totalStepArr, scalarShape),
                        OrtInput.Floats("cfg_scale", cfgScaleArr, scalarShape)
                    ))[0].floats ?: error("BlueV3 flow step returned invalid output.")
                    latent = next
                }

                val audio = model.vocoder.run(listOf(
                    OrtInput.Floats("latent", latent, latentShape)
                ))[0].floats ?: error("BlueV3 vocoder returned invalid audio.")
                require(audio.isNotEmpty() && audio.all(Float::isFinite)) { "BlueV3 returned invalid audio." }

                if (frames > 0) {
                    val silence = SAMPLE_RATE / 10
                    wav.write(ByteArray(silence * 2))
                    frames += silence
                }
                var peak = 0.95f
                for (s in audio) {
                    val a = abs(s)
                    if (a > peak) peak = a
                }
                val scale = (0.95f * 32767f) / peak
                val pcm = ByteBuffer.allocate(audio.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (s in audio) pcm.putShort((s * scale).roundToInt().coerceIn(-32768, 32767).toShort())
                wav.write(pcm.array())
                frames += audio.size
            }
            if (cancellation.isCancelled()) throw CancellationException("Speech cancelled.")
            require(frames > 0) { "No text to speak." }
            wav.seek(0)
            wav.write(monoPcmWavHeader(SAMPLE_RATE, frames))
        }
        return SpeechSynthesisResult(
            loadMs = if (wasWarm) 0L else (loaded - started) / 1_000_000,
            generationMs = (System.nanoTime() - loaded) / 1_000_000,
            frames = frames,
            sampleRate = SAMPLE_RATE
        )
    }

    override fun close() {
        cached?.close()
        cached = null
    }

    private companion object {
        const val SAMPLE_RATE = 44100
        const val STEPS = 8

        fun flattenFloatJson(element: com.google.gson.JsonElement, expectedSize: Int): FloatArray {
            val out = FloatArray(expectedSize)
            var index = 0
            fun walk(node: com.google.gson.JsonElement) {
                if (node.isJsonArray) {
                    for (child in node.asJsonArray) walk(child)
                } else {
                    require(index < expectedSize) { "Unexpected BlueV3 voice tensor shape." }
                    out[index++] = node.asFloat
                }
            }
            walk(element)
            require(index == expectedSize) { "Incomplete BlueV3 voice tensor data." }
            return out
        }
    }
}
