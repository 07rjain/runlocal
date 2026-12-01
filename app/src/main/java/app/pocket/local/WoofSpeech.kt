package app.pocket.local

import android.content.Context
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Native Kotlin frontend + C++17 NEON engine for Underdog Woof (woof_int8.npz).
 * Ported from Underdog Woof's reference Python runtime under the Underdog Non-Commercial License 1.0.
 * See app/src/main/assets/licenses/UNDERDOG-WOOF-LICENSE and UNDERDOG-WOOF-NOTICE.
 */
internal object WoofNative {
    init { System.loadLibrary("pocket_woof") }
    external fun open(weightsPath: String, threads: Int): Long
    external fun resetSeed(handle: Long, seed: Int)
    external fun synthesizePiece(handle: Long, voice: String, textIds: IntArray, cancellation: SpeechCancellation): FloatArray
    external fun close(handle: Long)
}

internal object WoofFrontend {
    private const val CLAUSE_MAX = 120
    private const val MIN_PIECE = 30
    private val chars = (" abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.,!?;:'\"-()&/%$€£@#+=*_<>[]…—")
    private val vocab: Map<Char, Int> = chars.withIndex().associate { (i, c) -> c to (i + 3) }

    private val ones = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split(' ')
    private val tens = "_ _ twenty thirty forty fifty sixty seventy eighty ninety".split(' ')
    private val months = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val ordMap = mapOf("one" to "first", "two" to "second", "three" to "third", "five" to "fifth", "eight" to "eighth", "nine" to "ninth", "twelve" to "twelfth")
    private val scales = listOf(1_000_000_000_000L to "trillion", 1_000_000_000L to "billion", 1_000_000L to "million", 1_000L to "thousand")
    private val sentenceSplit = Regex("(?<=[.!?…])\\s+")
    private val clauseSplit = Regex("(?<=[,;:])\\s+|(?<=—)\\s*|(?<=--)\\s*")
    private val conjSplit = Regex("\\s(?=\\b(?:and|but|or|nor|that|which|who|whom|whose|when|where|while|because|although|though|so|if|as|than|until)\\b)")
    private val wordRegex = Regex("[^\\W\\d_]+(?:'[^\\W\\d_]+)*")
    private val combiningMarks = Regex("\\p{M}+")

    private val abbreviations = listOf(
        Regex("\\bDr\\.(?=\\s+[A-Z])") to "Doctor",
        Regex("\\bMr\\.") to "Mister",
        Regex("\\bMrs\\.") to "Missus",
        Regex("\\bMs\\.") to "Miz",
        Regex("\\bProf\\.(?=\\s+[A-Z])") to "Professor",
        Regex("\\bSt\\.(?=\\s+[A-Z])") to "Saint",
        Regex("\\bRd\\.") to "Road",
        Regex("\\bAve\\.") to "Avenue",
        Regex("\\bBlvd\\.") to "Boulevard",
        Regex("\\bApt\\.") to "Apartment",
        Regex("\\betc\\.") to "et cetera",
        Regex("\\be\\.g\\.") to "for example",
        Regex("\\bi\\.e\\.") to "that is",
        Regex("\\bvs\\.?(?=\\s)") to "versus",
        Regex("\\b[Aa]pprox\\.") to "approximately",
        Regex("\\bInc\\.") to "Incorporated",
        Regex("\\bLtd\\.") to "Limited",
        Regex("\\bCorp\\.") to "Corporation"
    )

    private val symbols = listOf(
        Regex("\\s*±\\s*") to " plus or minus ",
        Regex("\\s*≥\\s*") to " greater than or equal to ",
        Regex("\\s*≤\\s*") to " less than or equal to ",
        Regex("\\s*≠\\s*") to " not equal to ",
        Regex("\\s*≈\\s*") to " approximately ",
        Regex("\\s*÷\\s*") to " divided by ",
        Regex("\\s*→\\s*") to " to ",
        Regex("\\s*×\\s*") to " by ",
        Regex("\\s*&\\s*") to " and "
    )

    fun encodeText(text: String): IntArray = IntArray(text.length + 1) { idx ->
        if (idx == 0) 1 else (vocab[text[idx - 1]] ?: 2)
    }

