package com.signal.receiver.ui.sender

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * =============================================================================
 * v1.24.02 (the "Live audio microphone block" round): the owner-side decoder
 * for the kid's MediaRecorder FALLBACK lane.
 * =============================================================================
 *
 * When the kid phone refuses a raw AudioRecord open (the Android-10 budget
 * HAL class — see LiveStreamService.streamAudioViaRecorder) it ships each
 * live-audio clip as an AMR-NB 3GP file (`kind = "amr"`). This object turns
 * such a clip back into the exact WAV the WAV lane always delivered:
 *
 *   3GP bytes -> temp file -> MediaExtractor -> MediaCodec("audio/3gpp")
 *            -> 8 kHz mono 16-bit PCM -> WAV wrapper -> LiveAudioEngine
 *
 * AMR-NB decoding is a mandatory codec on every Android phone, so the
 * owner side adds no new capability requirement. The output is byte-shape
 * identical to the kid's wavBytes(): 44-byte RIFF header + little-endian
 * PCM at the clip's own rate (AMR-NB = 8000 Hz, mono) — so LiveAudioEngine
 * plays it through the unchanged offerWav() path and the owner hears the
 * room instead of "microphone produced no audio".
 *
 * Pure decode, no state: one call per clip. Returns null on any failure
 * (the caller counts it as an undecodable chunk — the existing LV-10
 * streak gives up honestly after five in a row).
 * =============================================================================
 */
internal object SenderAmrDecoder {
    private const val TAG = "SenderAmrDecoder"

    /** Decode one AMR-NB 3GP clip into a WAV (8 kHz mono 16-bit). */
    fun decodeToWav(clipBytes: ByteArray, cacheDir: File): ByteArray? {
        if (clipBytes.size < 64) return null
        val tmp = File(cacheDir, "live_amr_${System.nanoTime()}.3gp")
        return try {
            tmp.writeBytes(clipBytes)
            val pcmRate = decodeToPcm(tmp) ?: return null
            wavBytes(pcmRate.first, pcmRate.second)
        } catch (t: Throwable) {
            Log.w(TAG, "amr clip decode failed: ${t.message}")
            null
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /** MediaExtractor + MediaCodec -> (PCM 16-bit LE mono, sampleRate). */
    private fun decodeToPcm(file: File): Pair<ByteArray, Int>? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var mime = ""
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) {
                    trackIndex = i; mime = m; format = f; break
                }
            }
            if (trackIndex < 0 || format == null) {
                Log.w(TAG, "no audio track in clip")
                return null
            }
            extractor.selectTrack(trackIndex)
            val out = MediaCodec.createDecoderByType(mime)
            codec = out
            out.configure(format, null, null, 0)
            out.start()

            val pcm = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var spins = 0
            while (!outputDone && spins < 2_000) {
                // Feed one access unit per spin while input remains.
                if (!inputDone) {
                    val inIdx = out.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf: ByteBuffer = out.getInputBuffer(inIdx) ?: break
                        val n = extractor.readSampleData(inBuf, 0)
                        if (n < 0) {
                            out.queueInputBuffer(
                                inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            out.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = out.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val ob: ByteBuffer = out.getOutputBuffer(outIdx) ?: break
                    if (info.size > 0) {
                        val chunk = ByteArray(info.size)
                        ob.position(info.offset)
                        ob.get(chunk)
                        pcm.write(chunk)
                    }
                    out.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputDone = true
                    }
                }
                spins++
            }
            val bytes = pcm.toByteArray()
            if (bytes.isEmpty()) return null
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            // AMR-NB is mono; a stereo container (never in practice) is
            // downmixed so the WAV header's mono claim stays honest.
            val ch = runCatching { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(1)
            val mono = if (ch <= 1) bytes else downmixStereo(bytes)
            return mono to rate
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun downmixStereo(bytes: ByteArray): ByteArray {
        val frames = bytes.size / 4
        val out = ByteArray(frames * 2)
        var i = 0
        var o = 0
        while (i + 3 < bytes.size) {
            val l = ((bytes[i].toInt() and 0xff) or (bytes[i + 1].toInt() shl 8)).toShort().toInt()
            val r = ((bytes[i + 2].toInt() and 0xff) or (bytes[i + 3].toInt() shl 8)).toShort().toInt()
            val m = ((l + r) / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[o] = (m and 0xff).toByte()
            out[o + 1] = ((m shr 8) and 0xff).toByte()
            i += 4; o += 2
        }
        return out
    }

    /** 44-byte RIFF/WAVE header + PCM16 LE mono — the kid's wire shape. */
    private fun wavBytes(pcm: ByteArray, sampleRate: Int): ByteArray {
        val dataLen = pcm.size
        val out = ByteArrayOutputStream(44 + dataLen)
        val h = ByteArray(44)
        fun le32(off: Int, v: Int) {
            h[off] = (v and 0xff).toByte()
            h[off + 1] = ((v shr 8) and 0xff).toByte()
            h[off + 2] = ((v shr 16) and 0xff).toByte()
            h[off + 3] = ((v shr 24) and 0xff).toByte()
        }
        fun le16(off: Int, v: Int) {
            h[off] = (v and 0xff).toByte()
            h[off + 1] = ((v shr 8) and 0xff).toByte()
        }
        fun ascii(off: Int, s: String) {
            s.toByteArray(Charsets.US_ASCII).forEachIndexed { i, c -> h[off + i] = c }
        }
        ascii(0, "RIFF"); le32(4, 36 + dataLen); ascii(8, "WAVE")
        ascii(12, "fmt "); le32(16, 16); le16(20, 1); le16(22, 1)
        le32(24, sampleRate); le32(28, sampleRate * 2); le16(32, 2); le16(34, 16)
        ascii(36, "data"); le32(40, dataLen)
        out.write(h); out.write(pcm)
        return out.toByteArray()
    }
}
