package app.pocket.local

internal fun interface LlamaTextListener { fun onText(bytes: ByteArray) }

internal object LlamaNative {
    init { System.loadLibrary("pocket_llama") }
    external fun open(path: ByteArray, useGpu: Boolean, threads: Int, loyalMode: Boolean): Long
    external fun generate(handle: Long, history: Array<ByteArray>, listener: LlamaTextListener): DoubleArray
    external fun close(handle: Long)
}

internal class LlamaTextSession(
    model: LocalModel,
    backend: ProcessingBackend,
    history: List<ChatLine>
) : TextSession {
    private val loyal = model.textAdapter == LoyalGguf.adapter
    private var handle = LlamaNative.open(
        model.file.absolutePath.encodeToByteArray(),
        backend == ProcessingBackend.GPU,
        optimalCpuThreads(min = 2, max = 6),
        loyal
    )
    private val turns = history.mapTo(mutableListOf()) { it.text }
    private var measured: DecodeMetrics? = null

    override fun send(prompt: String) = streamReply(prompt) {}.text

    override fun stream(prompt: String, onText: (String) -> Unit): String =
        streamReply(prompt) { if (it.text.isNotEmpty()) onText(it.text) }.text

    override fun streamReply(prompt: String, onReply: (TextReply) -> Unit): TextReply {
        check(handle != 0L) { "The GGUF session has closed." }
        val parser = if (loyal) ThinkTagParser(startsInThink = true) else null
        val accumulated = StringBuilder()
        val stats = LlamaNative.generate(handle, (turns + prompt).map { it.encodeToByteArray() }.toTypedArray()) { delta ->
            if (delta.isNotEmpty()) {
                val piece = delta.decodeToString()
                if (parser != null) {
                    val reply = parser.append(piece)
                    if (reply.text.isNotEmpty() || reply.reasoning.isNotEmpty()) onReply(reply)
                } else {
                    accumulated.append(piece)
                    onReply(TextReply(accumulated.toString()))
                }
            }
        }
        val reply = parser?.finish() ?: TextReply(accumulated.toString())
        measured = nativeDecodeMetrics(stats[0].toInt(), stats[1], stats[2])
        turns.add(prompt)
        turns.add(reply.text)
        return reply
    }

    override fun metrics() = measured

    override fun close() {
        if (handle != 0L) LlamaNative.close(handle)
        handle = 0
    }
}
