package dj.raidio.app

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dj.raidio.core.Language
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.util.Locale

/** The voice built into the phone: free, private and offline. */
class PhoneVoice(private val context: Context) {
    suspend fun synthesize(text: String, language: Language): ByteArray {
        val ready = CompletableDeferred<Int>()
        val tts = withContext(Dispatchers.Main) { TextToSpeech(context) { ready.complete(it) } }
        val file = withContext(Dispatchers.IO) { File.createTempFile("phone", ".wav", context.cacheDir) }
        try {
            return withTimeout(60_000) {
                if (ready.await() != TextToSpeech.SUCCESS) throw IOException("This phone has no text-to-speech engine")
                val locale = if (language == Language.GERMAN) Locale.GERMANY else Locale.US
                if (tts.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) throw IOException("Install a ${locale.getDisplayLanguage(Locale.ENGLISH)} voice in the phone's text-to-speech settings")
                tts.voices.orEmpty().filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
                    .maxByOrNull { it.quality * 2 + if (it.locale.country == locale.country) 1 else 0 }?.let { tts.voice = it }
                val done = CompletableDeferred<Unit>()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { done.complete(Unit) }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { onError(id, -1) }
                    override fun onError(id: String?, code: Int) { done.completeExceptionally(IOException("The phone voice failed ($code)")) }
                })
                if (tts.synthesizeToFile(text, Bundle(), file, "dj") != TextToSpeech.SUCCESS) throw IOException("The phone voice could not start")
                done.await()
                withContext(Dispatchers.IO) { file.readBytes() }
            }
        } finally {
            tts.shutdown()
            file.delete()
        }
    }
}
