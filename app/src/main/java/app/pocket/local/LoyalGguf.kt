package app.pocket.local

internal object LoyalGguf {
    const val adapter = "llama-gguf-loyal-v1"
    const val openTag = "<think>"
    const val closeTag = "</think>"

    // Loyal 6GB streams 6.16 GB of TQ1_0 weights from flash via zero-copy mmap on CPU,
    // or offloads layers to Vulkan GPU on phones with enough unified RAM.
    const val streamingRamBytes = 1536L * MIB
    const val openMinAvailableRam = 768L * MIB
    const val gpuMinAvailableRam = 2048L * MIB
}

/**
 * Incremental parser that splits <think>...</think> reasoning blocks from answer text
 * across arbitrary UTF-8 token chunk boundaries without leaking partial tags.
 */
internal class ThinkTagParser(startsInThink: Boolean = true) {
    private var inThink = startsInThink
    private var trimAnswerLead = false
    private val pending = StringBuilder()
    private val reasoning = StringBuilder()
    private val answer = StringBuilder()

    fun append(chunk: String): TextReply {
        if (chunk.isEmpty()) return snapshot()
        pending.append(chunk)
        drain(final = false)
        return snapshot()
    }

    fun finish(): TextReply {
        drain(final = true)
        return TextReply(answer.toString().trim(), reasoning.toString().trim())
    }

    private fun snapshot() = TextReply(answer.toString(), reasoning.toString())

    private fun drain(final: Boolean) {
        while (pending.isNotEmpty()) {
            val tag = if (inThink) LoyalGguf.closeTag else LoyalGguf.openTag
            val hit = pending.indexOf(tag)
            if (hit >= 0) {
                emit(pending.substring(0, hit))
                pending.delete(0, hit + tag.length)
                inThink = !inThink
                if (!inThink) trimAnswerLead = true
                continue
            }
            val hold = if (final) 0 else partialTagSuffix(pending, tag)
            val ready = pending.length - hold
            if (ready <= 0) break
            emit(pending.substring(0, ready))
            pending.delete(0, ready)
        }
    }

    private fun emit(segment: String) {
        if (segment.isEmpty()) return
        if (inThink) {
            reasoning.append(segment)
        } else {
            val text = if (trimAnswerLead) {
                val trimmed = segment.trimStart()
                if (trimmed.isNotEmpty()) trimAnswerLead = false
                trimmed
            } else segment
            answer.append(text)
        }
    }

    private fun partialTagSuffix(buffer: CharSequence, tag: String): Int {
        val max = minOf(buffer.length, tag.length - 1)
        for (len in max downTo 1) {
            var matched = true
            val start = buffer.length - len
            for (i in 0 until len) {
                if (buffer[start + i] != tag[i]) {
                    matched = false
                    break
                }
            }
            if (matched) return len
        }
        return 0
    }
}
