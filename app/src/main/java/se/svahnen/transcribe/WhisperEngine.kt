package se.svahnen.transcribe

import android.content.Context
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

data class WhisperSegmentText(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val noSpeechProb: Float = 0f
)
data class WhisperDecoded(val text: String, val segments: List<WhisperSegmentText>, val detectedLanguage: String = "")

/** Local whisper.cpp bridge. It keeps the model on-device and returns segments
 * with timestamps while the service owns chunking, VAD and file output. */
class WhisperEngine private constructor(private val context: WhisperContext) {
    fun transcribe(wav: File): String = transcribeDetailed(wav, "auto").text

    fun transcribe(wav: File, language: String): String = transcribeDetailed(wav, language).text

    fun transcribeDetailed(wav: File, language: String): WhisperDecoded = runBlocking {
        withContext(Dispatchers.Default) {
            val audio = readPcm16Wav(wav)
            val raw = context.transcribeData(audio, language.ifBlank { "auto" }, true)
            parseTimestamped(raw, context.detectedLanguage()) { index ->
                context.segmentNoSpeechProb(index)
            }
        }
    }

    fun close() = runBlocking { context.release() }

    companion object {
        fun open(context: Context, path: String): WhisperEngine =
            WhisperEngine(WhisperContext.createContextFromFile(path))
    }
}

private val timestampLine = Regex(
    "^\\[(\\d{2}:\\d{2}:\\d{2}\\.\\d{3}) --> (\\d{2}:\\d{2}:\\d{2}\\.\\d{3})]:?\\s*(.*)$"
)

private suspend fun parseTimestamped(
    raw: String,
    detectedLanguage: String,
    noSpeechProb: suspend (Int) -> Float
): WhisperDecoded {
    var nativeIndex = 0
    val segments = ArrayList<WhisperSegmentText>()
    for(line in raw.lineSequence()) {
        val match = timestampLine.matchEntire(line.trim()) ?: continue
        val segmentIndex = nativeIndex++
        val text = match.groupValues[3].trim()
        if (text.isEmpty()) continue
        segments.add(WhisperSegmentText(
            parseTimestamp(match.groupValues[1]),
            parseTimestamp(match.groupValues[2]),
            text,
            noSpeechProb(segmentIndex)
        ))
    }
    return WhisperDecoded(segments.joinToString(" ") { it.text }.trim(), segments, detectedLanguage)
}

private fun parseTimestamp(value: String): Long {
    val parts = value.split(':', '.')
    return (parts[0].toLong() * 3_600_000L) +
        (parts[1].toLong() * 60_000L) +
        (parts[2].toLong() * 1_000L) + parts[3].toLong()
}

/** Reads the 16 kHz mono PCM WAV written by AudioCapture. */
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
        val samples = FloatArray(byteCount / 2)
        for (i in samples.indices) {
            val lo = pcm[i * 2].toInt() and 0xff
            val hi = pcm[i * 2 + 1].toInt()
            samples[i] = ((hi shl 8) or lo).toShort().toInt() / 32768f
        }
        return samples
    }
}
