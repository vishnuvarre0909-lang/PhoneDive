package com.phonedive.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * Listens for the word "Dive" the whole time, on the phone itself (no internet, no beeps, no gaps).
 * It only knows a handful of words, and nothing it hears is saved or sent anywhere.
 */
class WakeWord(
    private val ctx: Context,
    private val onStatus: (String) -> Unit,
    private val onWake: () -> Unit,
    private val onBroken: () -> Unit
) : Thread("WakeWord") {

    companion object {
        private const val ASSET = "model-en-us"
        private const val RATE = 16000
        private const val SURE = 0.55 // how certain it must be that it heard "dive"

        // Lookalike words are listed so that "five" or "drive" isn't forced into "dive"
        private const val WORDS = """["dive","hey dive","ok dive","phone dive","drive","five","die","time",
            "type","live","dime","diver","arrive","light","why","[unk]"]"""

        private var model: Model? = null // loading takes a moment, so it is kept

        /** False when the APK was built without the speech model. */
        fun isBundled(ctx: Context): Boolean = try {
            !ctx.assets.list(ASSET).isNullOrEmpty()
        } catch (_: Exception) { false }

        @Synchronized
        private fun load(ctx: Context): Model = model ?: run {
            // The engine needs real files, so the model is unpacked once per app version
            val dir = File(ctx.filesDir, ASSET)
            val stamp = File(ctx.filesDir, "$ASSET.version")
            val version = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode.toString()
            if (!stamp.exists() || stamp.readText() != version) {
                dir.deleteRecursively()
                unpack(ctx, ASSET, dir)
                stamp.writeText(version)
            }
            Model(dir.absolutePath).also { model = it }
        }

        private fun unpack(ctx: Context, from: String, to: File) {
            val children = ctx.assets.list(from).orEmpty()
            if (children.isEmpty()) {
                ctx.assets.open(from).use { i -> to.outputStream().use { o -> i.copyTo(o) } }
            } else {
                to.mkdirs()
                for (c in children) unpack(ctx, "$from/$c", File(to, c))
            }
        }
    }

    @Volatile private var stopped = false

    /** Stops and waits briefly, so the microphone is free for the next listener. */
    fun finish() {
        stopped = true
        if (currentThread() !== this) try { join(400) } catch (_: InterruptedException) {}
    }

    override fun run() {
        val ears = try {
            onStatus("Getting ready…")
            Recognizer(load(ctx), RATE.toFloat(), WORDS).apply { setWords(true) }
        } catch (_: Throwable) { // also covers a missing native library
            if (!stopped) onBroken()
            return
        }
        var heard = false
        try {
            while (!stopped && !heard) {
                heard = listen(ears)
                if (!stopped && !heard) pause(700) // the mic was taken or muted: try again
            }
        } finally {
            ears.close()
        }
        if (heard && !stopped) onWake()
    }

    private fun pause(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (!stopped && System.currentTimeMillis() < end) sleep(50)
    }

    /** Returns true when it hears "Dive", false when the microphone stops working. */
    @SuppressLint("MissingPermission") // the service checks it first
    private fun listen(ears: Recognizer): Boolean {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val mic = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
        } catch (_: Exception) {
            onStatus("The microphone couldn't start. Trying again…")
            return false
        }
        try {
            if (mic.state != AudioRecord.STATE_INITIALIZED) {
                onStatus("The microphone couldn't start. Trying again…")
                return false
            }
            mic.startRecording()
            val buf = ShortArray(RATE / 10)
            var silentChunks = 0
            var ready = false
            while (!stopped) {
                val n = mic.read(buf, 0, buf.size)
                if (n <= 0) {
                    onStatus("The microphone is busy. Trying again…")
                    return false
                }
                // Android sends pure zeros when the mic is blocked or another app has it
                var zero = true
                for (i in 0 until n) if (buf[i] != 0.toShort()) { zero = false; break }
                silentChunks = if (zero) silentChunks + 1 else 0
                if (silentChunks >= 50) {
                    onStatus("Hearing nothing. The microphone may be blocked or in use by another app.")
                    return false
                }
                if (!zero && !ready) {
                    ready = true
                    onStatus("Ready. Say \"Dive\", wait for red, then speak.")
                }
                if (ears.acceptWaveForm(buf, n) && isDive(ears.result)) return true
            }
        } catch (_: Exception) {
            onStatus("The microphone stopped. Trying again…")
        } finally {
            try { mic.stop() } catch (_: Exception) {}
            mic.release()
            if (!stopped) ears.reset()
        }
        return false
    }

    private fun isDive(json: String): Boolean {
        val words = JSONObject(json).optJSONArray("result") ?: return false
        for (i in 0 until words.length()) {
            val w = words.optJSONObject(i) ?: continue
            if (w.optString("word") == "dive" && w.optDouble("conf") >= SURE) return true
        }
        return false
    }
}
