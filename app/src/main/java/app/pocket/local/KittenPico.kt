package app.pocket.local

import com.google.gson.JsonParser
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import kotlin.math.roundToInt

/** Cached ONNX Runtime inference for the pinned English Pico graph and its published voice packs. */
internal class KittenPicoEngine : AutoCloseable {
    private class Loaded(
        val key: String,
        val session: LocalOrtSession,
        val vocab: Map<Char, Long>,
        val dictionary: Map<String, String>,
        val endToken: Long,
        val spaceToken: Long,
        val stylesByVoice: MutableMap<String, FloatArray> = mutableMapOf()
    ) : AutoCloseable {
        override fun close() = session.close()
    }

    private var cached: Loaded? = null

    private fun load(directory: File, backend: ProcessingBackend): Loaded {
        val key = "${directory.absolutePath}:${backend.name}"
        cached?.takeIf { it.key == key }?.let { return it }
        close()

        val vocabJson = File(directory, "vocab.json").reader(Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
        val vocab = HashMap<Char, Long>(vocabJson.size() * 2)
        for ((k, v) in vocabJson.entrySet()) if (k.length == 1) vocab[k[0]] = v.asLong

        val dictJson = File(directory, "g2p/cmu_misaki_us.json").reader(Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
        val dictionary = HashMap<String, String>(dictJson.size() * 2)
        for ((k, v) in dictJson.entrySet()) dictionary[k] = v.asString

        val endToken = vocabJson.get("…").asLong
        val spaceToken = vocabJson.get(" ").asLong
        val session = LocalOrtSession(
            File(directory, "kitten_tts_2_pico_en_int4.onnx"),
            threads = optimalCpuThreads(min = 2, max = 4),
            backend = backend
        )
        return Loaded(key, session, vocab, dictionary, endToken, spaceToken).also { cached = it }
    }

    fun synthesize(
        directory: File,
        voice: String,
        text: String,
        output: File,
        cancelled: () -> Boolean,
        backend: ProcessingBackend = ProcessingBackend.CPU
    ): SpeechSynthesisResult {
        fun checkCancellation() { if (cancelled()) throw CancellationException("Speech cancelled.") }
        checkCancellation()
        val started = System.nanoTime()
        val wasWarm = cached?.key == "${directory.absolutePath}:${backend.name}"
        val model = load(directory, backend)
        val styles = model.stylesByVoice.getOrPut(voice) { voiceStyles(File(directory, "voices_en.npz"), voice) }
        val loaded = System.nanoTime()

        val tokens = tokenize(model, text)
        var frames = 0L
        RandomAccessFile(output, "rw").use { wav ->
            wav.setLength(0)
            wav.seek(44)
            for ((index, ids) in tokens.withIndex()) {
                checkCancellation()
                val offset = (ids.size - 1) * STYLE_WIDTH
                val pcm = generate(model.session, ids, styles, offset, index == 0)
                checkCancellation()
                wav.write(pcm)
                frames += pcm.size / 2
            }
            wav.seek(0)
            wav.write(monoPcmWavHeader(RATE, frames))
        }
        return SpeechSynthesisResult(
            loadMs = if (wasWarm) 0L else (loaded - started) / 1_000_000,
            generationMs = (System.nanoTime() - loaded) / 1_000_000,
            frames = frames,
            sampleRate = RATE
        )
    }

    override fun close() {
        cached?.close()
        cached = null
    }

    private fun tokenize(model: Loaded, text: String): List<LongArray> {
        val input = Normalizer.normalize(text.replace('’', '\'').replace('-', ' '), Normalizer.Form.NFKD)
            .replace(diacritics, "").lowercase(Locale.ROOT)
        require(input.any { it in 'a'..'z' || it in '0'..'9' }) { "Enter English text for this voice." }
        require(input.none { it.isLetter() && it !in 'a'..'z' }) { "This voice currently reads English only." }
        val result = mutableListOf<LongArray>()
        val chunk = mutableListOf<Long>()
        fun flush() {
            if (chunk.isEmpty()) return
            result.add((listOf(0L) + chunk + listOf(model.endToken, 0L)).toLongArray())
            chunk.clear()
        }
        words.findAll(input).forEach { match ->
            val value = match.value
            val punctuation = value.length == 1 && !value[0].isLetterOrDigit()
            val phonemes = when {
                punctuation -> value
                value[0].isDigit() -> checkNotNull(model.dictionary[digits[value[0] - '0']])
                else -> model.dictionary[value] ?: value.asSequence().filter { it in 'a'..'z' }.joinToString(" ") { letter ->
                    letters[letter - 'a']
                }
            }
            val ids = phonemes.mapNotNull { model.vocab[it] }
            if (ids.isEmpty()) return@forEach
            for (piece in ids.chunked(CHUNK_LIMIT)) {
                if (chunk.size + piece.size + 1 > CHUNK_LIMIT) flush()
                if (chunk.isNotEmpty() && !punctuation) chunk.add(model.spaceToken)
                chunk.addAll(piece)
            }
            if (chunk.size >= CHUNK_LIMIT / 2 && value in listOf(".", "!", "?", "…")) flush()
        }
        flush()
        require(result.isNotEmpty()) { "No speakable text was found." }
        return result
    }

    private fun voiceStyles(archive: File, voice: String): FloatArray = ZipFile(archive).use { zip ->
        val entry = checkNotNull(zip.getEntry("$voice.npy")) { "The selected Kitten voice is missing." }
        val dataBytes = STYLE_ROWS * STYLE_WIDTH * Float.SIZE_BYTES
        require(entry.size in dataBytes.toLong()..(dataBytes + 1024L)) { "Invalid Kitten voice size." }
        val data = ByteArray(entry.size.toInt())
        DataInputStream(zip.getInputStream(entry)).use { input ->
            input.readFully(data)
            require(input.read() == -1)
        }
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(6).also { buffer.get(it) }.toString(Charsets.ISO_8859_1)
        require(magic == NPY_MAGIC && buffer.get().toInt() == 1 && buffer.get().toInt() == 0)
        val headerSize = buffer.short.toInt() and 0xffff
        require(headerSize in 1..1024 && buffer.remaining() == headerSize + dataBytes)
        val header = ByteArray(headerSize).also { buffer.get(it) }.toString(Charsets.US_ASCII)
        require("'descr': '<f4'" in header && "'fortran_order': False" in header && "'shape': (510, 256)" in header)
        FloatArray(STYLE_ROWS * STYLE_WIDTH).also { buffer.asFloatBuffer().get(it) }
    }

    private fun generate(session: LocalOrtSession, ids: LongArray, styles: FloatArray, offset: Int, first: Boolean): ByteArray {
        val styleSlice = styles.copyOfRange(offset, offset + STYLE_WIDTH)
        val outputs = session.run(listOf(
            OrtInput.Longs("input_ids", ids, longArrayOf(1, ids.size.toLong())),
            OrtInput.Floats("style", styleSlice, longArrayOf(1, STYLE_WIDTH.toLong())),
            OrtInput.Floats("speed", floatArrayOf(1f), longArrayOf(1))
        ))
        val wave = outputs[0].floats ?: error("Invalid audio from Kitten Pico.")
        val durations = outputs[1].longs ?: error("Invalid durations from Kitten Pico.")
        return toPcm(wave, durations, first)
    }

    private fun toPcm(wave: FloatArray, durations: LongArray, first: Boolean): ByteArray {
        val samples = wave.size
        require(samples in 1..(RATE * 180) && durations.isNotEmpty()) { "Invalid audio from Kitten Pico." }
        val total = durations.sum().coerceAtLeast(1)
        val perFrame = (samples.toDouble() / total).roundToInt().coerceAtLeast(1)
        val lead = if (first) 0 else ((durations[0] - 1).coerceAtLeast(0) * perFrame).toInt()
        val tail = ((durations[durations.lastIndex] - 1).coerceAtLeast(0) * perFrame).toInt()
        val trimmed = lead + tail + perFrame < samples
        val start = if (trimmed) lead else 0
        val count = if (trimmed) samples - lead - tail else samples
        val fade = minOf(120, count / 8)
        val pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (index in 0 until count) {
            val sample = wave[start + index]
            require(sample.isFinite()) { "Invalid audio from Kitten Pico." }
            val gain = if (fade > 1) minOf(1f, minOf(index, count - 1 - index).toFloat() / (fade - 1)) else 1f
            pcm.putShort((sample.coerceIn(-1f, 1f) * gain * 32767).roundToInt().toShort())
        }
        return pcm.array()
    }

    private companion object {
        const val RATE = 24_000
        const val STYLE_WIDTH = 256
        const val STYLE_ROWS = 510
        const val CHUNK_LIMIT = 220
        const val NPY_MAGIC = "\u0093NUMPY"
        val diacritics = Regex("\\p{M}+")
        val words = Regex("[a-z]+(?:'[a-z]+)*|[0-9]|[.,!?;:…—]")
        val digits = "zero one two three four five six seven eight nine".split(' ')
        val letters = listOf("ˈA", "bˈi", "sˈi", "dˈi", "ˈi", "ˈɛf", "ʤˈi", "ˈAʧ", "ˈI", "ʤˈA", "kˈA", "ˈɛl",
            "ˈɛm", "ˈɛn", "ˈO", "pˈi", "kjˈu", "ˈɑɹ", "ˈɛs", "tˈi", "jˈu", "vˈi", "dˈʌbᵊl jˈu", "ˈɛks", "wˈI", "zˈi")
    }
}