    fun cardinal(n: Long): String {
        if (n < 0) return "minus " + cardinal(-n)
        if (n < 20) return ones[n.toInt()]
        if (n < 100) return tens[(n / 10).toInt()] + if (n % 10 == 0L) "" else " ${ones[(n % 10).toInt()]}"
        if (n < 1000) return "${ones[(n / 100).toInt()]} hundred" + if (n % 100 == 0L) "" else " and ${cardinal(n % 100)}"
        for ((value, name) in scales) {
            if (n >= value) {
                val rest = n % value
                val tail = if (rest == 0L) "" else (if (rest < 100) " and " else " ") + cardinal(rest)
                return "${cardinal(n / value)} $name$tail"
            }
        }
        return n.toString()
    }

    fun ordinal(n: Long): String {
        val parts = cardinal(n).split(' ').toMutableList()
        val last = parts.last()
        parts[parts.lastIndex] = ordMap[last] ?: if (last.endsWith("y")) last.dropLast(1) + "ieth" else "${last}th"
        return parts.joinToString(" ")
    }

    fun year(n: Int): String {
        if (n in 2000..2009) return cardinal(n.toLong())
        val hi = n / 100
        val lo = n % 100
        return cardinal(hi.toLong()) + when {
            lo == 0 -> " hundred"
            lo < 10 -> " oh ${ones[lo]}"
            else -> " ${cardinal(lo.toLong())}"
        }
    }

    private fun numberWords(raw: String): String {
        val clean = raw.replace(",", "")
        val dot = clean.indexOf('.')
        if (dot >= 0) {
            val a = clean.substring(0, dot)
            val b = clean.substring(dot + 1)
            val head = if (a.isEmpty()) "zero" else a.toLongOrNull()?.let(::cardinal) ?: a
            val tail = b.mapNotNull { it.digitToIntOrNull()?.let(ones::get) }.joinToString(" ")
            return "$head point $tail"
        }
        return clean.toLongOrNull()?.let(::cardinal) ?: clean
    }

    fun normalize(raw: String, respeller: Respeller? = null): String {
        var t = raw.replace("−", "-").replace('’', '\'').replace('‘', '\'').replace('“', '"').replace('”', '"')
        t = t.replace("½", " one half ").replace("¼", " one quarter ").replace("¾", " three quarters ")
        for ((re, rep) in abbreviations) t = re.replace(t, rep)
        for ((re, rep) in symbols) t = re.replace(t, rep)
        // Currency
        t = Regex("([$€£])(\\d[\\d,]*)(?:\\.(\\d+))?\\b").replace(t) { m ->
            val (one, many, c1, cn) = when (m.groupValues[1]) {
                "€" -> listOf("euro", "euros", "cent", "cents")
                "£" -> listOf("pound", "pounds", "penny", "pence")
                else -> listOf("dollar", "dollars", "cent", "cents")
            }
            val whole = m.groupValues[2].replace(",", "").toLongOrNull() ?: 0L
            val frac = m.groupValues[3]
            if (frac.isNotEmpty() && frac.length != 2) "${numberWords("${m.groupValues[2]}.$frac")} $many"
            else {
                val cents = frac.toLongOrNull() ?: 0L
                if (whole == 0L && cents > 0) "${cardinal(cents)} ${if (cents == 1L) c1 else cn}"
                else "${cardinal(whole)} ${if (whole == 1L) one else many}" +
                    if (cents > 0) " and ${cardinal(cents)} ${if (cents == 1L) c1 else cn}" else ""
            }
        }
        // Clock times (e.g. 9:30 AM, 14:00)
        t = Regex("\\b(\\d{1,2}):(\\d{2})\\s*([aApP]\\.?[mM])?\\b").replace(t) { m ->
            val h = m.groupValues[1].toInt()
            val mi = m.groupValues[2].toInt()
            val ampm = m.groupValues[3].replace(".", "").uppercase(Locale.ROOT)
            val base = when {
                mi == 0 && ampm.isEmpty() && (h > 12 || h == 0) -> "${if (h == 0) "zero" else cardinal(h.toLong())} hundred"
                mi == 0 -> cardinal(h.toLong()) + if (ampm.isEmpty()) " o'clock" else ""
                mi < 10 -> "${cardinal(h.toLong())} oh ${ones[mi]}"
                else -> "${cardinal(h.toLong())} ${cardinal(mi.toLong())}"
            }
            if (ampm.isNotEmpty()) "$base $ampm" else base
        }
        // ISO dates 2026-10-21
        t = Regex("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b").replace(t) { m ->
            val mo = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            if (mo in 1..12 && d in 1..31) "${months[mo - 1]} ${ordinal(d.toLong())}, ${year(m.groupValues[1].toInt())}"
            else m.value
        }
        // Temperatures, percents, ordinals, years, plain numbers
        t = Regex("(\\d)\\s?°\\s?C\\b").replace(t, "$1 degrees Celsius")
        t = Regex("(\\d)\\s?°\\s?F\\b").replace(t, "$1 degrees Fahrenheit")
        t = Regex("(\\d)\\s?°").replace(t, "$1 degrees")
        t = Regex("\\b(\\d+)(?:st|nd|rd|th)\\b").replace(t) { m -> m.groupValues[1].toLongOrNull()?.let(::ordinal) ?: m.value }
        t = Regex("(\\d+(?:\\.\\d+)?)\\s?%").replace(t) { m -> "${numberWords(m.groupValues[1])} percent" }
        t = Regex("\\b(1[1-9]\\d\\d|20\\d\\d)\\b(?![.,]\\d)").replace(t) { m -> year(m.groupValues[1].toInt()) }
        t = Regex("(?<![\\w-])-(?=\\d)").replace(t, "minus ")
        t = Regex("\\b\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?\\b|\\b\\d+(?:\\.\\d+)?\\b").replace(t) { m -> numberWords(m.value) }
        t = t.replace("+", " plus ").replace("=", " equals ").replace("@", " at ").replace("#", " number ")
        t = Regex("\\s+–\\s+").replace(t, " — ").replace("–", "-")
        t = Regex("\\s+([.,!?;:])").replace(t, "$1")
        t = Regex("\\s{2,}").replace(t, " ").trim()
        if (respeller != null) t = respeller.apply(t)
        return if (raw.firstOrNull()?.isUpperCase() == true && t.isNotEmpty()) t.replaceFirstChar { it.uppercase() } else t
    }

