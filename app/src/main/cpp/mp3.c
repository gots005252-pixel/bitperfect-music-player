// MP3 を 32bit float で復号する（minimp3、CC0）。OS のデコーダーは 16bit に丸め、0 dBFS を超えた波形を切り落とすため。
#define MINIMP3_IMPLEMENTATION
#define MINIMP3_FLOAT_OUTPUT
#include "minimp3.h"
#include <jni.h>

typedef struct { mp3dec_t dec; int samples; uint8_t in[16384 + 64]; float pcm[MINIMP3_MAX_SAMPLES_PER_FRAME]; float conv[MINIMP3_MAX_SAMPLES_PER_FRAME]; } state_t;

JNIEXPORT jlong JNICALL Java_jp_tokan_bitperfect_Mp3Native_open(JNIEnv *env, jobject self) {
    state_t *s = calloc(1, sizeof(state_t));
    if (s) { mp3dec_init(&s->dec); s->samples = 1152; }
    return (jlong) (intptr_t) s;
}

JNIEXPORT void JNICALL Java_jp_tokan_bitperfect_Mp3Native_close(JNIEnv *env, jobject self, jlong h) { free((void *) (intptr_t) h); }

/** 1 パケット（ふつう 1 フレーム）を復号し、channels ch の float を out に書く。戻り値はバイト数、サンプルレートが違えば -1。 */
JNIEXPORT jint JNICALL Java_jp_tokan_bitperfect_Mp3Native_decode(JNIEnv *env, jobject self, jlong h, jbyteArray packet, jint size,
                                                                 jint rate, jint channels, jbyteArray out) {
    state_t *s = (state_t *) (intptr_t) h;
    if (!s || size < 0 || size > 16384 || size > (*env)->GetArrayLength(env, packet) || channels < 1 || channels > 2) return -2;
    (*env)->GetByteArrayRegion(env, packet, 0, size, (jbyte *) s->in);
    memset(s->in + size, 0, 64);
    const jint cap = (*env)->GetArrayLength(env, out);
    int pos = 0, written = 0;
    while (pos < size) {
        mp3dec_frame_info_t info;
        memset(&info, 0, sizeof info);
        int n = mp3dec_decode_frame(&s->dec, s->in + pos, size - pos, s->pcm, &info);
        if (info.hz && info.hz != rate) return -1;
        int ch = info.channels;
        if (n > 0) s->samples = n;
        else { // シーク直後（前のフレームのデータが要る）や壊れたフレーム：時間がずれないよう、その長さの無音にする
            if (pos > 0) break;
            n = s->samples; ch = channels;
            memset(s->pcm, 0, sizeof s->pcm);
        }
        const float *src = s->pcm;
        if (ch != channels) { // 途中でモノラル／ステレオが変わるファイル
            for (int i = 0; i < n; i++) {
                if (channels == 2) s->conv[2 * i] = s->conv[2 * i + 1] = s->pcm[i];
                else s->conv[i] = (s->pcm[2 * i] + s->pcm[2 * i + 1]) * 0.5f;
            }
            src = s->conv;
        }
        int bytes = n * channels * 4;
        if (written + bytes > cap) break;
        (*env)->SetByteArrayRegion(env, out, written, bytes, (const jbyte *) src);
        written += bytes;
        if (info.frame_bytes <= 0) break;
        pos += info.frame_bytes;
    }
    return written;
}
