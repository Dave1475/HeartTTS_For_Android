package com.mykokorobuild.hearttts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Optional HTTP server on 127.0.0.1 exposing an OpenAI-style TTS API (WAV only). */
class ServerService : Service() {
    companion object {
        const val PORT = 5000
        @Volatile var running = false
    }

    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    private val synthLock = Any()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("server", "TTS server", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, "server")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Heart TTS server")
            .setContentText("http://127.0.0.1:$PORT")
            .build()
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, note)

        if (server == null) try {
            val s = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
            server = s
            running = true
            thread {
                while (!s.isClosed) try {
                    val client = s.accept()
                    pool.execute { handle(client) }
                } catch (e: IOException) {
                    if (!s.isClosed) Log.w("HeartTTS", "accept failed", e)
                }
            }
        } catch (e: IOException) {
            Log.e("HeartTTS", "cannot listen on port $PORT", e)
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        server?.close()
        pool.shutdownNow()
    }

    private fun readLine(input: InputStream): String {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
            require(b.size() <= 65536) { "line too long" }
        }
        return b.toString("UTF-8")
    }

    private fun handle(socket: Socket) {
        try {
            socket.use {
                it.soTimeout = 10_000
                val input = BufferedInputStream(it.getInputStream())
                val out = it.getOutputStream()
                try {
                    val first = readLine(input).split(" ")
                    if (first.size < 2) return
                    val method = first[0].uppercase(Locale.ROOT)
                    val rawTarget = first[1]
                    val path = rawTarget.substringBefore('?')
                    var length = 0
                    var asked = "Content-Type"
                    while (true) {
                        val h = readLine(input)
                        if (h.isEmpty()) break
                        if (h.startsWith("Content-Length:", true)) length = h.substringAfter(':').trim().toInt()
                        if (h.startsWith("Access-Control-Request-Headers:", true)) asked = h.substringAfter(':').trim()
                    }
                    // Query params (kept for convenience; the JSON body is authoritative).
                    val params = mutableMapOf<String, String>()
                    for (pair in rawTarget.substringAfter('?', "").split("&")) {
                        if (pair.isEmpty()) continue
                        params[URLDecoder.decode(pair.substringBefore('='), "UTF-8")] =
                            URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
                    }

                    var bodyObj: JSONObject? = null
                    if (method == "POST" && length > 0) {
                        require(length <= 1_000_000) { "body too large" }
                        val body = ByteArray(length).also { b -> DataInputStream(input).readFully(b) }
                        bodyObj = JSONObject(String(body, Charsets.UTF_8))
                        for (k in bodyObj.keys()) params[k] = bodyObj.get(k).toString()
                    }

                    when {
                        method == "OPTIONS" -> reply(out, "204 No Content", "text/plain", ByteArray(0), asked)
                        path == "/health" -> health(out)
                        path == "/v1/models" -> models(out)
                        path == "/v1/audio/speech" -> speech(out, params, bodyObj)
                        else -> openAiError(out, "404 Not Found", "Not found: $method $path", "invalid_request_error", 404)
                    }
                } catch (e: Exception) {
                    Log.e("HeartTTS", "request failed", e)
                    openAiError(out, "500 Internal Server Error", "Server error: $e", "server_error", 500)
                }
            }
        } catch (e: IOException) {
            Log.w("HeartTTS", "client disconnected", e)
        }
    }

    private fun reply(out: OutputStream, status: String, type: String, body: ByteArray,
                      allow: String = "Content-Type") {
        out.write(("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: $allow\r\nAccess-Control-Allow-Private-Network: true\r\n" +
                "Connection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    private fun json(out: OutputStream, status: String, o: JSONObject) =
        reply(out, status, "application/json", o.toString().toByteArray())

    /** OpenAI-style error envelope. */
    private fun openAiError(out: OutputStream, status: String, message: String,
                            type: String = "invalid_request_error", code: Int = 400) {
        val err = JSONObject()
            .put("message", message)
            .put("type", type)
            .put("param", JSONObject.NULL)
            .put("code", code)
        json(out, status, JSONObject().put("error", err))
    }

    private fun health(out: OutputStream) = json(out, "200 OK", JSONObject()
        .put("status", "healthy")
        .put("sample_rate", 24000)
        .put("boundaries", if (Engine.get(this).hasDurations) "model durations" else "unavailable"))

    private fun models(out: OutputStream) = json(out, "200 OK", JSONObject()
        .put("object", "list")
        .put("data", org.json.JSONArray()
            .put(JSONObject()
                .put("id", "heart-tts")
                .put("object", "model")
                .put("created", 0)
                .put("owned_by", "mykokorobuild"))))

    private fun speech(out: OutputStream, p: Map<String, String>, body: JSONObject?) {
        // OpenAI calls the text field "input"; accept "text" as an alias.
        val text = (p["input"] ?: p["text"] ?: "").removePrefix(" ")
        if (text.isBlank()) return openAiError(out, "400 Bad Request", "Provide 'input'", "invalid_request_error", 400)

        val format = (p["response_format"] ?: "wav").lowercase(Locale.ROOT)
        if (format != "wav") return openAiError(
            out, "400 Bad Request", "Only 'wav' response_format is supported (got '$format')",
            "invalid_request_error", 400)

        val speed = (p["speed"]?.toFloat()
            ?: (1f / maxOf(p["length_scale"]?.toFloat() ?: 0.8f, 0.05f))).coerceIn(0.5f, 3f)

        // Default is FALSE: boundaries are opt-in.
        val wantBoundaries = parseBool(p["boundaries"] ?: p["return_word_boundaries"])

        val pcm = ByteArrayOutputStream()
        // Only allocate / populate the word list when boundaries are actually wanted.
        val words: MutableList<Pair<Double, IntRange>>? =
            if (wantBoundaries) mutableListOf() else null

        synchronized(synthLock) {
            val engine = Engine.get(this)
            var offset = 0L
            for (chunk in engine.phonemizer.chunks(text)) {
                val audio = engine.run(chunk.ids, speed)

                // Boundary parsing is completely skipped when wantBoundaries is false:
                // audio.durations is never read, no runningFold, no per-frame math.
                if (wantBoundaries && words != null) {
                    val dur = audio.durations
                    if (dur != null && dur.size == chunk.ids.size && dur.sum() > 0) {
                        val perFrame = audio.samples.size.toDouble() / dur.sum()
                        val starts = dur.runningFold(0L) { a, b -> a + b }
                        for (w in chunk.words) {
                            if (w.from >= w.to) continue
                            val last = words.lastOrNull()
                            // Pieces with no gap between them ("MP3") count as one word.
                            if (last != null && last.second.last + 1 == w.start)
                                words[words.lastIndex] = last.first to (last.second.first until w.end)
                            else words.add((offset + starts[w.from] * perFrame) / 24000.0 to (w.start until w.end))
                        }
                    }
                }

                val b = ByteBuffer.allocate(audio.samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (f in audio.samples) b.putShort((f.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                pcm.write(b.array())
                offset += audio.samples.size
            }
        }
        if (pcm.size() == 0) return openAiError(
            out, "500 Internal Server Error", "No audio data generated", "server_error", 500)

        val wav = wav(pcm.toByteArray())

        if (!wantBoundaries) {
            // Clean WAV, drop-in compatible with OpenAI clients. No trailer work at all.
            return reply(out, "200 OK", "audio/wav", wav)
        }

        // Trailer format preserved from the original implementation:
        //   <wav bytes><boundary lines><4-byte BE wav size>"SIZE"
        val lines = (words ?: emptyList()).joinToString("") { (t, r) ->
            "%.3f %s %d\n".format(Locale.US, t, text.substring(r), r.first)
        } + "WORD BOUNDARY DATA WITH INDEX\n"
        val body = ByteArrayOutputStream()
        body.write(wav)
        body.write(lines.toByteArray())
        DataOutputStream(body).writeInt(wav.size) // big-endian
        body.write("SIZE".toByteArray())
        reply(out, "200 OK", "audio/wav", body.toByteArray())
    }

    /** Only "true"/"1"/"yes" enable boundaries; everything else (including null) is false. */
    private fun parseBool(v: String?): Boolean = when (v?.trim()?.lowercase(Locale.ROOT)) {
        "true", "1", "yes" -> true
        else -> false
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
        b.putInt(16).putShort(1).putShort(1).putInt(24000).putInt(48000).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return b.array()
    }
}