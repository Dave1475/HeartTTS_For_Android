package com.mykokorobuild.hearttts

import android.content.Context
import android.util.Log
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.Pointer
import java.io.File
import java.util.zip.ZipInputStream

/** Unknown-word fallback: eSpeak NG called through JNA, with misaki's phoneme mapping (US). */
object Espeak {
    interface Lib : Library {
        fun espeak_Initialize(output: Int, bufLength: Int, path: String, options: Int): Int
        fun espeak_SetVoiceByName(name: String): Int
        fun espeak_TextToPhonemes(text: PointerByReference, textMode: Int, phonemeMode: Int): Pointer?
    }

    private var lib: Lib? = null

    @Synchronized
    fun init(context: Context) {
        if (lib != null) return
        try {
            val dir = context.filesDir
            val done = File(dir, "espeak-1.52.0.done")
            if (!done.exists()) {
                ZipInputStream(context.resources.openRawResource(R.raw.espeakdata)).use { zip ->
                    while (true) {
                        val e = zip.nextEntry ?: break
                        val f = File(dir, e.name)
                        require(f.canonicalPath.startsWith(dir.canonicalPath + File.separator))
                        if (e.isDirectory) f.mkdirs()
                        else {
                            f.parentFile?.mkdirs()
                            f.outputStream().use { zip.copyTo(it) }
                        }
                    }
                }
                done.createNewFile()
            }
            val l = Native.load("ttsespeak", Lib::class.java)
            // 2 = synchronous output (no audio is played), 0x8000 = don't exit the app on error
            check(l.espeak_Initialize(2, 0, dir.absolutePath, 0x8000) > 0) { "espeak_Initialize failed" }
            check(l.espeak_SetVoiceByName("en-us") == 0) { "en-us voice missing" }
            lib = l
        } catch (t: Throwable) {
            Log.e("HeartTTS", "eSpeak unavailable", t)
        }
    }

    private val e2m = listOf(
        "ʔˌn\u0329" to "ʔn", "ʔn\u0329" to "ʔn", "a^ɪ" to "I", "a^ʊ" to "W", "d^ʒ" to "ʤ",
        "e^ɪ" to "A", "t^ʃ" to "ʧ", "ɔ^ɪ" to "Y", "ə^l" to "ᵊl", "ʲo" to "jo", "ʲə" to "jə",
        "e" to "A", "ʲ" to "", "ɚ" to "əɹ", "r" to "ɹ", "x" to "k", "ç" to "k", "ɐ" to "ə",
        "ɬ" to "l", "\u0303" to "")

    @Synchronized
    fun phonemes(word: String): String? {
        val l = lib ?: return null
        val bytes = word.toByteArray(Charsets.UTF_8)
        val mem = Memory(bytes.size + 1L)
        mem.write(0, bytes, 0, bytes.size)
        mem.setByte(bytes.size.toLong(), 0)
        val ref = PointerByReference(mem)
        val parts = mutableListOf<String>()
        // 1 = UTF-8 input; IPA output with '^' as the tie character
        while (ref.value != null) {
            val p = l.espeak_TextToPhonemes(ref, 1, 0x02 or 0x80 or ('^'.code shl 8)) ?: break
            parts.add(p.getString(0, "UTF-8"))
        }
        var s = parts.joinToString(" ").trim()
        for ((old, new) in e2m) s = s.replace(old, new)
        s = s.replace(Regex("(\\S)\u0329"), "ᵊ$1").replace("\u0329", "")
        s = s.replace("o^ʊ", "O").replace("ɜːɹ", "ɜɹ").replace("ɜː", "ɜɹ")
            .replace("ɪə", "iə").replace("ː", "").replace("o", "ɔ").replace("^", "")
        return s.ifEmpty { null }
    }
}
