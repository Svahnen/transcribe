package se.svahnen.transcribe

import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.io.RandomAccessFile

/**
 * Language-routed streaming ASR. Kroko publishes one small Zipformer2/RNN-T
 * model per language, so both SV and EN hypotheses are decoded for each VAD
 * window and the language score selects one. The app never sends audio away.
 */
class KrokoEngine private constructor(
    private val sv: OnlineRecognizer,
    private val en: OnlineRecognizer,
) : TranscriptEngine {
    override fun transcribeDetailed(wav: File, language: String): WhisperDecoded {
        val audio = readPcm16Wav(wav)
        val svHyp = decode(sv, audio)
        val enHyp = decode(en, audio)
        val svText = svHyp.text
        val enText = enHyp.text
        // Stateless per-chunk choice, Swedish by default. The Swedish model is
        // nearly bilingual (about 13% WER on English) while the English model
        // is useless on Swedish, so English text is used only when the English
        // model is about as confident as the Swedish one: on real Swedish its
        // mean token log-prob is 0.5-1.4 below the Swedish model, on English
        // within about 0.15. A sticky switch could not recover after TV
        // English, so there is deliberately no state between chunks.
        val svMarkers = languageScore(svText, "sv")
        val enMarkers = languageScore(enText, "en")
        val useEnglish = enText.isNotBlank() &&
            !(svMarkers >= 3 && svMarkers > enMarkers) &&
            enHyp.meanLogProb - svHyp.meanLogProb >= ENGLISH_MARGIN
        val chosenHyp = if (useEnglish) enHyp else svHyp
        // Confidence gate: text the model itself is not sure about is dropped
        // instead of saved, whatever the volume (the software gain makes quiet
        // noise loud enough to produce confident-looking English words).
        val chosen = confidentText(chosenHyp, if (useEnglish) "en" else "sv")
        if (chosen.isBlank()) return WhisperDecoded("", emptyList(), "")
        val durationMs = audio.size * 1000L / 16_000L
        return WhisperDecoded(
            chosen.trim(),
            listOf(WhisperSegmentText(0L, durationMs, chosen.trim(), 0f)),
            if (useEnglish) "en" else "sv"
        )
    }

    private class ScoredWord(val text: String, val meanLogProb: Float)

    private class Hypothesis(val text: String, val meanLogProb: Float, val words: List<ScoredWord>)

    /**
     * Drops what cannot be recognised: a chunk whose mean token log-prob is
     * below CHUNK_MIN_LOGPROB (SHORT_CHUNK_MIN_LOGPROB for under 8 words)
     * is discarded as a whole, and inside a kept chunk
     * every word whose mean token log-prob is below WORD_MIN_LOGPROB is cut.
     * Measured offline on the voice test at gains 1 to 0.015: unintelligible
     * (reversed/babble) speech gives mean -1.0 to -2.0, real speech -0.2 to
     * -0.7, so normal volume loses nothing.
     */
    private fun confidentText(h: Hypothesis, lang: String): String {
        if (h.text.isBlank()) return ""
        // A short output (few words from up to 12 s of audio) is weak evidence
        // and must be more confident than a long one.
        val wordCount = if (h.words.isEmpty()) h.text.split(' ').size else h.words.size
        val chunkMin = if (wordCount < SHORT_CHUNK_WORDS) SHORT_CHUNK_MIN_LOGPROB else CHUNK_MIN_LOGPROB
        if (h.meanLogProb < chunkMin) {
            android.util.Log.i("KrokoGate", "drop chunk lang=$lang mean=" + "%.2f".format(h.meanLogProb) +
                " words=" + h.text.split(' ').size + " text=" + h.text)
            return ""
        }
        if (h.words.isEmpty()) return h.text
        val kept = h.words.filter { it.meanLogProb >= WORD_MIN_LOGPROB }
        if (kept.size == h.words.size) return h.text
        android.util.Log.i("KrokoGate", "drop words lang=$lang mean=" + "%.2f".format(h.meanLogProb) +
            " dropped=" + (h.words.size - kept.size) + "/" + h.words.size +
            " words=" + h.words.filter { it.meanLogProb < WORD_MIN_LOGPROB }.joinToString("|") { it.text })
        return kept.joinToString(" ") { it.text }
    }

    private fun scoredWords(tokens: Array<String>, probs: FloatArray): List<ScoredWord> {
        // Only trustworthy when each token has its own probability.
        if (tokens.isEmpty() || tokens.size != probs.size) return emptyList()
        val words = ArrayList<ScoredWord>()
        val sb = StringBuilder()
        var sum = 0f
        var n = 0
        fun flush() {
            val w = sb.toString().trim()
            // Keep only words with a letter or digit: bare punctuation is not a word.
            if (w.isNotEmpty() && w.any { it.isLetterOrDigit() }) words.add(ScoredWord(w, sum / n))
            sb.setLength(0); sum = 0f; n = 0
        }
        for (i in tokens.indices) {
            val t = tokens[i]
            if (n > 0 && (t.startsWith(" ") || t.startsWith("\u2581"))) flush()
            sb.append(t.replace('\u2581', ' '))
            sum += probs[i]; n++
        }
        if (n > 0) flush()
        return words
    }

    private fun decode(recognizer: OnlineRecognizer, audio: FloatArray): Hypothesis {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(audio, 16_000)
            // Kroko uses a short right-context tail to flush the last word.
            stream.acceptWaveform(FloatArray((0.66f * 16_000).toInt()), 16_000)
            stream.inputFinished()
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            val text = result.text.trim().replace(Regex("\\s+"), " ")
            // Subtitle-trained zipformer sometimes emits annotations such as
            // "(... tyst under denna inspelning...)" for noise. Recall comes
            // first: the text is NOT dropped here (real speech may follow the
            // annotation); TranscriptionService strips only the annotation.
            // Log the token confidences so thresholds can be tuned from data.
            if (Regex("^[\\[(\\u2026]|^\\.\\.\\.").containsMatchIn(text)) {
                val p = result.ysProbs
                android.util.Log.i("KrokoAnnotation", "meanLogProb=" +
                    (if (p.isEmpty()) "n/a" else "%.2f".format(p.average())) + " tokens=" + p.size)
            }
            val p = result.ysProbs
            Hypothesis(text, if (p.isEmpty()) -9f else p.average().toFloat(), scoredWords(result.tokens, p))
        } finally {
            stream.release()
        }
    }

    override fun close() {
        sv.release()
        en.release()
    }

    companion object {
        private const val ENGLISH_MARGIN = -0.3f
        private const val CHUNK_MIN_LOGPROB = -1.0f
        private const val SHORT_CHUNK_MIN_LOGPROB = -0.6f
        private const val SHORT_CHUNK_WORDS = 8
        private const val WORD_MIN_LOGPROB = -1.2f

        fun open(root: File, threads: Int): KrokoEngine {
            return KrokoEngine(
                createRecognizer(File(root, "sv"), threads),
                createRecognizer(File(root, "en"), threads),
            )
        }

        private fun createRecognizer(dir: File, threads: Int): OnlineRecognizer {
            val config = OnlineRecognizerConfig()
            config.modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dir, "encoder.onnx").absolutePath,
                    decoder = File(dir, "decoder.onnx").absolutePath,
                    joiner = File(dir, "joiner.onnx").absolutePath,
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                numThreads = threads,
                provider = "cpu",
                modelType = "zipformer2",
            )
            // Keep several token hypotheses instead of committing to the first
            // greedy path. The 64-L models are small enough for this handset,
            // so beam decoding is the most targeted quality experiment here.
            config.decodingMethod = "modified_beam_search"
            config.maxActivePaths = 4
            return OnlineRecognizer(null, config)
        }
    }
}

