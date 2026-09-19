package se.svahnen.transcribe

import java.io.File

/** Common contract for the live decoders. Raw audio stays in the app cache. */
interface TranscriptEngine : AutoCloseable {
    fun transcribeDetailed(wav: File, language: String): WhisperDecoded
    override fun close()
}
