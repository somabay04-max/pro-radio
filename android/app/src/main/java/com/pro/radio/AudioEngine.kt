package com.pro.radio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.util.TreeMap
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * Capture + playback for push-to-talk.
 * First-word protection: capture+encode starts the instant the button is
 * pressed, frames queue in a pre-roll buffer while the floor grant and the
 * local permit beep happen, then flush paced at 20ms. Speech spoken during
 * the beep is delayed ~100-200ms, never clipped (measured in radio-fx.js).
 * Playback: jitter buffer (starts ~200ms, grows on underruns), redundancy
 * recovery from piggybacked previous frame, PLC repeat-fade on true loss,
 * then optional radio voice effect. Roger beep + squelch tail are generated
 * locally on the receiver when the speaker releases: zero bandwidth.
 */
class AudioEngine(
    private val context: Context,
    private val prefs: Prefs,
    private val sendFrame: (seq: Int, cur: ByteArray, prev: ByteArray?) -> Unit,
) {
    // ---- transmit -----------------------------------------------------------
    @Volatile private var capturing = false
    @Volatile private var granted = false
    private val txQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var txDrained: (() -> Unit)? = null

    fun startTalk(bitrate: Int, redundancy: Boolean) {
        if (capturing) return
        capturing = true
        granted = false
        txQueue.clear()
        thread(name = "radio-tx-send") { senderLoop(redundancy) }
        thread(name = "radio-tx-capture") { captureLoop(bitrate) }
    }

    fun onGrant() { granted = true }

    /** Button released: finish sending buffered speech, then callback. */
    fun stopTalk(onDrained: () -> Unit) {
        capturing = false
        txDrained = onDrained
    }

    /** Channel busy: throw the pre-roll away, send nothing. */
    fun abortTalk() {
        capturing = false
        granted = false
        txQueue.clear()
        txDrained = null
    }

    private fun captureLoop(bitrate: Int) {
        val minBuf = AudioRecord.getMinBufferSize(
            16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minBuf, 6400))
            .build()
        var encoder: OpusEncoder? = null
        try {
            encoder = OpusEncoder(bitrate)
            record.startRecording()
            val pcm = ShortArray(320) // 20ms
            while (capturing) {
                var read = 0
                while (read < 320 && capturing) {
                    val n = record.read(pcm, read, 320 - read)
                    if (n <= 0) break
                    read += n
                }
                if (read == 320) encoder.encode(pcm)?.let { txQueue.put(it) }
            }
        } catch (_: Exception) {
            // Mic/codec failure surfaces as silence; service LCD shows state.
        } finally {
            try { record.stop() } catch (_: Exception) {}
            record.release()
            encoder?.release()
        }
    }

    private fun senderLoop(redundancy: Boolean) {
        var seq = 0
        var prev: ByteArray? = null
        while (capturing || txQueue.isNotEmpty()) {
            if (!granted) { Thread.sleep(10); continue }
            val frame = txQueue.poll()
            if (frame == null) { Thread.sleep(5); continue }
            sendFrame(seq, frame, if (redundancy) prev else null)
            prev = frame
            seq = (seq + 1) % 65536
            Thread.sleep(20) // pace at real time: kind to weak uplinks
        }
        granted = false
        txDrained?.invoke()
        txDrained = null
    }

    // ---- audio focus + loudspeaker (hear it locked, in a pocket) -----------
    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    /** Duck/pause other media while a call plays; restore after. Voice goes
     *  to the loudspeaker. Mic is NOT touched here — listening only. */
    private fun requestFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs).build()
        audioManager.requestAudioFocus(focusRequest!!)
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = true
    }
    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    // ---- receive ------------------------------------------------------------
    private val jitter = TreeMap<Int, ByteArray>()
    @Volatile private var playing = false
    @Volatile private var speakerEnded = false
    @Volatile private var lastSeqSeen = -1

    fun receive(seq: Int, cur: ByteArray, prev: ByteArray?) {
        synchronized(jitter) {
            jitter[seq] = cur
            if (prev != null) {
                val prevSeq = (seq + 65535) % 65536
                if (!jitter.containsKey(prevSeq)) jitter[prevSeq] = prev
            }
            if (seq > lastSeqSeen) lastSeqSeen = seq
        }
        if (!playing) {
            playing = true
            speakerEnded = false
            thread(name = "radio-rx") { playoutLoop() }
        }
    }

    fun onSpeakerEnded() { speakerEnded = true }

    private fun playoutLoop() {
        val minBuf = AudioTrack.getMinBufferSize(
            16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minBuf, 12800))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val decoder = OpusDecoder()
        val fx = RadioFx()
        requestFocus() // incoming voice: loudspeaker, other media ducks/pauses
        track.play()
        Thread.sleep(200) // initial jitter buffer fill
        var expected = synchronized(jitter) { if (jitter.isEmpty()) -1 else jitter.firstKey() }
        var lastPcm = ShortArray(320)
        var underruns = 0
        try {
            while (true) {
                if (expected < 0) {
                    if (speakerEnded) break
                    Thread.sleep(20)
                    expected = synchronized(jitter) {
                        if (jitter.isEmpty()) -1 else jitter.firstKey() }
                    continue
                }
                val packet = synchronized(jitter) { jitter.remove(expected) }
                val pcm: ShortArray
                if (packet != null) {
                    pcm = decoder.decode(packet)
                    lastPcm = pcm
                } else {
                    // PLC: repeat last frame faded (true loss after redundancy)
                    underruns++
                    pcm = ShortArray(320) { (lastPcm[it] * 0.92).toInt().toShort() }
                    lastPcm = pcm
                }
                val floats = FloatArray(320) { pcm[it] / 32768f }
                fx.process(floats, prefs.fxOn)
                val out = ShortArray(320) {
                    (floats[it] * 32767).toInt().coerceIn(-32768, 32767).toShort() }
                track.write(out, 0, out.size)
                expected = (expected + 1) % 65536
                val drained = synchronized(jitter) { jitter.isEmpty() }
                if (speakerEnded && drained && expected > lastSeqSeen) break
                if (underruns > 25 && !speakerEnded) {
                    // Very weak link: rebuild a deeper buffer once.
                    underruns = 0
                    Thread.sleep(150)
                }
            }
        } catch (_: Exception) {
        } finally {
            if (prefs.beepsOn) {
                playPcm(track, RadioFx.beepPcm(RadioFx.ROGER_BEEP_HZ, RadioFx.ROGER_BEEP_MS))
                playPcm(track, RadioFx.squelchTailPcm())
            }
            try { track.stop() } catch (_: Exception) {}
            track.release()
            decoder.release()
            abandonFocus() // other media resumes
            playing = false
            lastSeqSeen = -1
            synchronized(jitter) { jitter.clear() }
        }
    }

    private fun playPcm(track: AudioTrack, pcm: ShortArray) {
        track.write(pcm, 0, pcm.size)
    }

    /** Permit / alert beep on its own short track (does not block speech). */
    fun playBeep(freqHz: Int, ms: Int) {
        if (!prefs.beepsOn) return
        thread(name = "radio-beep") {
            val pcm = RadioFx.beepPcm(freqHz, ms)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(16000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(ms.toLong() + 60)
            track.release()
        }
    }
}