private fun languageScore(text: String, language: String): Int {
    val markers = if (language == "sv") {
        setOf("jag", "och", "det", "är", "att", "vi", "den", "som", "inte", "för", "med", "på", "ska", "kan", "här", "där", "hela", "dagen", "måste", "kommer", "tystnad", "röster", "prata", "börjar", "heter")
    } else {
        setOf("the", "and", "you", "we", "it", "this", "that", "will", "can", "here", "there", "speaking", "english", "works", "just", "see", "my", "name", "goodbye", "after", "looking", "forward")
    }
    return text.lowercase().replace(Regex("[^a-zåäö' ]"), " ").split(Regex("\\s+")).count { it in markers }
}

private fun readPcm16Wav(file: File): FloatArray {
    RandomAccessFile(file, "r").use { raf ->
        require(raf.length() >= 44) { "WAV too small" }
        val header = ByteArray(44)
        raf.readFully(header)
        require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF") { "Not a RIFF WAV" }
        require(String(header, 8, 4, Charsets.US_ASCII) == "WAVE") { "Not a WAVE file" }
        val byteCount = (raf.length() - 44L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val pcm = ByteArray(byteCount)
        raf.readFully(pcm)
        return FloatArray(byteCount / 2) { i ->
            val lo = pcm[i * 2].toInt() and 0xff
            val hi = pcm[i * 2 + 1].toInt()
            ((hi shl 8 or lo).toShort().toInt()) / 32768f
        }
    }
}
