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
class WhisperEngine private constructor(
    private val context: WhisperContext,
    private val fastMode: Boolean
) : TranscriptEngine {
    fun transcribe(wav: File): String = transcribeDetailed(wav, "auto").text

    fun transcribe(wav: File, language: String): String = transcribeDetailed(wav, language).text

    override fun transcribeDetailed(wav: File, language: String): WhisperDecoded = runBlocking {
        withContext(Dispatchers.Default) {
            val audio = readPcm16Wav(wav)
            // The fast native profile deliberately omits timestamp tokens. The
            // service already owns the VAD window clock, so ask the bridge for
            // plain segment text in that mode and synthesize one window-level
            // segment below. Quality/file-import mode keeps native timestamps.
            val raw = context.transcribeData(audio, language.ifBlank { "auto" }, !fastMode, fastMode)
            parseDecoded(raw, context.detectedLanguage(), fastMode, audio.size) { index ->
                context.segmentNoSpeechProb(index)
            }
        }
    }

    override fun close() = runBlocking { context.release() }

    companion object {
        fun open(context: Context, path: String, fastMode: Boolean = false): WhisperEngine =
            WhisperEngine(WhisperContext.createContextFromFile(path), fastMode)
    }
}

private val timestampLine = Regex(
    "^\\[(\\d{2}:\\d{2}:\\d{2}\\.\\d{3}) --> (\\d{2}:\\d{2}:\\d{2}\\.\\d{3})]:?\\s*(.*)$"
)

private suspend fun parseDecoded(
    raw: String,
    detectedLanguage: String,
    fastMode: Boolean,
    sampleCount: Int,
    noSpeechProb: suspend (Int) -> Float
): WhisperDecoded {
    if (fastMode) {
        val text = raw.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) return WhisperDecoded("", emptyList(), detectedLanguage)
        val segment = WhisperSegmentText(0L, sampleCount * 1000L / 16000L, text, noSpeechProb(0))
        return WhisperDecoded(text, listOf(segment), detectedLanguage)
    }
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
