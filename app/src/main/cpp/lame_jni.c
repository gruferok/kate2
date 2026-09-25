/*
 * Thin JNI bridge over libmp3lame. Android ships no MP3 *encoder* (MediaCodec
 * decodes MP3 but only encodes AAC/AMR/FLAC/Opus), so shipping LAME is the
 * only way to write .mp3 on device.
 *
 * Lifecycle mirrors LAME's own contract, which is order-sensitive:
 *   nativeCreate()  -> lame_init + params + id3tag_* + lame_init_params
 *   nativeId3v2Tag()-> the ID3v2 blob, MUST be written before the first frame
 *   nativeEncode()* -> interleaved 16-bit PCM in, MP3 frames out
 *   nativeFlush()   -> final partial frame
 *   nativeLameTagFrame() -> corrected Xing/LAME header frame to patch in
 *   nativeClose()
 * Tags must be set BEFORE lame_init_params, hence they are arguments to
 * nativeCreate rather than separate setters.
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <android/log.h>
#include "lame.h"

#define LOG_TAG "EmoMp3"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct {
    lame_global_flags *gfp;
    unsigned char *mp3buf;
    size_t mp3buf_size;
} emo_encoder;

static char *dup_utf(JNIEnv *env, jstring s) {
    if (s == NULL) return NULL;
    const char *raw = (*env)->GetStringUTFChars(env, s, NULL);
    if (raw == NULL) return NULL;
    char *copy = strdup(raw);
    (*env)->ReleaseStringUTFChars(env, s, raw);
    return copy;
}

JNIEXPORT jlong JNICALL
Java_com_katplus_app_data_storage_Mp3Encoder_nativeCreate(
        JNIEnv *env, jclass clazz,
        jint sampleRate, jint channels, jint bitrateKbps, jint quality,
        jstring title, jstring artist, jstring album, jstring year,
        jbyteArray albumArt) {
    (void) clazz;
    lame_global_flags *gfp = lame_init();
    if (gfp == NULL) return 0;

    lame_set_in_samplerate(gfp, sampleRate);
    lame_set_num_channels(gfp, channels);
    lame_set_mode(gfp, channels == 1 ? MONO : JOINT_STEREO);
    lame_set_brate(gfp, bitrateKbps);
    lame_set_VBR(gfp, vbr_off);            /* CBR: predictable size + bitrate */
    lame_set_quality(gfp, quality);        /* 2 = near-best, ~3x faster than 0 */
    /* We own the output stream (no FILE*), so LAME must not try to write tags
     * itself - we fetch them with lame_get_id3v2_tag/lame_get_id3v1_tag. */
    lame_set_write_id3tag_automatic(gfp, 0);

    id3tag_init(gfp);
    id3tag_add_v2(gfp);
    char *c_title = dup_utf(env, title);
    char *c_artist = dup_utf(env, artist);
    char *c_album = dup_utf(env, album);
    char *c_year = dup_utf(env, year);
    if (c_title) id3tag_set_title(gfp, c_title);
    if (c_artist) id3tag_set_artist(gfp, c_artist);
    if (c_album) id3tag_set_album(gfp, c_album);
    if (c_year) id3tag_set_year(gfp, c_year);
    if (albumArt != NULL) {
        jsize art_len = (*env)->GetArrayLength(env, albumArt);
        if (art_len > 0) {
            jbyte *art = (*env)->GetByteArrayElements(env, albumArt, NULL);
            if (art != NULL) {
                id3tag_set_albumart(gfp, (const char *) art, (size_t) art_len);
                (*env)->ReleaseByteArrayElements(env, albumArt, art, JNI_ABORT);
            }
        }
    }

    int rc = lame_init_params(gfp);
    free(c_title);
    free(c_artist);
    free(c_album);
    free(c_year);
    if (rc < 0) {
        LOGE("lame_init_params failed: %d", rc);
        lame_close(gfp);
        return 0;
    }

    emo_encoder *enc = (emo_encoder *) calloc(1, sizeof(emo_encoder));
    if (enc == NULL) {
        lame_close(gfp);
        return 0;
    }
    enc->gfp = gfp;
    /* LAME's worst case is 1.25*samples + 7200; our PCM chunks are bounded by
     * the Kotlin side (8192 frames), so one fixed buffer covers every call.
     * The extra 64 KiB headroom also covers the ID3v2 tag path. */
    enc->mp3buf_size = 8192 * 5 / 4 + 7200 + 65536;
    enc->mp3buf = (unsigned char *) malloc(enc->mp3buf_size);
    if (enc->mp3buf == NULL) {
        lame_close(gfp);
        free(enc);
        return 0;
    }
    return (jlong) (intptr_t) enc;
}

