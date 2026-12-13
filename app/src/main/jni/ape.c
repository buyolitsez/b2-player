// Monkey's Audio (APE) decoding with FFmpeg's "ape" decoder, built alone by build-ffmpeg.sh: the FFmpeg
// extension's library doesn't have it. Ape.kt cuts the file into packets as FFmpeg's APE demuxer does.
#include <jni.h>
#include <string.h>
#include <android/log.h>
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "B2P/ape", __VA_ARGS__)

typedef struct { AVCodecContext *ctx; AVPacket *pkt; AVFrame *frame; } Ape;

static void release(Ape *a) {
    avcodec_free_context(&a->ctx);
    av_packet_free(&a->pkt);
    av_frame_free(&a->frame);
    av_free(a);
}

// extradata: the 6 bytes FFmpeg's APE demuxer gives the decoder (file version, compression level, format flags).
JNIEXPORT jlong JNICALL Java_dev_buyolitsez_b2player_ApeDecoder_open(
        JNIEnv *env, jclass cls, jbyteArray extradata, jint sampleRate, jint channels, jint bits) {
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_APE);
    Ape *a = av_mallocz(sizeof(Ape));
    a->ctx = avcodec_alloc_context3(codec);
    a->pkt = av_packet_alloc();
    a->frame = av_frame_alloc();
    int size = (*env)->GetArrayLength(env, extradata);
    a->ctx->extradata = av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE);
    a->ctx->extradata_size = size;
    (*env)->GetByteArrayRegion(env, extradata, 0, size, (jbyte *)a->ctx->extradata);
    a->ctx->sample_rate = sampleRate;
    a->ctx->bits_per_coded_sample = bits;
    av_channel_layout_default(&a->ctx->ch_layout, channels);
    int r = avcodec_open2(a->ctx, codec, NULL);
    if (r < 0) { LOGE("open: %s", av_err2str(r)); release(a); return 0; }
    return (jlong)(intptr_t)a;
}

// Decodes one packet into interleaved floats; returns their size in bytes, or -1 on an error.
JNIEXPORT jint JNICALL Java_dev_buyolitsez_b2player_ApeDecoder_decode(
        JNIEnv *env, jclass cls, jlong handle, jobject in, jint size, jobject out) {
    Ape *a = (Ape *)(intptr_t)handle;
    int r = av_new_packet(a->pkt, size);
    if (r < 0) return -1;
    memcpy(a->pkt->data, (*env)->GetDirectBufferAddress(env, in), size);
    r = avcodec_send_packet(a->ctx, a->pkt);
    av_packet_unref(a->pkt);
    if (r < 0) { LOGE("send_packet: %s", av_err2str(r)); return -1; }
    float *dst = (*env)->GetDirectBufferAddress(env, out);
    long room = (*env)->GetDirectBufferCapacity(env, out) / sizeof(float), n = 0;
    int channels = a->ctx->ch_layout.nb_channels;
    while ((r = avcodec_receive_frame(a->ctx, a->frame)) == 0) {
        AVFrame *f = a->frame;
        if (n + (long)f->nb_samples * channels > room) { av_frame_unref(f); LOGE("output too small"); return -1; }
        for (int i = 0; i < f->nb_samples; i++)
            for (int c = 0; c < channels; c++)
                dst[n++] = f->format == AV_SAMPLE_FMT_S16P ? ((int16_t *)f->extended_data[c])[i] / 32768.f
                         : f->format == AV_SAMPLE_FMT_S32P ? ((int32_t *)f->extended_data[c])[i] / 2147483648.f
                         : (f->extended_data[c][i] - 128) / 128.f;  // U8P
        av_frame_unref(f);
    }
    if (r != AVERROR(EAGAIN)) { LOGE("receive_frame: %s", av_err2str(r)); return -1; }
    return n * sizeof(float);
}

JNIEXPORT void JNICALL Java_dev_buyolitsez_b2player_ApeDecoder_flush(JNIEnv *env, jclass cls, jlong handle) {
    avcodec_flush_buffers(((Ape *)(intptr_t)handle)->ctx);
}

JNIEXPORT void JNICALL Java_dev_buyolitsez_b2player_ApeDecoder_close(JNIEnv *env, jclass cls, jlong handle) {
    release((Ape *)(intptr_t)handle);
}
