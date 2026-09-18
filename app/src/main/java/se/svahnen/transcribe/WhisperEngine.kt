package se.svahnen.transcribe

import android.content.Context
import dev.ffmpegkit.whisper.Whisper
import dev.ffmpegkit.whisper.WhisperConfig
import dev.ffmpegkit.whisper.WhisperModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

data class WhisperSegmentText(val startMs: Long, val endMs: Long, val text: String)
data class WhisperDecoded(val text: String, val segments: List<WhisperSegmentText>)

/** Small blocking bridge so the foreground service can use the suspend AAR API. */
class WhisperEngine private constructor(private val model: WhisperModel) {
    fun transcribe(wav: File): String = transcribeDetailed(wav, "auto").text

    fun transcribe(wav: File, language: String): String = transcribeDetailed(wav, language).text

    fun transcribeDetailed(wav: File, language: String): WhisperDecoded = runBlocking {
        withContext(Dispatchers.Default) {
            // OxygenOS on the OnePlus 7T Pro kills long-running foreground
            // services that sustain a high CPU percentage. Four native decoder
            // threads keep the phone responsive and avoid the
            // OxygenOS CPU watchdog while leaving useful base-q5 throughput.
            val result=Whisper.transcribe(
                model,
                wav.absolutePath,
                WhisperConfig(language = language, translate = false, threads = 4, maxSegmentLength = 0, printTimestamps = false)
            )
            WhisperDecoded(
                result.text.trim(),
                result.segments.map { WhisperSegmentText(it.startMs, it.endMs, it.text.trim()) }
            )
        }
    }

    fun close() = Whisper.releaseModel(model)

    companion object {
        fun open(context: Context, path: String): WhisperEngine = runBlocking {
            WhisperEngine(withContext(Dispatchers.Default) { Whisper.loadModel(context, path) })
        }
    }
}