    fun splitText(text: String, clauseMax: Int = CLAUSE_MAX): List<String> {
        val out = mutableListOf<String>()
        for (sentence in sentenceSplit.split(text.trim())) {
            if (sentence.isEmpty()) continue
            if (sentence.length <= clauseMax) {
                out.add(sentence)
                continue
            }
            val clauses = clauseSplit.split(sentence).filter { it.isNotEmpty() }
            val merged = mutableListOf<String>()
            var cur = ""
            for (c in clauses) {
                if (cur.isNotEmpty() && cur.length + 1 + c.length > clauseMax) {
                    merged.add(cur)
                    cur = c
                } else {
                    cur = when {
                        cur.isEmpty() -> c
                        cur.endsWith("—") || cur.endsWith("--") -> cur + c
                        else -> "$cur $c"
                    }
                }
            }
            if (cur.isNotEmpty()) merged.add(cur)
            for (m in merged) out.addAll(splitConjunction(m, clauseMax))
        }
        return out
    }

    private fun splitConjunction(s: String, clauseMax: Int): List<String> {
        if (s.length <= clauseMax) return listOf(s)
        val cands = conjSplit.findAll(s).map { it.range.first }
            .filter { it >= MIN_PIECE && s.length - it >= MIN_PIECE }.toList()
        if (cands.isEmpty()) return listOf(s)
        val mid = s.length / 2.0
        val cut = cands.minBy { abs(it - mid) }
        return splitConjunction(s.substring(0, cut).trim(), clauseMax) +
            splitConjunction(s.substring(cut).trim(), clauseMax)
    }

    class Respeller(stream: InputStream?) {
        private val lex = HashMap<String, Pair<String, Boolean>>()
        private var maxN = 1

        init {
            stream?.bufferedReader(Charsets.UTF_8)?.useLines { lines ->
                for (line in lines) {
                    if (line.isBlank() || line.startsWith("#")) continue
                    val parts = line.split('\t')
                    if (parts.size < 2) continue
                    val key = fold(parts[0])
                    val caps = parts.size > 2 && 'c' in parts[2]
                    lex[key] = parts[1] to caps
                    val wordsCount = key.count { it == ' ' } + 1
                    if (wordsCount > maxN) maxN = wordsCount
                }
            }
        }

        private fun fold(s: String): String {
            var v = Normalizer.normalize(s.replace('’', '\'').replace('‘', '\''), Normalizer.Form.NFKD)
            v = combiningMarks.replace(v, "").lowercase(Locale.ROOT)
            v = v.replace("ł", "l").replace("ø", "o").replace("æ", "ae").replace("œ", "oe").replace("ß", "ss").replace("đ", "d")
            return v.replace('-', ' ').replace('\u2010', ' ').replace('–', ' ').trim().replace(Regex("\\s+"), " ")
        }

