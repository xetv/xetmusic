#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <x264.h>

typedef struct {
    x264_t *enc;
    int w;
    int h;
} Ctx;

JNIEXPORT jlong JNICALL
Java_com_xetmusic_render_X264_open(JNIEnv *env, jobject self, jint w, jint h, jint fps,
                                   jstring jpreset, jint crf, jint maxrate, jint threads) {
    const char *preset = (*env)->GetStringUTFChars(env, jpreset, 0);
    x264_param_t p;
    int rc = x264_param_default_preset(&p, preset, NULL);
    (*env)->ReleaseStringUTFChars(env, jpreset, preset);
    if (rc < 0) return 0;

    p.i_csp = X264_CSP_NV12;
    p.i_width = w;
    p.i_height = h;
    p.i_fps_num = fps;
    p.i_fps_den = 1;
    p.i_timebase_num = 1;
    p.i_timebase_den = fps;
    p.b_vfr_input = 0;
    p.i_bframe = 0;            /* urutan sampel = urutan tampil, aman untuk MediaMuxer */
    p.b_repeat_headers = 0;    /* SPS/PPS diambil sekali lewat headers() */
    p.b_annexb = 1;
    p.i_threads = threads;
    p.i_keyint_max = fps * 2;
    p.i_keyint_min = fps;
    p.rc.i_rc_method = X264_RC_CRF;
    p.rc.f_rf_constant = (float) crf;
    if (maxrate > 0) {
        p.rc.i_vbv_max_bitrate = maxrate;   /* kbps */
        p.rc.i_vbv_buffer_size = maxrate;   /* ~1 detik */
    }
    p.vui.b_fullrange = 0;
    p.vui.i_colorprim = 1;     /* BT.709 */
    p.vui.i_transfer = 1;
    p.vui.i_colmatrix = 1;
    if ((long) w * h * fps > 1920L * 1088L * 60L) p.i_level_idc = 52;
    x264_param_apply_profile(&p, "high");

    x264_t *e = x264_encoder_open(&p);
    if (!e) return 0;
    Ctx *c = (Ctx *) malloc(sizeof(Ctx));
    c->enc = e;
    c->w = w;
    c->h = h;
    return (jlong) (intptr_t) c;
}

/* Menulis SPS lalu PPS (dengan start code) ke out; meta[0] = panjang SPS, meta[1] = panjang PPS. */
JNIEXPORT jint JNICALL
Java_com_xetmusic_render_X264_headers(JNIEnv *env, jobject self, jlong h, jobject out, jlongArray meta) {
    Ctx *c = (Ctx *) (intptr_t) h;
    x264_nal_t *nal;
    int n = 0;
    if (x264_encoder_headers(c->enc, &nal, &n) < 0) return -1;
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, out);
    int off = 0;
    jlong sps = 0, pps = 0;
    for (int i = 0; i < n; i++) {
        if (nal[i].i_type == NAL_SPS) {
            memcpy(dst + off, nal[i].p_payload, nal[i].i_payload);
            off += nal[i].i_payload;
            sps += nal[i].i_payload;
        }
    }
    for (int i = 0; i < n; i++) {
        if (nal[i].i_type == NAL_PPS) {
            memcpy(dst + off, nal[i].p_payload, nal[i].i_payload);
            off += nal[i].i_payload;
            pps += nal[i].i_payload;
        }
    }
    jlong m[2] = {sps, pps};
    (*env)->SetLongArrayRegion(env, meta, 0, 2, m);
    return off;
}

static int run_encode(JNIEnv *env, Ctx *c, x264_picture_t *in, uint8_t *dst, jlongArray meta) {
    x264_nal_t *nal;
    int n = 0;
    x264_picture_t out;
    int sz = x264_encoder_encode(c->enc, &nal, &n, in, &out);
    if (sz <= 0) return sz;
    memcpy(dst, nal[0].p_payload, sz);
    jlong m[2] = {(jlong) out.i_pts, out.b_keyframe ? 1 : 0};
    (*env)->SetLongArrayRegion(env, meta, 0, 2, m);
    return sz;
}

/* y: plane Y (w*h), uv: plane UV interleaved NV12 (w*h/2). Mengembalikan jumlah byte keluaran (0 = belum ada). */
JNIEXPORT jint JNICALL
Java_com_xetmusic_render_X264_encode(JNIEnv *env, jobject self, jlong h, jobject y, jobject uv,
                                     jlong pts, jobject out, jlongArray meta) {
    Ctx *c = (Ctx *) (intptr_t) h;
    x264_picture_t pic;
    x264_picture_init(&pic);
    pic.img.i_csp = X264_CSP_NV12;
    pic.img.i_plane = 2;
    pic.img.plane[0] = (uint8_t *) (*env)->GetDirectBufferAddress(env, y);
    pic.img.i_stride[0] = c->w;
    pic.img.plane[1] = (uint8_t *) (*env)->GetDirectBufferAddress(env, uv);
    pic.img.i_stride[1] = c->w;
    pic.i_pts = (int64_t) pts;
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, out);
    return run_encode(env, c, &pic, dst, meta);
}

JNIEXPORT jint JNICALL
Java_com_xetmusic_render_X264_flush(JNIEnv *env, jobject self, jlong h, jobject out, jlongArray meta) {
    Ctx *c = (Ctx *) (intptr_t) h;
    if (x264_encoder_delayed_frames(c->enc) <= 0) return 0;
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, out);
    return run_encode(env, c, NULL, dst, meta);
}

JNIEXPORT void JNICALL
Java_com_xetmusic_render_X264_close(JNIEnv *env, jobject self, jlong h) {
    Ctx *c = (Ctx *) (intptr_t) h;
    if (!c) return;
    x264_encoder_close(c->enc);
    free(c);
}
