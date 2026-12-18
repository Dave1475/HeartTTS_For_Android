package com.mykokorobuild.hearttts

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.util.Log

class HeartTtsService : TextToSpeechService() {
    @Volatile private var stopped = false

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?) = when {
        lang != "eng" -> TextToSpeech.LANG_NOT_SUPPORTED
        country == "USA" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
        else -> TextToSpeech.LANG_AVAILABLE
    }

    override fun onGetLanguage() = arrayOf("eng", "USA", "")
    override fun onLoadLanguage(lang: String?, country: String?, variant: String?) =
        onIsLanguageAvailable(lang, country, variant)

    override fun onStop() { stopped = true }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        stopped = false
        try {
            val engine = Engine.get(this)
            val speed = (request.speechRate / 100f).coerceIn(0.5f, 3f)
            callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1)
            var offset = 0
            for (chunk in engine.phonemizer.chunks(request.charSequenceText.toString())) {
                if (stopped) return
                val audio = engine.run(chunk.ids, speed)
                val dur = audio.durations
                if (dur != null && dur.size == chunk.ids.size && dur.sum() > 0) {
                    val perFrame = audio.samples.size.toDouble() / dur.sum()
                    val starts = dur.runningFold(0L) { a, b -> a + b }
                    for (w in chunk.words) if (w.from < w.to)
                        callback.rangeStart(offset + (starts[w.from] * perFrame).toInt(), w.start, w.end)
                }
                val pcm = ByteArray(audio.samples.size * 2)
                audio.samples.forEachIndexed { i, f ->
                    val v = (f.coerceIn(-1f, 1f) * 32767).toInt()
                    pcm[2 * i] = v.toByte()
                    pcm[2 * i + 1] = (v shr 8).toByte()
                }
                var p = 0
                while (p < pcm.size && !stopped) {
                    val n = minOf(callback.maxBufferSize, pcm.size - p)
                    if (callback.audioAvailable(pcm, p, n) != TextToSpeech.SUCCESS) return
                    p += n
                }
                offset += audio.samples.size
            }
            callback.done()
        } catch (e: Exception) {
            Log.e("HeartTTS", "synthesis failed", e)
            callback.error()
        }
    }
}
