package com.katplus.app.data.storage

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.katplus.app.data.log.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Re-encodes an arbitrary audio file to MP3.
 *
 * Android has a decoder for everything VK serves (AAC in the HLS path, MP3 in
 * the progressive one) and an encoder for none of it — `MediaCodec` will not
 * write MP3 — so the pipeline is: MediaExtractor → MediaCodec decoder → 16-bit
 * PCM → LAME ([Mp3Encoder]).
 *
 * The one file we must NOT run through this is a file that is already MP3:
 * re-encoding lossy audio to lossy audio throws away quality for nothing. Ask
 * [isAlreadyMp3] first; the callers do.
 */
@Singleton
class Mp3Transcoder @Inject constructor(
    private val appLogger: AppLogger
) {

    /**
     * True when [file]'s first audio track is already MPEG audio, i.e. an
     * actual `.mp3` payload rather than a file merely named that way. Sniffs the
     * container, so a mislabeled extension can't fool it in either direction.
     */
    fun isAlreadyMp3(file: File): Boolean {
        if (!file.exists() || file.length() == 0L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val idx = firstAudioTrack(extractor) ?: return false
            val mime = extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)
            mime == MIME_MPEG
        } catch (e: Exception) {
            appLogger.w(TAG, "isAlreadyMp3: cannot read ${file.name}: ${e.message}")
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Decode [source] and write an MP3 of it to [dest].
     *
     * [dest] is only created on success — the encode runs into a `.part`
     * sibling that is renamed at the end, so a process kill or a decoder that
     * dies mid-file can never leave a truncated MP3 that looks complete to
     * `validatePlayable`.
     *
     * Returns false (having cleaned up) rather than throwing on any decode
     * problem: a failed conversion must degrade to "keep the original file",
     * never to "lose the download".
     */
    suspend fun transcode(
        source: File,
        dest: File,
        tags: Mp3Encoder.Tags = Mp3Encoder.Tags(),
        bitrateKbps: Int = DEFAULT_BITRATE_KBPS
    ): Boolean = withContext(Dispatchers.IO) {
        if (!Mp3Encoder.isAvailable()) {
            appLogger.w(TAG, "transcode: libemo_mp3 unavailable (${Mp3Encoder.loadFailure()?.message}) — keeping source")
            return@withContext false
        }
        if (!source.exists() || source.length() == 0L) return@withContext false

        val part = File(dest.parentFile, "${dest.name}.part")
        runCatching { dest.parentFile?.mkdirs() }
        runCatching { if (part.exists()) part.delete() }

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: Mp3Encoder? = null
        var id3v2Length = 0L
        var lameTagFrame: ByteArray? = null
        try {
            extractor.setDataSource(source.absolutePath)
            val trackIndex = firstAudioTrack(extractor) ?: run {
                appLogger.w(TAG, "transcode: no audio track in ${source.name}")
                return@withContext false
            }
            extractor.selectTrack(trackIndex)
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext false

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            BufferedOutputStream(part.outputStream(), IO_BUFFER).use { out ->
                val info = MediaCodec.BufferInfo()
                var sawInputEos = false
                var sawOutputEos = false
                // 16-bit interleaved PCM staged here before it goes to LAME.
                // Sized on first use, once the decoder tells us the real
                // channel count.
                var pcmChunk = ShortArray(0)
                var pcmChannels = 0

                while (!sawOutputEos) {
                    coroutineContext.ensureActive()

                    if (!sawInputEos) {
                        val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                        if (inIndex >= 0) {
                            val inBuf = decoder.getInputBuffer(inIndex)
                            val size = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                    inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sawInputEos = true
                            } else {
                                decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    when (val outIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            // The ONLY authoritative PCM format. The input
                            // format's sample rate / channel count can differ
                            // from what the decoder actually emits (HE-AAC
                            // reports half the output rate before SBR runs), and
                            // handing LAME the wrong rate yields a file that
                            // plays at the wrong speed.
                            val outFormat = decoder.outputFormat
                            val rate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            val channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            val pcmEncoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            } else {
                                android.media.AudioFormat.ENCODING_PCM_16BIT
                            }
                            if (pcmEncoding != android.media.AudioFormat.ENCODING_PCM_16BIT) {
                                appLogger.w(TAG, "transcode: ${source.name} decodes to PCM encoding $pcmEncoding, not 16-bit — keeping source")
                                return@withContext false
                            }
                            if (channels !in 1..2) {
                                // LAME encodes mono and stereo only. Bailing
                                // keeps the original file, which still plays.
                                appLogger.w(TAG, "transcode: ${source.name} has $channels channels — keeping source")
                                return@withContext false
                            }
                            encoder = Mp3Encoder.open(rate, channels, bitrateKbps, tags)
                            encoder.id3v2Tag()?.let { tag ->
                                out.write(tag)
                                id3v2Length = tag.size.toLong()
                            }
                            pcmChunk = ShortArray(Mp3Encoder.MAX_CHUNK_FRAMES * channels)
                            pcmChannels = channels
                        }

                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit

                        else -> {
                            if (outIndex >= 0) {
                                val enc = encoder
                                val outBuf = decoder.getOutputBuffer(outIndex)
                                if (enc != null && outBuf != null && info.size > 0 && pcmChannels > 0) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    writePcm(outBuf, pcmChunk, pcmChannels, enc, out)
                                }
                                decoder.releaseOutputBuffer(outIndex, false)
                                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                    sawOutputEos = true
                                }
                            }
                        }
                    }
                }

                val enc = encoder
                if (enc == null) {
                    appLogger.w(TAG, "transcode: ${source.name} produced no PCM — keeping source")
                    return@withContext false
                }
                lameTagFrame = enc.finish(out)
                out.flush()
            }

            // Patch the real Xing/LAME header over the placeholder frame LAME
            // wrote first. Without this every player reads the placeholder's
            // zeroed duration and shows the track as 0:00 (or refuses to seek).
            lameTagFrame?.let { frame ->
                RandomAccessFile(part, "rw").use { raf ->
                    raf.seek(id3v2Length)
                    raf.write(frame)
                }
            }

            // R3 (`4_V13`): flush the staged file to storage before the rename.
            // Best effort by decision (see `StorageMigration.syncBestEffort` and
            // `1_V14` §7): a FUSE volume can reject fsync, and making that fatal
            // would disable conversion entirely. The publish is gated by
            // MIN_OUTPUT_BYTES above and by the caller's validatePlayable.
            runCatching { RandomAccessFile(part, "rw").use { it.fd.sync() } }
                .onFailure { appLogger.w(TAG, "transcode: ${source.name} fsync unavailable: ${it.message}") }
            if (part.length() < MIN_OUTPUT_BYTES) {
                appLogger.w(TAG, "transcode: ${source.name} produced only ${part.length()}B — discarding")
                runCatching { part.delete() }
                return@withContext false
            }
            // K-06 class (delete-before-commit): the previous code deleted an
            // existing `dest` BEFORE the rename and then copied over the gap, so
            // one failed rename destroyed the earlier conversion and the copy
            // had nothing to replace. rename(2) replaces the destination
            // atomically — use it directly and never remove `dest` on a path
            // that can still fail.
            if (!part.renameTo(dest)) {
                // Fallback without data loss: prepare a sibling copy first, then
                // swap it in. `dest` is untouched until the swap succeeds.
                val swap = File(dest.parentFile, "${dest.name}.swap")
                runCatching { if (swap.exists()) swap.delete() }
                val prepared = runCatching {
                    part.copyTo(swap, overwrite = true)
                    RandomAccessFile(swap, "rw").use { it.fd.sync() }
                    true
                }.getOrDefault(false)
                if (!prepared || !swap.renameTo(dest)) {
                    runCatching { swap.delete() }
                    runCatching { part.delete() }
                    appLogger.w(
                        TAG,
                        "transcode: ${source.name} could not publish ${part.name} -> ${dest.name}"
                    )
                    return@withContext false
                }
                runCatching { part.delete() }
            }
            val ok = dest.exists() && dest.length() >= MIN_OUTPUT_BYTES
            if (ok) {
                appLogger.i(TAG, "transcode: ${source.name} (${source.length()}B) -> ${dest.name} (${dest.length()}B)")
            }
            ok
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { part.delete() }
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "transcode failed for ${source.name}: ${e.message}")
            runCatching { part.delete() }
            false
        } finally {
            runCatching { encoder?.close() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * Drain one decoded PCM buffer into the encoder, in chunks of at most
     * [Mp3Encoder.MAX_CHUNK_FRAMES] frames. The chunk cap is not cosmetic: the
     * native side encodes into a fixed buffer sized for exactly that many
     * frames, so a larger single call would overrun it.
     */
    private fun writePcm(
        buffer: ByteBuffer,
        pcmChunk: ShortArray,
        channels: Int,
        encoder: Mp3Encoder,
        out: java.io.OutputStream
    ) {
        val shorts = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
        while (shorts.hasRemaining()) {
            val n = minOf(shorts.remaining(), pcmChunk.size)
            // Trim to whole frames so a chunk boundary never splits a stereo
            // sample pair — that would swap L/R for the rest of the file.
            val whole = n - (n % channels)
            if (whole <= 0) break
            shorts.get(pcmChunk, 0, whole)
            encoder.encode(pcmChunk, whole / channels, out)
        }
    }

    private fun firstAudioTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    companion object {
        private const val TAG = "Mp3Transcoder"
        private const val MIME_MPEG = "audio/mpeg"
        private const val TIMEOUT_US = 10_000L
        private const val IO_BUFFER = 64 * 1024
        private const val MIN_OUTPUT_BYTES = 10 * 1024L

        /**
         * 320 kbps CBR. Everything reaching this class is already lossy (VK
         * serves AAC over HLS), so the re-encode is a second generation; a high
         * bitrate is what keeps that from being audible.
         */
        const val DEFAULT_BITRATE_KBPS = 320
    }
}
