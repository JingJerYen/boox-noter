package com.jingjeryen.booxnoter.record

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import java.io.File

/**
 * Records one on-air segment of audio (SPEC §4.5): 48 kHz mono from the microphone (built-in or
 * USB-C, whichever Android routes), encoded to Opus 64 kbps in Ogg, or AAC in .m4a where the device
 * has no Opus encoder. No noise suppression or gain control: the raw voice goes to the cloud AI.
 *
 * About once a second it reports [onSync]: how many frames the microphone has delivered and the
 * BOOTTIME nanoseconds (the clock of SystemClock.elapsedRealtimeNanos) when the last one was
 * captured. That ties audio to the event log exactly, whatever the encoder's own delays.
 */
class AudioSegment(
    private val dirFile: File,
    val index: Int,
    private val onSync: (framePosition: Long, bootNanos: Long) -> Unit,
    private val onError: (String) -> Unit,
) {
    var file: File? = null; private set
    var codecName: String = ""; private set

    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission") // the editor asks for RECORD_AUDIO before recording
    fun start() {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 4, FRAME_BYTES * 25))
        } catch (t: Throwable) { onError("麥克風無法啟動：${t.message}"); return }
        if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); onError("麥克風無法啟動（權限或被其他 app 使用中）"); return }

        val (codec, muxer, out) = try { openEncoder() } catch (t: Throwable) {
            record.release(); onError("音訊編碼器無法啟動：${t.message}"); return
        }
        file = out
        running = true
        thread = Thread({ loop(record, codec, muxer) }, "audio-$index").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    /** Stops and finalises the file (blocks briefly while the encoder drains). */
    fun stop() {
        running = false
        thread?.join(3000)
        thread = null
    }

    private fun openEncoder(): Triple<MediaCodec, MediaMuxer, File> {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val opus = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, OPUS_BITRATE)
        }
        list.findEncoderForFormat(opus)?.let { name ->
            val f = File(dirFile, "audio_%03d.ogg".format(index))
            val c = MediaCodec.createByCodecName(name)
            c.configure(opus, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            codecName = "opus"
            return Triple(c, MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG), f)
        }
        val aac = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        val name = list.findEncoderForFormat(aac) ?: error("no Opus or AAC encoder")
        val f = File(dirFile, "audio_%03d.m4a".format(index))
        val c = MediaCodec.createByCodecName(name)
        c.configure(aac, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        codecName = "aac"
        return Triple(c, MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4), f)
    }

    private fun loop(record: AudioRecord, codec: MediaCodec, muxer: MediaMuxer) {
        val pcm = ByteArray(FRAME_BYTES)
        val info = MediaCodec.BufferInfo()
        val ts = AudioTimestamp()
        var track = -1
        var framesQueued = 0L
        var lastSync = 0L
        try {
            record.startRecording()
            var eosQueued = false
            var stopDeadline = 0L
            while (true) {
                val stopping = !running
                if (stopping && stopDeadline == 0L) stopDeadline = System.nanoTime() + 2_000_000_000L
                // 1. Feed the encoder: 20 ms of PCM, or (once stopping) an empty end-of-stream buffer.
                if (!eosQueued) {
                    val n = if (stopping) 0 else record.read(pcm, 0, pcm.size)
                    if (n < 0) { onError("麥克風讀取錯誤 $n"); running = false; continue }
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        buf.clear()
                        val len = minOf(n, buf.remaining())
                        buf.put(pcm, 0, len)
                        val pts = framesQueued * 1_000_000L / SAMPLE_RATE
                        codec.queueInputBuffer(inIdx, 0, len, pts, if (stopping) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        framesQueued += len / 2
                        if (stopping) eosQueued = true
                    }
                }
                // 2. Drain what is ready; after end-of-stream, wait for the encoder to finish.
                var done = false
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(info, if (eosQueued) 10_000 else 0)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat); muxer.start()
                    } else if (outIdx >= 0) {
                        val out = codec.getOutputBuffer(outIdx)!!
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0 && track >= 0) muxer.writeSampleData(track, out, info)
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { done = true; break }
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    }
                }
                if (done) break
                if (stopping && System.nanoTime() > stopDeadline) { Log.w(TAG, "encoder did not finish in time"); break }
                // 3. Clock sync about once a second.
                val now = System.nanoTime()
                if (!stopping && now - lastSync > 1_000_000_000L &&
                    record.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS
                ) {
                    lastSync = now
                    onSync(ts.framePosition, ts.nanoTime)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "audio loop", t)
            onError("錄音中斷：${t.message}")
        } finally {
            runCatching { record.stop() }; record.release()
            runCatching { codec.stop() }; codec.release()
            runCatching { if (track >= 0) muxer.stop() }; runCatching { muxer.release() }
        }
    }

    companion object {
        private const val TAG = "AudioSegment"
        const val SAMPLE_RATE = 48_000
        const val OPUS_BITRATE = 64_000
        const val AAC_BITRATE = 96_000
        /** 20 ms of 16-bit mono. */
        private const val FRAME_BYTES = SAMPLE_RATE / 50 * 2
    }
}
