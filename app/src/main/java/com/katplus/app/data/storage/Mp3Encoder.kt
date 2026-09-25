package com.katplus.app.data.storage

import java.io.OutputStream

/**
 * Kotlin face of libmp3lame (see `src/main/cpp/lame_jni.c`).
 *
 * Android has no platform MP3 encoder — `MediaCodec` decodes MP3 but only
 * encodes AAC/AMR/FLAC/Opus — so every ".mp3" we write goes through LAME.
 *
 * Usage is strictly ordered because LAME's own API is:
 * ```
 * val enc = Mp3Encoder.open(44100, 2, 320, tags)   // tags baked in at init
 * out.write(enc.id3v2Tag())                        // before the first frame
 * while (...) enc.encode(pcm, frames, out)
 * enc.finish(out)                                  // flush + ID3v1 trailer
 * enc.close()
 * ```
 * [finish] returns the corrected Xing/LAME header frame; the caller must patch
 * it over the first frame of the file (at the offset right after the ID3v2
 * tag) or players will read a wrong duration.
 */
class Mp3Encoder private constructor(
    private var handle: Long,
    private val channels: Int
) {
    /** Reused across calls so a long encode doesn't churn the heap. */
    private var outBuf = ByteArray(DEFAULT_OUT_BUF)

    fun id3v2Tag(): ByteArray? = nativeId3v2Tag(handle)

    /**
     * Encodes [frames] frames of interleaved 16-bit PCM and appends whatever
     * complete MP3 frames LAME produced to [out]. Returns bytes written.
     */
    fun encode(pcm: ShortArray, frames: Int, out: OutputStream): Int {
        ensureOutBuf(frames)
        val n = if (channels == 1) {
            nativeEncodeMono(handle, pcm, frames, outBuf)
        } else {
            nativeEncode(handle, pcm, frames, outBuf)
        }
        if (n < 0) throw IllegalStateException("lame_encode_buffer failed: $n")
        if (n > 0) out.write(outBuf, 0, n)
        return n
    }

    /**
     * Flushes the encoder, appends the ID3v1 trailer and returns the corrected
     * Xing/LAME header frame (or null when LAME did not produce one).
     */
    fun finish(out: OutputStream): ByteArray? {
        ensureOutBuf(MAX_CHUNK_FRAMES)
        val n = nativeFlush(handle, outBuf)
        if (n > 0) out.write(outBuf, 0, n)
        nativeId3v1Tag(handle)?.let { out.write(it) }
        return nativeLameTagFrame(handle)
    }

    fun close() {
        if (handle != 0L) {
            nativeClose(handle)
            handle = 0L
        }
    }

    private fun ensureOutBuf(frames: Int) {
        // LAME's documented worst case: 1.25 * samples + 7200.
        val needed = (frames * 5) / 4 + 7200
        if (outBuf.size < needed) outBuf = ByteArray(needed)
    }

    /** Metadata written as an ID3v2 tag at the head of the produced file. */
    data class Tags(
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val year: String? = null,
        val albumArt: ByteArray? = null
    ) {
        // data class + ByteArray: equals/hashCode must compare content, not
        // identity, or two structurally identical tag sets look different.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Tags) return false
            return title == other.title && artist == other.artist &&
                album == other.album && year == other.year &&
                (albumArt?.contentEquals(other.albumArt) ?: (other.albumArt == null))
        }

        override fun hashCode(): Int {
            var result = title?.hashCode() ?: 0
            result = 31 * result + (artist?.hashCode() ?: 0)
            result = 31 * result + (album?.hashCode() ?: 0)
            result = 31 * result + (year?.hashCode() ?: 0)
            result = 31 * result + (albumArt?.contentHashCode() ?: 0)
            return result
        }
    }

    companion object {
        /** Frames per encode call the native buffer is sized for. */
        const val MAX_CHUNK_FRAMES = 8192
        private const val DEFAULT_OUT_BUF = MAX_CHUNK_FRAMES * 5 / 4 + 7200

        @Volatile
        private var libraryLoaded = false

        @Volatile
        private var loadError: Throwable? = null

        /**
         * True when libemo_mp3.so loaded. Callers use this to fall back to the
         * source container instead of crashing on a device whose ABI we don't
         * ship (should not happen, but a download must never die over it).
         */
        fun isAvailable(): Boolean = ensureLoaded()

        fun loadFailure(): Throwable? = loadError

        private fun ensureLoaded(): Boolean {
            if (libraryLoaded) return true
            synchronized(this) {
                if (libraryLoaded) return true
                return try {
                    System.loadLibrary("emo_mp3")
                    libraryLoaded = true
                    true
                } catch (t: Throwable) {
                    loadError = t
                    false
                }
            }
        }

        /**
         * @param quality LAME's 0..9 (0 = best/slowest). 2 is the usual
         *   "high quality, sane speed" pick and is what we use everywhere.
         */
        fun open(
            sampleRate: Int,
            channels: Int,
            bitrateKbps: Int,
            tags: Tags = Tags(),
            quality: Int = 2
        ): Mp3Encoder {
            check(ensureLoaded()) { "libemo_mp3 not loaded: ${loadError?.message}" }
            require(channels in 1..2) { "unsupported channel count: $channels" }
            val handle = nativeCreate(
                sampleRate, channels, bitrateKbps, quality,
                tags.title, tags.artist, tags.album, tags.year, tags.albumArt
            )
            check(handle != 0L) { "lame_init_params failed (rate=$sampleRate ch=$channels)" }
            return Mp3Encoder(handle, channels)
        }

        @JvmStatic
        private external fun nativeCreate(
            sampleRate: Int, channels: Int, bitrateKbps: Int, quality: Int,
            title: String?, artist: String?, album: String?, year: String?,
            albumArt: ByteArray?
        ): Long

        @JvmStatic
        private external fun nativeEncode(
            handle: Long, pcm: ShortArray, framesPerChannel: Int, out: ByteArray
        ): Int

        @JvmStatic
        private external fun nativeEncodeMono(
            handle: Long, pcm: ShortArray, frames: Int, out: ByteArray
        ): Int

        @JvmStatic
        private external fun nativeFlush(handle: Long, out: ByteArray): Int

        @JvmStatic
        private external fun nativeId3v2Tag(handle: Long): ByteArray?

        @JvmStatic
        private external fun nativeId3v1Tag(handle: Long): ByteArray?

        @JvmStatic
        private external fun nativeLameTagFrame(handle: Long): ByteArray?

        @JvmStatic
        private external fun nativeClose(handle: Long)
    }
}
