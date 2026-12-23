package com.pro.radio

import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer

/**
 * Opus mono 16kHz via Android MediaCodec (no bundled library, tiny APK).
 * Bitrate tiers 6/8/12/16 kbps are set per talk from server feedback.
 * Honest limit: a few Android 10 devices lack an Opus *encoder*; creation
 * failure is surfaced to the user, and bundling libopus via NDK is the
 * production fallback if Ahmed's trial phones hit that.
 */
class OpusEncoder(private val bitrate: Int) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType("audio/opus")
    private val info = MediaCodec.BufferInfo()

    init {
        val format = MediaFormat.createAudioFormat("audio/opus", 16000, 1)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1280)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    /** One 20ms frame: 320 PCM16 samples in, Opus packet out (may be null
     *  while the encoder primes; caller keeps capturing regardless). */
    fun encode(pcm: ShortArray): ByteArray? {
        val inIndex = codec.dequeueInputBuffer(10_000)
        if (inIndex < 0) return null
        val input: ByteBuffer = codec.getInputBuffer(inIndex) ?: return null
        input.clear()
        for (s in pcm) input.putShort(s)
        codec.queueInputBuffer(inIndex, 0, pcm.size * 2, 0, 0)
        var out: ByteArray? = null
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, 0)
            if (outIndex < 0) break
            val output = codec.getOutputBuffer(outIndex)
            if (output != null && info.size > 0) {
                val bytes = ByteArray(info.size)
                output.position(info.offset)
                output.get(bytes)
                out = bytes
            }
            codec.releaseOutputBuffer(outIndex, false)
        }
        return out
    }

    fun release() { try { codec.stop() } catch (_: Exception) {}; codec.release() }
}

class OpusDecoder {
    private val codec: MediaCodec = MediaCodec.createDecoderByType("audio/opus")
    private val info = MediaCodec.BufferInfo()

    init {
        val format = MediaFormat.createAudioFormat("audio/opus", 16000, 1)
        codec.configure(format, null, null, 0)
        codec.start()
    }

    /** Opus packet in, 320 PCM16 samples out (silence if decoder primes). */
    fun decode(packet: ByteArray): ShortArray {
        val inIndex = codec.dequeueInputBuffer(10_000)
        if (inIndex >= 0) {
            val input = codec.getInputBuffer(inIndex)
            if (input != null) {
                input.clear(); input.put(packet)
                codec.queueInputBuffer(inIndex, 0, packet.size, 0, 0)
            }
        }
        var pcm = ShortArray(320)
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, 5_000)
            if (outIndex < 0) break
            val output = codec.getOutputBuffer(outIndex)
            if (output != null && info.size >= 640) {
                output.position(info.offset)
                pcm = ShortArray(320) { output.short }
            }
            codec.releaseOutputBuffer(outIndex, false)
            break
        }
        return pcm
    }

    fun release() { try { codec.stop() } catch (_: Exception) {}; codec.release() }
}
