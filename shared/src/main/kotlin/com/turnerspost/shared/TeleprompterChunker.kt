package com.turnerspost.shared

object TeleprompterChunker {

    private val whitespaceRegex = Regex("\\s+")
    private val urlRegex = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)

    fun sanitizeForSpeech(raw: String): String {
        val noUrls = urlRegex.replace(raw, "a web link")
        return noUrls
            .replace(Regex("[\u200B-\u200D\uFEFF]"), "")
            .replace(whitespaceRegex, " ")
            .trim()
    }

    fun splitIntoChunks(rawText: String, maxWordsPerChunk: Int = 6): List<String> {
        val cleaned = sanitizeForSpeech(rawText)
        if (cleaned.isEmpty()) return emptyList()

        val clauses = cleaned
            .split(Regex("(?<=[.!?;,])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val chunks = mutableListOf<String>()
        for (clause in clauses) {
            val words = clause.split(whitespaceRegex).filter { it.isNotEmpty() }
            if (words.size <= maxWordsPerChunk) {
                chunks.add(words.joinToString(" "))
            } else {
                var idx = 0
                while (idx < words.size) {
                    val remaining = words.size - idx
                    val take = when {
                        remaining <= maxWordsPerChunk -> remaining
                        remaining == maxWordsPerChunk + 1 -> maxWordsPerChunk - 1
                        else -> maxWordsPerChunk
                    }
                    chunks.add(words.subList(idx, idx + take).joinToString(" "))
                    idx += take
                }
            }
        }
        return chunks
    }

    fun liveComposeWindow(fullDraft: String, maxWords: Int = 6): String {
        val words = fullDraft.trim().split(whitespaceRegex).filter { it.isNotEmpty() }
        if (words.isEmpty()) return "LISTENING..."
        return if (words.size <= maxWords) {
            words.joinToString(" ")
        } else {
            words.takeLast(maxWords).joinToString(" ")
        }
    }
}
