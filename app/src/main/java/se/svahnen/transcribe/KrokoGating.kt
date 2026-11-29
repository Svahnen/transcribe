package se.svahnen.transcribe

/**
 * Pure decision logic for the Kroko engine (battery gating, benchmarked
 * strategy "B+cov"): the Swedish model always runs, the English model only
 * when the Swedish pass suggests English.
 */
internal object KrokoGating {
    const val ENGLISH_MARGIN = -0.3f
    const val EN_PROBE_MIN_LOGPROB = -0.5f
    const val EN_PROBE_STOPWORDS = 2
    const val EN_COVERAGE = 0.85f

    private val SV_MARKERS = setOf("jag", "och", "det", "är", "att", "vi", "den", "som", "inte", "för", "med", "på", "ska", "kan", "här", "där", "hela", "dagen", "måste", "kommer", "tystnad", "röster", "prata", "börjar", "heter")
    private val EN_MARKERS = setOf("the", "and", "you", "we", "it", "this", "that", "will", "can", "here", "there", "speaking", "english", "works", "just", "see", "my", "name", "goodbye", "after", "looking", "forward")
    // Extended list, used only for the probe on the Swedish hypothesis.
    private val EN_PROBE_MARKERS = EN_MARKERS + setOf("is", "are", "to", "of", "in", "was", "for", "with", "have", "not", "they", "he", "she", "what", "do", "did", "been", "so", "but", "if", "on", "at", "as", "be", "his", "her", "them", "would", "could")

    private fun count(text: String, markers: Set<String>): Int =
        text.lowercase().replace(Regex("[^a-zåäö' ]"), " ").split(Regex("\\s+")).count { it in markers }

    fun svScore(text: String): Int = count(text, SV_MARKERS)
    fun enScore(text: String): Int = count(text, EN_MARKERS)

    fun wordCount(text: String): Int = text.split(' ').count { it.isNotBlank() }

    /** Whether the English model should also decode this chunk. */
    fun probeEnglish(svText: String, svMeanLogProb: Float): Boolean =
        svText.isNotBlank() &&
            (svMeanLogProb < EN_PROBE_MIN_LOGPROB ||
                (svScore(svText) < 3 && count(svText, EN_PROBE_MARKERS) >= EN_PROBE_STOPWORDS))

    /** Whether the English hypothesis wins over the Swedish one (only after a probe). */
    fun useEnglish(svText: String, svMeanLogProb: Float, enText: String, enMeanLogProb: Float): Boolean {
        if (enText.isBlank()) return false
        val svMarkers = svScore(svText)
        return !(svMarkers >= 3 && svMarkers > enScore(enText)) &&
            enMeanLogProb - svMeanLogProb >= ENGLISH_MARGIN &&
            wordCount(enText) >= EN_COVERAGE * wordCount(svText)
    }
}
