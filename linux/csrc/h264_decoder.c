#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavutil/imgutils.h>
#include <libavutil/log.h>
#include <libavutil/pixfmt.h>
#include <libswscale/swscale.h>

typedef struct SvpH264Decoder {
    AVCodecContext *ctx;
    AVPacket *pkt;
    AVFrame *frame;

    struct SwsContext *sws_to_i420;
    struct SwsContext *sws_to_yuyv;

    uint8_t *i420_buf;
    size_t i420_cap;

    uint8_t *rot_buf;
    size_t rot_cap;

    uint8_t *yuyv_buf;
    size_t yuyv_cap;
} SvpH264Decoder;

static int ensure_buf(uint8_t **buf, size_t *cap, size_t needed) {
    if (*cap >= needed) {
        return 0;
    }
    uint8_t *next = (uint8_t *)realloc(*buf, needed);
    if (!next) {
        return -1;
    }
    *buf = next;
    *cap = needed;
    return 0;
}

static void rotate_plane(
    const uint8_t *src,
    int sw,
    int sh,
    uint8_t *dst,
    int rot_q
) {
    if (rot_q == 1) {
        /* 90 deg clockwise: dw = sh, dh = sw */
        int dw = sh;
        for (int y = 0; y < sh; y++) {
            const uint8_t *row = src + (size_t)y * (size_t)sw;
            int dx = dw - 1 - y;
            for (int x = 0; x < sw; x++) {
                dst[(size_t)x * (size_t)dw + (size_t)dx] = row[x];
            }
        }
    } else if (rot_q == 2) {
        /* 180 deg: dw = sw, dh = sh */
        for (int y = 0; y < sh; y++) {
            const uint8_t *row = src + (size_t)y * (size_t)sw;
            uint8_t *drow = dst + (size_t)(sh - 1 - y) * (size_t)sw;
            for (int x = 0; x < sw; x++) {
                drow[sw - 1 - x] = row[x];
            }
        }
    } else if (rot_q == 3) {
        /* 270 deg clockwise (90 deg CCW): dw = sh, dh = sw */
        int dw = sh;
        for (int y = 0; y < sh; y++) {
            const uint8_t *row = src + (size_t)y * (size_t)sw;
            for (int x = 0; x < sw; x++) {
                dst[(size_t)(sw - 1 - x) * (size_t)dw + (size_t)y] = row[x];
            }
        }
    }
}

SvpH264Decoder *svp_h264_create(void) {
    av_log_set_level(AV_LOG_ERROR);

    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_H264);
    if (!codec) {
        return NULL;
    }

    SvpH264Decoder *dec = (SvpH264Decoder *)calloc(1, sizeof(SvpH264Decoder));
    if (!dec) {
        return NULL;
    }

    dec->ctx = avcodec_alloc_context3(codec);
    dec->pkt = av_packet_alloc();
    dec->frame = av_frame_alloc();
    if (!dec->ctx || !dec->pkt || !dec->frame) {
        goto fail;
    }

    dec->ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
    dec->ctx->thread_count = 1;

    if (avcodec_open2(dec->ctx, codec, NULL) < 0) {
        goto fail;
    }
    return dec;

fail:
    if (dec->frame) av_frame_free(&dec->frame);
    if (dec->pkt) av_packet_free(&dec->pkt);
    if (dec->ctx) avcodec_free_context(&dec->ctx);
    free(dec);
    return NULL;
}

void svp_h264_flush(SvpH264Decoder *dec) {
    if (dec && dec->ctx) {
        avcodec_flush_buffers(dec->ctx);
    }
}

void svp_h264_destroy(SvpH264Decoder *dec) {
    if (!dec) return;
    if (dec->sws_to_i420) sws_freeContext(dec->sws_to_i420);
    if (dec->sws_to_yuyv) sws_freeContext(dec->sws_to_yuyv);
    if (dec->frame) av_frame_free(&dec->frame);
    if (dec->pkt) av_packet_free(&dec->pkt);
    if (dec->ctx) avcodec_free_context(&dec->ctx);
    free(dec->i420_buf);
    free(dec->rot_buf);
    free(dec->yuyv_buf);
    free(dec);
}

/*
 * Decode one Annex-B H.264 access unit into tightly packed YUYV422.
 * Returns:
 *   1  -> decoded frame available in out_w / out_h / out_yuyv / out_yuyv_len
 *   0  -> packet consumed, no frame ready yet (e.g. SPS/PPS config)
 *  <0  -> decode or allocation error
 */
