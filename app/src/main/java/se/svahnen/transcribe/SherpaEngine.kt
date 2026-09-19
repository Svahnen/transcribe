package se.svahnen.transcribe

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.io.RandomAccessFile

/**
 * Offline Omnilingual CTC used as a simulated-streaming backend: the service
 * feeds short VAD windows, so no raw audio is retained between windows.
 */
class SherpaEngine private constructor(
    private val recognizer: OfflineRecognizer
) : TranscriptEngine {
    override fun transcribeDetailed(wav: File, language: String): WhisperDecoded {
        val audio = readPcm16Wav(wav)
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(audio, 16_000)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            val text = result.text.trim().replace(Regex("\\s+"), " ")
            if (text.isEmpty()) {
                WhisperDecoded("", emptyList(), "")
            } else {
                val durationMs = audio.size * 1000L / 16_000L
                val segment = WhisperSegmentText(0L, durationMs, text, 0f)
                WhisperDecoded(text, listOf(segment), "")
            }
        } finally {
            stream.release()
        }
    }

    override fun close() {
        recognizer.release()
    }

    companion object {
        fun open(model: File, tokens: File, threads: Int): SherpaEngine {
            val modelConfig = OfflineModelConfig()
            modelConfig.omnilingual = OfflineOmnilingualAsrCtcModelConfig(model.absolutePath)
            modelConfig.tokens = tokens.absolutePath
            modelConfig.numThreads = threads
            modelConfig.debug = false
            modelConfig.provider = "cpu"
            val config = OfflineRecognizerConfig()
            config.modelConfig = modelConfig
            config.decodingMethod = "greedy_search"
            return SherpaEngine(OfflineRecognizer(null as AssetManager?, config))
        }
    }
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
