package com.mykokorobuild.hearttts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context

class Audio(val samples: FloatArray, val durations: LongArray?)

class Engine private constructor(context: Context, val threads: Int) {
    private val env = OrtEnvironment.getEnvironment()
    private val modelBytes = context.assets.open("model_int8.onnx").use { it.readBytes() }

    private val session: OrtSession = try {
        OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(threads)
            o.setInterOpNumThreads(1)
            o.addNnapi()
            env.createSession(modelBytes, o)
        }
    } catch (e: Exception) {
        android.util.Log.w("HeartTTS", "NNAPI failed; falling back to CPU", e)

        OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(threads)
            o.setInterOpNumThreads(1)
            env.createSession(modelBytes, o)
        }
    }
    val phonemizer = Phonemizer(context)
    val hasDurations = session.outputNames.any { it != "waveform" }

    fun run(ids: LongArray, speed: Float): Audio =
        OnnxTensor.createTensor(env, arrayOf(ids)).use { input ->
            OnnxTensor.createTensor(env, floatArrayOf(speed)).use { s ->
                session.run(mapOf("input_ids" to input, "speed" to s)).use { result ->
                    val wave = (result.get("waveform").get() as OnnxTensor).floatBuffer
                    val samples = FloatArray(wave.remaining()).also { wave.get(it) }
                    val name = session.outputNames.firstOrNull { it != "waveform" }
                    val dur = name?.let {
                        val b = (result.get(it).get() as OnnxTensor).longBuffer
                        LongArray(b.remaining()).also { a -> b.get(a) }
                    }
                    Audio(samples, dur)
                }
            }
        }

    companion object {
        private var instance: Engine? = null
        fun prefs(c: Context) = c.getSharedPreferences("tts", Context.MODE_PRIVATE)

        // The old session is left to the GC so an utterance in progress is never closed under it.
        @Synchronized
        fun get(c: Context): Engine {
            val n = prefs(c).getInt("threads", 2)
            return instance?.takeIf { it.threads == n }
                ?: Engine(c.applicationContext, n).also { instance = it }
        }

        fun fresh(c: Context, n: Int) = Engine(c.applicationContext, n)
    }

    fun close() = session.close()
}