int svp_h264_decode(
    SvpH264Decoder *dec,
    const uint8_t *data,
    int len,
    int rotation_quarters,
    uint32_t *out_w,
    uint32_t *out_h,
    const uint8_t **out_yuyv,
    size_t *out_yuyv_len
) {
    if (!dec || !data || len <= 0) {
        return -1;
    }

    av_packet_unref(dec->pkt);
    if (av_new_packet(dec->pkt, len) < 0) {
        return -2;
    }
    memcpy(dec->pkt->data, data, (size_t)len);

    int ret = avcodec_send_packet(dec->ctx, dec->pkt);
    av_packet_unref(dec->pkt);
    if (ret < 0) {
        /* EAGAIN or corrupt pre-IDR frames: recover gracefully */
        if (ret == AVERROR(EAGAIN)) {
            return 0;
        }
        return -3;
    }

    ret = avcodec_receive_frame(dec->ctx, dec->frame);
    if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF) {
        return 0;
    }
    if (ret < 0) {
        return -4;
    }

    int src_w = dec->frame->width & ~1;
    int src_h = dec->frame->height & ~1;
    if (src_w <= 0 || src_h <= 0) {
        return -5;
    }

    int rot_q = rotation_quarters & 3;
    int dst_w = (rot_q == 1 || rot_q == 3) ? src_h : src_w;
    int dst_h = (rot_q == 1 || rot_q == 3) ? src_w : src_h;

    size_t yuyv_bytes = (size_t)dst_w * (size_t)dst_h * 2u;
    if (ensure_buf(&dec->yuyv_buf, &dec->yuyv_cap, yuyv_bytes) < 0) {
        return -6;
    }

    uint8_t *yuyv_planes[4] = { dec->yuyv_buf, NULL, NULL, NULL };
    int yuyv_linesizes[4] = { dst_w * 2, 0, 0, 0 };

    if (rot_q == 0) {
        dec->sws_to_yuyv = sws_getCachedContext(
            dec->sws_to_yuyv,
            src_w, src_h, (enum AVPixelFormat)dec->frame->format,
            dst_w, dst_h, AV_PIX_FMT_YUYV422,
            SWS_FAST_BILINEAR, NULL, NULL, NULL
        );
        if (!dec->sws_to_yuyv) {
            return -7;
        }
        sws_scale(
            dec->sws_to_yuyv,
            (const uint8_t * const *)dec->frame->data,
            dec->frame->linesize,
            0, src_h,
            yuyv_planes,
            yuyv_linesizes
        );
    } else {
        /* 1. Convert decoded frame to tightly-packed YUV420P */
        size_t y_size = (size_t)src_w * (size_t)src_h;
        size_t uv_size = (size_t)(src_w / 2) * (size_t)(src_h / 2);
        size_t i420_bytes = y_size + 2u * uv_size;

        if (ensure_buf(&dec->i420_buf, &dec->i420_cap, i420_bytes) < 0 ||
            ensure_buf(&dec->rot_buf, &dec->rot_cap, i420_bytes) < 0) {
            return -6;
        }

        uint8_t *i420_planes[4] = {
            dec->i420_buf,
            dec->i420_buf + y_size,
            dec->i420_buf + y_size + uv_size,
            NULL
        };
        int i420_linesizes[4] = { src_w, src_w / 2, src_w / 2, 0 };

        dec->sws_to_i420 = sws_getCachedContext(
            dec->sws_to_i420,
            src_w, src_h, (enum AVPixelFormat)dec->frame->format,
            src_w, src_h, AV_PIX_FMT_YUV420P,
            SWS_FAST_BILINEAR, NULL, NULL, NULL
        );
        if (!dec->sws_to_i420) {
            return -7;
        }
        sws_scale(
            dec->sws_to_i420,
            (const uint8_t * const *)dec->frame->data,
            dec->frame->linesize,
            0, src_h,
            i420_planes,
            i420_linesizes
        );

        /* 2. Rotate Y, U, V planes cleanly */
        uint8_t *rot_planes[4] = {
            dec->rot_buf,
            dec->rot_buf + y_size,
            dec->rot_buf + y_size + uv_size,
            NULL
        };
        int rot_linesizes[4] = { dst_w, dst_w / 2, dst_w / 2, 0 };

        rotate_plane(i420_planes[0], src_w,     src_h,     rot_planes[0], rot_q);
        rotate_plane(i420_planes[1], src_w / 2, src_h / 2, rot_planes[1], rot_q);
        rotate_plane(i420_planes[2], src_w / 2, src_h / 2, rot_planes[2], rot_q);

        /* 3. Convert rotated YUV420P -> YUYV422 */
        dec->sws_to_yuyv = sws_getCachedContext(
            dec->sws_to_yuyv,
            dst_w, dst_h, AV_PIX_FMT_YUV420P,
            dst_w, dst_h, AV_PIX_FMT_YUYV422,
            SWS_FAST_BILINEAR, NULL, NULL, NULL
        );
        if (!dec->sws_to_yuyv) {
            return -8;
        }
        sws_scale(
            dec->sws_to_yuyv,
            (const uint8_t * const *)rot_planes,
            rot_linesizes,
            0, dst_h,
            yuyv_planes,
            yuyv_linesizes
        );
    }

    *out_w = (uint32_t)dst_w;
    *out_h = (uint32_t)dst_h;
    *out_yuyv = dec->yuyv_buf;
    *out_yuyv_len = yuyv_bytes;
    return 1;
}
