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
    private var lastLanguage = "sv"
    private var englishEvidenceStreak = 0
    private var swedishEvidenceStreak = 0

    override fun transcribeDetailed(wav: File, language: String): WhisperDecoded {
        val audio = readPcm16Wav(wav)
        val svText = decode(sv, audio)
        val enText = decode(en, audio)
        val svScore = languageScore(svText, "sv")
        val enScore = languageScore(enText, "en")
        // Start in Swedish (the user's primary language) and require a clear,
        // multi-word English signal before switching. This prevents words such
        // as "a", "to" and "there" in a poor English hypothesis from stealing
        // an otherwise good Swedish segment. Switching back is equally
        // hysteretic, so mixed meetings do not flap on every short chunk.
        if (lastLanguage == "sv") {
            swedishEvidenceStreak = 0
            if (enScore >= 4 && enScore >= svScore + 3) englishEvidenceStreak++
            else englishEvidenceStreak = 0
            if (englishEvidenceStreak >= 2) {
                lastLanguage = "en"
                englishEvidenceStreak = 0
            }
        } else {
            englishEvidenceStreak = 0
            if (svScore >= 4 && svScore >= enScore + 3) swedishEvidenceStreak++
            else swedishEvidenceStreak = 0
            if (swedishEvidenceStreak >= 2) {
                lastLanguage = "sv"
                swedishEvidenceStreak = 0
            }
        }
        val chosen = if (lastLanguage == "en") enText else svText
        if (chosen.isBlank()) return WhisperDecoded("", emptyList(), "")
        val durationMs = audio.size * 1000L / 16_000L
        return WhisperDecoded(
            chosen.trim(),
            listOf(WhisperSegmentText(0L, durationMs, chosen.trim(), 0f)),
            if (chosen == enText) "en" else "sv"
        )
    }

    private fun decode(recognizer: OnlineRecognizer, audio: FloatArray): String {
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
            text
        } finally {
            stream.release()
        }
    }

    override fun close() {
        sv.release()
        en.release()
    }

    companion object {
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