        private fun lookup(src: String): Pair<Pair<String, Boolean>?, String> {
            val key = fold(src)
            lex[key]?.let { return it to "" }
            if (key.endsWith("'s")) lex[key.dropLast(2)]?.let { return it to src.takeLast(2) }
            return null to ""
        }

        fun apply(input: String): String {
            if (lex.isEmpty()) return input
            val t = input.replace('’', '\'')
            val ws = wordRegex.findAll(t).toList()
            if (ws.isEmpty()) return t
            val out = StringBuilder(t.length)
            var pos = 0
            var i = 0
            while (i < ws.size) {
                var matched = false
                for (n in minOf(maxN, ws.size - i) downTo 1) {
                    val span = ws.subList(i, i + n)
                    var contiguous = true
                    for (k in 0 until span.size - 1) {
                        val between = t.substring(span[k].range.last + 1, span[k + 1].range.first)
                        if (between != " " && between != "-") { contiguous = false; break }
                    }
                    if (!contiguous) continue
                    val start = span.first().range.first
                    val end = span.last().range.last + 1
                    val src = t.substring(start, end)
                    val (hit, tail) = lookup(src)
                    if (hit == null) continue
                    var (rep, caps) = hit
                    if (caps && !span.all { it.value.firstOrNull()?.isUpperCase() == true }) continue
                    if (src.firstOrNull()?.isUpperCase() == true && rep.firstOrNull()?.isLowerCase() == true) {
                        rep = rep.replaceFirstChar { it.uppercase() }
                    }
                    out.append(t, pos, start).append(rep).append(tail)
                    pos = end
                    i += n
                    matched = true
                    break
                }
                if (!matched) i++
            }
            out.append(t, pos, t.length)
            return out.toString()
        }
    }
}

internal class WoofSpeechBackend(private val context: Context) : SpeechBackend {
    private var cachedPath: String? = null
    private var handle: Long = 0L
    private val respeller by lazy {
        WoofFrontend.Respeller(runCatching { context.assets.open("woof/respell.tsv") }.getOrNull())
    }

    private fun openEngine(weightsPath: String): Pair<Long, Boolean> {
        if (handle != 0L && cachedPath == weightsPath) return handle to true
        close()
        handle = WoofNative.open(weightsPath, optimalCpuThreads(min = 2, max = 6))
        cachedPath = weightsPath
        return handle to false
    }

    override fun synthesize(
        spec: SpeechModelSpec,
        voice: String,
        text: String,
        output: File,
        cancellation: SpeechCancellation,
        backend: ProcessingBackend
    ): SpeechSynthesisResult {
        require(backend == ProcessingBackend.CPU) {
            "Underdog Woof runs on multi-threaded native CPU kernels. Choose CPU only for this model."
        }
        if (cancellation.isCancelled()) throw CancellationException("Speech cancelled.")
        val started = System.nanoTime()
        val weights = SpeechModelStore(context).file(spec, spec.files.single()).absolutePath
        val (engine, wasWarm) = openEngine(weights)
        val loaded = System.nanoTime()

        val normalized = WoofFrontend.normalize(text, respeller)
        val pieces = WoofFrontend.splitText(normalized)
        require(pieces.isNotEmpty()) { "No speakable English text was found." }

        WoofNative.resetSeed(engine, 0)
        var frames = 0L
        RandomAccessFile(output, "rw").use { wav ->
            wav.setLength(0)
            wav.write(monoPcmWavHeader(SAMPLE_RATE, 0))
            for (piece in pieces) {
                if (cancellation.isCancelled()) throw CancellationException("Speech cancelled.")
                val ids = WoofFrontend.encodeText(piece)
                val audio = WoofNative.synthesizePiece(engine, voice, ids, cancellation)
                if (cancellation.isCancelled()) throw CancellationException("Speech cancelled.")
                require(audio.isNotEmpty() && audio.all(Float::isFinite)) { "The speech model returned invalid audio." }
                val pcm = ByteBuffer.allocate(audio.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (s in audio) pcm.putShort((s.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                wav.write(pcm.array())
                frames += audio.size
            }
            if (cancellation.isCancelled()) throw CancellationException("Speech cancelled.")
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
        if (handle != 0L) {
            WoofNative.close(handle)
            handle = 0L
        }
        cachedPath = null
    }

    private companion object { const val SAMPLE_RATE = 24_000 }
}
