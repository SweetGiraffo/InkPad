package com.inkpad.tablet.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import com.inkpad.tablet.data.BrushKind
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Click-free, zero-lag procedural paper-friction & action audio engine backed by SoundPool.
 * Uses smooth exponential volume ramping instead of hard stop()/play() cuts so pausing
 * mid-stroke fades cleanly to 0 without pops or clipping.
 */
class StylusAudioEngine(private val context: Context) {

    companion object {
        private const val PREFS_NAME = "inkpad_audio_prefs"
        private const val KEY_VOLUME_PCT = "volume_pct"
        const val MIN_VOLUME_PCT = 0
        const val MAX_VOLUME_PCT = 300
        const val DEFAULT_VOLUME_PCT = 140
        private const val MIN_MOVE_VELOCITY = 0.04f
        private const val IDLE_FADE_MS = 45L
        private const val RAMP_TICK_MS = 16L
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentVol = 0f
    private var targetVol = 0f

    private val idleFadeRunnable = Runnable { fadeToSilence() }
    private val rampRunnable = object : Runnable {
        override fun run() {
            if (activeStreamId == 0) return
            currentVol += (targetVol - currentVol) * 0.42f
            if (targetVol == 0f && currentVol < 0.01f) {
                currentVol = 0f
                soundPool.setVolume(activeStreamId, 0f, 0f)
                return
            }
            soundPool.setVolume(activeStreamId, currentVol, currentVol)
            if (abs(targetVol - currentVol) > 0.008f) {
                mainHandler.postDelayed(this, RAMP_TICK_MS)
            }
        }
    }

    var volumePercent: Int = prefs.getInt(KEY_VOLUME_PCT, DEFAULT_VOLUME_PCT)
        .coerceIn(MIN_VOLUME_PCT, MAX_VOLUME_PCT)
        set(value) {
            val clamped = value.coerceIn(MIN_VOLUME_PCT, MAX_VOLUME_PCT)
            field = clamped
            prefs.edit().putInt(KEY_VOLUME_PCT, clamped).apply()
            if (clamped == 0) stopNibLoop()
        }

    val muted: Boolean get() = volumePercent == 0

    private val soundPool: SoundPool
    private val sampleRate = 22050

    private var fountainLoopId = 0
    private var calligraphyLoopId = 0
    private var ballpointLoopId = 0
    private var tapSoundId = 0
    private var erasePopSoundId = 0
    private var snapLockSoundId = 0

    private var activeStreamId = 0
    private var activeBrushKind: BrushKind? = null

    init {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        soundPool = SoundPool.Builder()
            .setMaxStreams(6)
            .setAudioAttributes(attrs)
            .build()

        val dir = File(context.cacheDir, "audio_v4").apply { mkdirs() }

        // Normalized clean PCM loops with generous headroom (peak ~0.70, zero clipping)
        fountainLoopId = loadSynth(dir, "nib_fountain_clean.wav", synthPaperLoop(cutoff = 0.10, grainHz = 0.0))
        calligraphyLoopId = loadSynth(dir, "nib_calligraphy_clean.wav", synthPaperLoop(cutoff = 0.16, grainHz = 24.0))
        ballpointLoopId = loadSynth(dir, "nib_ballpoint_clean.wav", synthPaperLoop(cutoff = 0.13, grainHz = 0.0))
        tapSoundId = loadSynth(dir, "ui_tap_clean.wav", synthTap(freq = 560.0, durSec = 0.036, decay = 95.0))
        erasePopSoundId = loadSynth(dir, "ui_erase_clean.wav", synthTap(freq = 280.0, durSec = 0.044, decay = 70.0))
        snapLockSoundId = loadSynth(dir, "ui_snap_clean.wav", synthDoubleClick())
    }

    private fun effectiveStreamVolume(baseFactor: Float): Float {
        if (volumePercent <= 0) return 0f
        return (baseFactor * (volumePercent / 100f)).coerceIn(0f, 1.0f)
    }

    fun startOrUpdateNib(brushKind: BrushKind, velocityPxPerMs: Float, pressure: Float) {
        if (muted || brushKind == BrushKind.HIGHLIGHTER || velocityPxPerMs < MIN_MOVE_VELOCITY) {
            fadeToSilence()
            return
        }
        val soundId = when (brushKind) {
            BrushKind.FOUNTAIN -> fountainLoopId
            BrushKind.CALLIGRAPHY -> calligraphyLoopId
            else -> ballpointLoopId
        }
        if (soundId == 0) return

        mainHandler.removeCallbacks(idleFadeRunnable)
        mainHandler.postDelayed(idleFadeRunnable, IDLE_FADE_MS)

        val p = pressure.coerceIn(0.2f, 1.0f)
        val v = ((velocityPxPerMs - MIN_MOVE_VELOCITY) / 1.4f).coerceIn(0.0f, 1.0f)
        val raw = (v * v * 0.4f + v * 0.6f) * (0.6f + p * 0.4f)
        targetVol = effectiveStreamVolume(raw)
        val rate = (0.88f + v * 0.30f).coerceIn(0.78f, 1.30f)

        if (activeStreamId == 0 || activeBrushKind != brushKind) {
            stopNibLoop()
            currentVol = targetVol * 0.35f
            activeStreamId = soundPool.play(soundId, currentVol, currentVol, 1, -1, rate)
            activeBrushKind = brushKind
        } else {
            soundPool.setRate(activeStreamId, rate)
        }
        mainHandler.removeCallbacks(rampRunnable)
        mainHandler.post(rampRunnable)
    }

    /**
     * Smoothly fades the active nib stream down to 0 without hard zero-crossing pops.
     */
    fun fadeToSilence() {
        mainHandler.removeCallbacks(idleFadeRunnable)
        targetVol = 0f
        if (activeStreamId != 0) {
            mainHandler.removeCallbacks(rampRunnable)
            mainHandler.post(rampRunnable)
        }
    }

    fun stopNibLoop() {
        mainHandler.removeCallbacks(idleFadeRunnable)
        mainHandler.removeCallbacks(rampRunnable)
        currentVol = 0f
        targetVol = 0f
        if (activeStreamId != 0) {
            soundPool.setVolume(activeStreamId, 0f, 0f)
            soundPool.stop(activeStreamId)
            activeStreamId = 0
            activeBrushKind = null
        }
    }

    fun playTap() {
        if (muted || tapSoundId == 0) return
        val v = effectiveStreamVolume(0.50f)
        soundPool.play(tapSoundId, v, v, 0, 0, 1.0f)
    }

    fun playErasePop() {
        if (muted || erasePopSoundId == 0) return
        val v = effectiveStreamVolume(0.60f)
        soundPool.play(erasePopSoundId, v, v, 0, 0, 1.0f)
    }

    fun playSnapLock() {
        if (muted || snapLockSoundId == 0) return
        val v = effectiveStreamVolume(0.70f)
        soundPool.play(snapLockSoundId, v, v, 1, 0, 1.0f)
    }

    fun release() {
        stopNibLoop()
        soundPool.release()
    }

    private fun loadSynth(dir: File, name: String, pcm: ShortArray): Int {
        val file = File(dir, name)
        writeWav(file, pcm, sampleRate)
        return soundPool.load(file.absolutePath, 1)
    }

    /**
     * Clean, peak-normalized pink-noise paper texture with zero clipping distortion.
     */
    private fun synthPaperLoop(cutoff: Double, grainHz: Double): ShortArray {
        val n = sampleRate // 1.0s seamless loop
        val buf = DoubleArray(n)
        var b0 = 0.0; var b1 = 0.0; var b2 = 0.0
        var lp1 = 0.0; var lp2 = 0.0
        var dcPrev = 0.0; var dcOut = 0.0
        var peak = 1e-6
        val rng = Random(73)
        for (i in 0 until n) {
            val white = rng.nextDouble(-1.0, 1.0)
            b0 = 0.997 * b0 + white * 0.029
            b1 = 0.985 * b1 + white * 0.032
            b2 = 0.950 * b2 + white * 0.048
            val pink = b0 + b1 + b2 + white * 0.035

            lp1 += cutoff * (pink - lp1)
            lp2 += cutoff * (lp1 - lp2)

            dcOut = lp2 - dcPrev + 0.992 * dcOut
            dcPrev = lp2

            val grain = if (grainHz > 0.0) {
                0.82 + 0.18 * sin(2.0 * PI * i * grainHz / sampleRate)
            } else {
                1.0
            }
            val s = dcOut * grain * loopEnvelope(i, n)
            buf[i] = s
            val a = abs(s)
            if (a > peak) peak = a
        }
        // Normalize cleanly to 0.72 full-scale (loud, warm, ZERO clipping)
        val norm = 0.72 / peak
        val out = ShortArray(n)
        for (i in 0 until n) {
            out[i] = (buf[i] * norm * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun synthTap(freq: Double, durSec: Double, decay: Double): ShortArray {
        val n = (sampleRate * durSec).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / sampleRate
            val env = exp(-decay * t)
            out[i] = (sin(2.0 * PI * freq * t) * env * 21000.0).toInt().toShort()
        }
        return out
    }

    private fun synthDoubleClick(): ShortArray {
        val n = (sampleRate * 0.075).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / sampleRate
            val c1 = sin(2.0 * PI * 720.0 * t) * exp(-105.0 * t)
            val t2 = (t - 0.026).coerceAtLeast(0.0)
            val c2 = if (t >= 0.026) sin(2.0 * PI * 1040.0 * t2) * exp(-115.0 * t2) else 0.0
            out[i] = ((c1 * 0.55 + c2 * 0.75) * 21000.0).toInt().toShort()
        }
        return out
    }

    private fun loopEnvelope(i: Int, total: Int): Double {
        val margin = 512
        return when {
            i < margin -> i.toDouble() / margin
            i >= total - margin -> (total - i).toDouble() / margin
            else -> 1.0
        }
    }

    private fun writeWav(file: File, pcm: ShortArray, rate: Int) {
        val dataSize = pcm.size * 2
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(rate)
        buf.putInt(rate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        for (s in pcm) buf.putShort(s)
        FileOutputStream(file).use { it.write(buf.array()) }
    }
}
