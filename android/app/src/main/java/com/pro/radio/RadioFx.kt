package com.pro.radio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Real-walkie sound, receiver-side only (zero extra bandwidth; each user
 * controls his own toggle). Moderate by design: intelligibility in site
 * noise wins over authenticity.
 * Chain: noise gate -> bandpass 300-3000Hz -> mild compression -> gentle
 * saturation. Same math as server/test/radio-fx.js where it was measured:
 * 100Hz -16dB, 1000Hz +2.5dB, 6000Hz -19dB, speech envelope corr 0.997.
 */
class RadioFx {
    private class Biquad(highpass: Boolean, freq: Double) {
        private var b0 = 0.0; private var b1 = 0.0; private var b2 = 0.0
        private var a1 = 0.0; private var a2 = 0.0
        private var x1 = 0.0; private var x2 = 0.0
        private var y1 = 0.0; private var y2 = 0.0
        init {
            val sr = 16000.0
            val w = 2 * PI * freq / sr
            val alpha = sin(w) / (2 * 0.7071)
            val c = cos(w)
            val a0 = 1 + alpha
            if (highpass) { b0 = (1 + c) / 2; b1 = -(1 + c); b2 = (1 + c) / 2 }
            else { b0 = (1 - c) / 2; b1 = 1 - c; b2 = (1 - c) / 2 }
            b0 /= a0; b1 /= a0; b2 /= a0; a1 = -2 * c / a0; a2 = (1 - alpha) / a0
        }
        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
    }

    private val hp = Biquad(true, 300.0)
    private val lp = Biquad(false, 3000.0)
    private var env = 0.0
    private var gateGain = 0.0

    /** In-place on float samples -1..1. Bypass leaves samples untouched. */
    fun process(samples: FloatArray, enabled: Boolean) {
        if (!enabled) return
        for (i in samples.indices) {
            var x = samples[i].toDouble()
            val a = abs(x)
            env += (if (a > env) 0.02 else 0.0005) * (a - env)
            val target = if (env > 0.02) 1.0 else 0.08
            gateGain += 0.01 * (target - gateGain)
            x *= gateGain
            x = lp.process(hp.process(x))
            val ax = abs(x)
            if (ax > 0.35) x = (if (x < 0) -1 else 1) * (0.35 + (ax - 0.35) / 3)
            x *= 1.15
            x = tanh(1.5 * x) * 0.8
            samples[i] = x.coerceIn(-0.95, 0.95).toFloat()
        }
    }

    companion object {
        const val PERMIT_BEEP_HZ = 1250; const val PERMIT_BEEP_MS = 90
        const val ROGER_BEEP_HZ = 950;   const val ROGER_BEEP_MS = 110

        /** Short faded beep PCM16, peak 0.25 — clear, not painfully loud. */
        fun beepPcm(freqHz: Int, ms: Int, amp: Double = 0.25): ShortArray {
            val sr = 16000
            val n = sr * ms / 1000
            val fade = sr * 5 / 1000
            return ShortArray(n) { i ->
                var g = amp
                if (i < fade) g *= i.toDouble() / fade
                if (i > n - fade) g *= (n - i).toDouble() / fade
                (g * sin(2 * PI * freqHz * i / sr) * 32767).toInt().toShort()
            }
        }

        /** Squelch tail: 60ms of decaying filtered noise after roger beep. */
        fun squelchTailPcm(): ShortArray {
            val n = 16000 * 60 / 1000
            val lp = Biquad(false, 1800.0)
            var seed = 22222
            return ShortArray(n) { i ->
                seed = seed * 1103515245 + 12345
                val noise = ((seed shr 16) and 0x7FFF) / 16384.0 - 1.0
                val decay = 1.0 - i.toDouble() / n
                (lp.process(noise) * 0.10 * decay * decay * 32767).toInt().toShort()
            }
        }
    }
}