JNIEXPORT jint JNICALL
Java_com_katplus_app_data_storage_Mp3Encoder_nativeEncode(
        JNIEnv *env, jclass clazz, jlong handle,
        jshortArray pcm, jint framesPerChannel, jbyteArray out) {
    (void) clazz;
    emo_encoder *enc = (emo_encoder *) (intptr_t) handle;
    if (enc == NULL) return -1;
    jshort *samples = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (samples == NULL) return -1;
    int written = lame_encode_buffer_interleaved(
            enc->gfp, samples, framesPerChannel, enc->mp3buf, (int) enc->mp3buf_size);
    (*env)->ReleaseShortArrayElements(env, pcm, samples, JNI_ABORT);
    if (written > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, written, (const jbyte *) enc->mp3buf);
    }
    return written;
}

/* Mono input: LAME wants two channel buffers, we hand it the same one twice. */
JNIEXPORT jint JNICALL
Java_com_katplus_app_data_storage_Mp3Encoder_nativeEncodeMono(
        JNIEnv *env, jclass clazz, jlong handle,
        jshortArray pcm, jint frames, jbyteArray out) {
    (void) clazz;
    emo_encoder *enc = (emo_encoder *) (intptr_t) handle;
    if (enc == NULL) return -1;
    jshort *samples = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (samples == NULL) return -1;
    int written = lame_encode_buffer(
            enc->gfp, samples, samples, frames, enc->mp3buf, (int) enc->mp3buf_size);
    (*env)->ReleaseShortArrayElements(env, pcm, samples, JNI_ABORT);
    if (written > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, written, (const jbyte *) enc->mp3buf);
    }
    return written;
}

JNIEXPORT jint JNICALL
Java_com_katplus_app_data_storage_Mp3Encoder_nativeFlush(
        JNIEnv *env, jclass clazz, jlong handle, jbyteArray out) {
    (void) clazz;
    emo_encoder *enc = (emo_encoder *) (intptr_t) handle;
    if (enc == NULL) return -1;
    int written = lame_encode_flush(enc->gfp, enc->mp3buf, (int) enc->mp3buf_size);
    if (written > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, written, (const jbyte *) enc->mp3buf);
    }
    return written;
}

static jbyteArray tag_to_array(JNIEnv *env, emo_encoder *enc, int v2) {
    size_t needed = v2
            ? lame_get_id3v2_tag(enc->gfp, NULL, 0)
            : lame_get_id3v1_tag(enc->gfp, NULL, 0);
    if (needed == 0) return NULL;
    unsigned char *buf = (unsigned char *) malloc(needed);
    if (buf == NULL) return NULL;
    size_t got = v2
            ? lame_get_id3v2_tag(enc->gfp, buf, needed)
            : lame_get_id3v1_tag(enc->gfp, buf, needed);
    jbyteArray arr = NULL;
    if (got > 0 && got <= needed) {
        arr = (*env)->NewByteArray(env, (jsize) got);
        if (arr != NULL) {
            (*env)->SetByteArrayRegion(env, arr, 0, (jsize) got, (const jbyte *) buf);
        }
    }
    free(buf);
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_katplus_app_data_storage_Mp3Encoder_nativeId3v2Tag(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void) clazz;
    emo_encoder *enc = (emo_encoder *) (intptr_t) handle;
    if (enc == NULL) return NULL;
    return tag_to_array(env, enc, 1);
}

JNIEXPORT jbyteArray JNICALL
Java_com_katplus_app_data_storage_Mp3Encoder_nativeId3v1Tag(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void) clazz;
    emo_encoder *enc = (emo_encoder *) (intptr_t) handle;
    if (enc == NULL) return NULL;
    return tag_to_array(env, enc, 0);
}

/*
 * The Xing/LAME header LAME writes at the head of the stream carries the frame
 * count and is only correct once encoding is finished. lame_get_lametag_frame
 * hands back the corrected first frame so the caller can seek back and patch
 * it - without this, players show a wrong duration for the file.
 */
JNIEXPORT jbyteArray JNICALL
Java_com_katplus_app_data_storage_Mp3Encoder_nativeLameTagFrame(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void) clazz;
    emo_encoder *enc = (emo_encoder *) (intptr_t) handle;
    if (enc == NULL) return NULL;
    size_t needed = lame_get_lametag_frame(enc->gfp, NULL, 0);
    if (needed == 0) return NULL;
    unsigned char *buf = (unsigned char *) malloc(needed);
    if (buf == NULL) return NULL;
    size_t got = lame_get_lametag_frame(enc->gfp, buf, needed);
    jbyteArray arr = NULL;
    if (got > 0) {
        arr = (*env)->NewByteArray(env, (jsize) got);
        if (arr != NULL) {
            (*env)->SetByteArrayRegion(env, arr, 0, (jsize) got, (const jbyte *) buf);
        }
    }
    free(buf);
    return arr;
}

JNIEXPORT void JNICALL
Java_com_katplus_app_data_storage_Mp3Encoder_nativeClose(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    emo_encoder *enc = (emo_encoder *) (intptr_t) handle;
    if (enc == NULL) return;
    if (enc->gfp) lame_close(enc->gfp);
    free(enc->mp3buf);
    free(enc);
}
