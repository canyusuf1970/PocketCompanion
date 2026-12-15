package io.github.solvai.pocketcompanion

/** Cuts streaming text into speakable clauses and complete sentences. */
class SentenceSplitter {

    private val pending = StringBuilder()

    /** True when this add() call released the opening clause before sentence end. */
    var splitEarlyClause: Boolean = false
        private set

    fun add(delta: String, splitOpeningClause: Boolean = false): List<String> {
        splitEarlyClause = false
        pending.append(delta)
        val sentences = ArrayList<String>()
        var start = 0
        var i = 0

        while (i < pending.length - 1) {
            val endsSentence = pending[i] in TERMINATORS && pending[i + 1].isWhitespace()
            val endsClause = splitOpeningClause && !splitEarlyClause &&
                pending[i] == ',' && pending[i + 1].isWhitespace()

            if (endsSentence && pending.substring(start, i + 1).trim().length >= MIN_LENGTH) {
                sentences.add(pending.substring(start, i + 1).trim())
                start = i + 1
            } else if (endsClause &&
                pending.substring(start, i + 1).trim().length >= EARLY_CLAUSE_MIN &&
                pending.length - (i + 1) >= EARLY_TAIL_MIN
            ) {
                // Release only the first sufficiently long clause of a response.
                // The remainder stays buffered until a natural sentence boundary.
                sentences.add(pending.substring(start, i + 1).trim())
                start = i + 1
                splitEarlyClause = true
            }
            i++
        }

        pending.delete(0, start)
        return sentences
    }

    /** Returns whatever is left at the end of a response. */
    fun flush(): String? {
        splitEarlyClause = false
        val rest = pending.toString().trim()
        pending.setLength(0)
        return rest.ifEmpty { null }
    }

    companion object {
        private const val TERMINATORS = ".!?…\\n"
        private const val MIN_LENGTH = 12
        private const val EARLY_CLAUSE_MIN = 32
        private const val EARLY_TAIL_MIN = 15
        private const val QUICK_START_MAX = 45
        private const val QUICK_START_MIN = 15

        /** Fallback for a long opening sentence whose comma arrived with its final delta. */
        fun quickStart(sentences: List<String>): List<String> {
            val first = sentences.firstOrNull() ?: return sentences
            if (first.length <= QUICK_START_MAX) return sentences
            val cut = first.indexOf(", ", QUICK_START_MIN)
            if (cut < 0 || cut > first.length - QUICK_START_MIN) return sentences
            return listOf(first.substring(0, cut + 1), first.substring(cut + 2)) + sentences.drop(1)
        }
    }
}
