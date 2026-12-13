// Monkey's Audio (APE) decoding with FFmpeg's "ape" decoder from libffmpegJNI.so of the Jellyfin FFmpeg extension.
// The extension's own decoder can't open APE: it neither maps a MIME type to it nor sets the bits per sample
// that the decoder needs. FFmpeg's functions are taken from the library with dlsym, so no FFmpeg headers are
// needed; the few structure fields used are declared below, and they have stayed in place since FFmpeg 3.
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "B2P/ape", __VA_ARGS__)
#define AVERROR_EOF (-(int)('E' | 'O' << 8 | 'F' << 16 | (unsigned)' ' << 24))
enum { FMT_U8P = 5, FMT_S16P = 6, FMT_S32P = 7 };  // AVSampleFormat
enum { PADDING = 64 };                              // AV_INPUT_BUFFER_PADDING_SIZE

typedef struct { int codec_type, codec_id; uint32_t codec_tag; uint8_t *extradata; int extradata_size; } Params;
typedef struct { uint8_t *data[8]; int linesize[8]; uint8_t **extended_data; int width, height, nb_samples, format; } Frame;

static const void *(*find_decoder_by_name)(const char *);
static void *(*alloc_context3)(const void *);
static void (*free_context)(void **);
static Params *(*parameters_alloc)(void);
static int (*parameters_to_context)(void *, const Params *);
static void (*parameters_free)(Params **);
static int (*opt_set)(void *, const char *, const char *, int);
static int (*opt_set_int)(void *, const char *, int64_t, int);
static int (*open2)(void *, const void *, void *);
static void *(*av_malloc)(size_t);
static void *(*packet_alloc)(void);
static void (*packet_free)(void **);
static int (*packet_from_data)(void *, uint8_t *, int);
static void (*packet_unref)(void *);
static Frame *(*frame_alloc)(void);
static void (*frame_free)(Frame **);
static void (*frame_unref)(Frame *);
static int (*send_packet)(void *, const void *);
static int (*receive_frame)(void *, Frame *);
static void (*flush_buffers)(void *);

typedef struct { void *ctx; void *pkt; Frame *frame; int channels; } Ape;

static int load(void) {
    if (receive_frame) return 1;
    void *lib = dlopen("libffmpegJNI.so", RTLD_NOW);
    if (!lib) { LOGE("%s", dlerror()); return 0; }
#define SYM(var, name) if (!(*(void **)&var = dlsym(lib, name))) { LOGE("no %s", name); return 0; }
    SYM(find_decoder_by_name, "avcodec_find_decoder_by_name") SYM(alloc_context3, "avcodec_alloc_context3")
    SYM(free_context, "avcodec_free_context") SYM(parameters_alloc, "avcodec_parameters_alloc")
    SYM(parameters_to_context, "avcodec_parameters_to_context") SYM(parameters_free, "avcodec_parameters_free")
    SYM(opt_set, "av_opt_set") SYM(opt_set_int, "av_opt_set_int") SYM(open2, "avcodec_open2") SYM(av_malloc, "av_malloc")
    SYM(packet_alloc, "av_packet_alloc") SYM(packet_free, "av_packet_free") SYM(packet_from_data, "av_packet_from_data")
    SYM(packet_unref, "av_packet_unref") SYM(frame_alloc, "av_frame_alloc") SYM(frame_free, "av_frame_free")
    SYM(frame_unref, "av_frame_unref") SYM(send_packet, "avcodec_send_packet") SYM(flush_buffers, "avcodec_flush_buffers")
    SYM(receive_frame, "avcodec_receive_frame")
    return 1;
}

static void release(Ape *a) {
    free_context(&a->ctx);
    packet_free(&a->pkt);
    frame_free(&a->frame);
    free(a);
}

// extradata: the 6 bytes FFmpeg's APE demuxer gives the decoder (file version, compression level, format flags).
JNIEXPORT jlong JNICALL Java_dev_buyolitsez_b2player_ApeDecoder_open(
        JNIEnv *env, jclass cls, jbyteArray extradata, jint sampleRate, jint channels, jint bits) {
    const void *codec;
    if (!load() || !(codec = find_decoder_by_name("ape"))) return 0;
    Ape *a = calloc(1, sizeof(Ape));
    a->channels = channels;
    a->ctx = alloc_context3(codec);
    a->pkt = packet_alloc();
    a->frame = frame_alloc();
    Params *p = parameters_alloc();
    int size = (*env)->GetArrayLength(env, extradata);
    p->extradata = av_malloc(size + PADDING);
    memset(p->extradata, 0, size + PADDING);
    (*env)->GetByteArrayRegion(env, extradata, 0, size, (jbyte *)p->extradata);
    p->extradata_size = size;
    int r = parameters_to_context(a->ctx, p);
    parameters_free(&p);
    if (r >= 0) r = opt_set_int(a->ctx, "ar", sampleRate, 0);
    if (r >= 0) r = opt_set(a->ctx, "ch_layout", channels == 1 ? "mono" : "stereo", 0);
    if (r >= 0) r = opt_set_int(a->ctx, "bits_per_coded_sample", bits, 0);
    if (r >= 0) r = open2(a->ctx, codec, NULL);
    if (r < 0) { LOGE("open: %d", r); release(a); return 0; }
    return (jlong)(intptr_t)a;
}

// Decodes one packet into interleaved floats; returns their size in bytes, or -1 on an error.
JNIEXPORT jint JNICALL Java_dev_buyolitsez_b2player_ApeDecoder_decode(
        JNIEnv *env, jclass cls, jlong handle, jobject in, jint size, jobject out) {
    Ape *a = (Ape *)(intptr_t)handle;
    uint8_t *data = av_malloc(size + PADDING);
    memcpy(data, (*env)->GetDirectBufferAddress(env, in), size);
    memset(data + size, 0, PADDING);
    packet_from_data(a->pkt, data, size);
    int r = send_packet(a->ctx, a->pkt);
    packet_unref(a->pkt);
    if (r < 0) { LOGE("send_packet: %d", r); return -1; }
    float *dst = (*env)->GetDirectBufferAddress(env, out);
    long room = (*env)->GetDirectBufferCapacity(env, out) / sizeof(float), n = 0;
    while ((r = receive_frame(a->ctx, a->frame)) == 0) {
        Frame *f = a->frame;
        if (n + (long)f->nb_samples * a->channels > room) { frame_unref(f); LOGE("output too small"); return -1; }
        for (int i = 0; i < f->nb_samples; i++)
            for (int c = 0; c < a->channels; c++)
                dst[n++] = f->format == FMT_S16P ? ((int16_t *)f->extended_data[c])[i] / 32768.f
                         : f->format == FMT_S32P ? ((int32_t *)f->extended_data[c])[i] / 2147483648.f
                         : (f->extended_data[c][i] - 128) / 128.f;
        frame_unref(f);
    }
    if (r != -EAGAIN && r != AVERROR_EOF) { LOGE("receive_frame: %d", r); return -1; }
    return n * sizeof(float);
}

JNIEXPORT void JNICALL Java_dev_buyolitsez_b2player_ApeDecoder_flush(JNIEnv *env, jclass cls, jlong handle) {
    flush_buffers(((Ape *)(intptr_t)handle)->ctx);
}

JNIEXPORT void JNICALL Java_dev_buyolitsez_b2player_ApeDecoder_close(JNIEnv *env, jclass cls, jlong handle) {
    release((Ape *)(intptr_t)handle);
}
