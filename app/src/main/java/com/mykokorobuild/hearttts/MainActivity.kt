package com.mykokorobuild.hearttts

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val out = TextView(this).apply {
            text = "Threads: ${Engine.prefs(context).getInt("threads", 2)}"
        }

        // ---- Server info block (hidden until the server is started) ----
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = LinearLayout.GONE
        }

        val urlLabel = TextView(this).apply {
            text = "Endpoint"
            setTypeface(typeface, Typeface.BOLD)
        }
        val urlText = TextView(this).apply {
            text = "http://127.0.0.1:${ServerService.PORT}/v1/audio/speech"
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
        }
        val urlCopy = Button(this).apply {
            text = "Copy URL"
            setOnClickListener { copyToClipboard("TTS URL", urlText.text.toString()) }
        }

        // ---- Boundary toggle ----
        val boundaryToggle = Button(this)
        var boundaries = false
        fun refreshToggle() {
            boundaryToggle.text = "Boundaries: ${if (boundaries) "ON" else "OFF"} (tap to toggle)"
        }


        // ---- JSON snippet ----
        val jsonText = TextView(this).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setPadding(24, 16, 24, 16)
        }
        val jsonCopy = Button(this).apply {
            text = "Copy JSON"
            setOnClickListener { copyToClipboard("TTS JSON", jsonText.text.toString()) }
        }

        fun updateSnippet() {
            jsonText.text = """
                {
                  "model": "heart-tts",
                  "input": "{TEXT}",
                  "voice": "af_heart",
                  "response_format": "wav",
                  "speed": 1.0,
                  "return_word_boundaries": $boundaries
                }
            """.trimIndent()
        }
        updateSnippet()

        refreshToggle()
        boundaryToggle.setOnClickListener {
            boundaries = !boundaries
            refreshToggle()
            updateSnippet()
        }

        info.addView(urlLabel)
        info.addView(urlText)
        info.addView(urlCopy)
        info.addView(boundaryToggle)
        info.addView(TextView(this).apply {
            text = "Request body (POST application/json)"
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 24, 0, 0)
        })
        info.addView(jsonText)
        info.addView(jsonCopy)

        // ---- Existing buttons ----
        val settings = Button(this).apply {
            text = "Open TTS settings"
            setOnClickListener { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
        }
        val bench = Button(this).apply { text = "Benchmark threads" }
        bench.setOnClickListener {
            bench.isEnabled = false
            out.text = "Running…\n"
            thread {
                try {
                    val results = listOf(1, 2, 4, 6).map { n ->
                        val e = Engine.fresh(this, n)
                        val ids = e.phonemizer.chunks(
                            "The quick brown fox jumps over the lazy dog, and then it takes a long nap."
                        ).first().ids
                        e.run(ids, 1f) // warm-up
                        val t = System.nanoTime()
                        val audio = e.run(ids, 1f)
                        val secs = (System.nanoTime() - t) / 1e9
                        e.close()
                        val line = "$n threads: %.2f s for %.1f s of audio\n"
                            .format(secs, audio.samples.size / 24000.0)
                        runOnUiThread { out.append(line) }
                        n to secs
                    }
                    val best = results.minBy { it.second }.first
                    Engine.prefs(this).edit().putInt("threads", best).apply()
                    runOnUiThread { out.append("Saved: $best threads") }
                } catch (e: Exception) {
                    runOnUiThread { out.append("Error: $e") }
                }
                runOnUiThread { bench.isEnabled = true }
            }
        }

        val server = Button(this)
        fun label(on: Boolean) {
            server.text = if (on) "Stop server" else "Start server (127.0.0.1:${ServerService.PORT})"
            info.visibility = if (on) LinearLayout.VISIBLE else LinearLayout.GONE
        }
        label(ServerService.running)
        server.setOnClickListener {
            val intent = Intent(this, ServerService::class.java)
            if (ServerService.running) {
                stopService(intent)
                ServerService.running = false
                label(false)
            } else {
                if (android.os.Build.VERSION.SDK_INT >= 33)
                    requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 0)
                startForegroundService(intent)
                ServerService.running = true
                label(true)
            }
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(settings); addView(bench); addView(server); addView(info); addView(out)
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(column) })
    }

    private fun copyToClipboard(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "Copied $label", Toast.LENGTH_SHORT).show()
    }
}

/** Android's settings screen asks these two before it will use an engine. */
class CheckVoiceData : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, Intent()
            .putStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, arrayListOf("eng-USA"))
            .putStringArrayListExtra(TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, arrayListOf()))
        finish()
    }
}

class SampleText : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(TextToSpeech.LANG_AVAILABLE,
            Intent().putExtra(TextToSpeech.Engine.EXTRA_SAMPLE_TEXT, "Hello, this is the Heart voice."))
        finish()
    }
}