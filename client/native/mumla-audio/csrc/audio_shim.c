#include <stdlib.h>
#include <string.h>

#include <opus.h>
#include <speex/speex.h>
#include <speex/speex_bits.h>
#include <speex/speex_jitter.h>
#include <speex/speex_preprocess.h>
#include <speex/speex_resampler.h>

int mumla_opus_encoder_ctl_set_int(OpusEncoder *st, int request, opus_int32 value) {
    if (st == NULL) {
        return OPUS_BAD_ARG;
    }
    return opus_encoder_ctl(st, request, value);
}

int mumla_opus_encoder_ctl_get_int(OpusEncoder *st, int request, opus_int32 *out) {
    if (st == NULL || out == NULL) {
        return OPUS_BAD_ARG;
    }
    return opus_encoder_ctl(st, request, out);
}

void mumla_jitter_buffer_put(
    JitterBuffer *jb,
    const char *data,
    spx_uint32_t len,
    spx_uint32_t timestamp,
    spx_uint32_t span,
    spx_uint16_t seq,
    spx_uint32_t user_data
) {
    JitterBufferPacket pkt;
    if (jb == NULL || data == NULL || len == 0) {
        return;
    }
    pkt.data = (char *)data;
    pkt.len = len;
    pkt.timestamp = timestamp;
    pkt.span = span;
    pkt.sequence = seq;
    pkt.user_data = user_data;
    jitter_buffer_put(jb, &pkt);
}

int mumla_jitter_buffer_get(
    JitterBuffer *jb,
    char *out_data,
    spx_uint32_t max_len,
    spx_int32_t frame_size,
    spx_uint32_t *out_len,
    spx_uint32_t *out_user_data
) {
    JitterBufferPacket pkt;
    int rc;
    if (jb == NULL || out_data == NULL || out_len == NULL || out_user_data == NULL) {
        return JITTER_BUFFER_BAD_ARGUMENT;
    }
    memset(&pkt, 0, sizeof(pkt));
    pkt.data = out_data;
    pkt.len = max_len;
    rc = jitter_buffer_get(jb, &pkt, frame_size, NULL);
    *out_len = pkt.len;
    *out_user_data = pkt.user_data;
    return rc;
}

int mumla_jitter_buffer_update_delay(JitterBuffer *jb) {
    if (jb == NULL) {
        return JITTER_BUFFER_BAD_ARGUMENT;
    }
    return jitter_buffer_update_delay(jb, NULL, NULL);
}

int mumla_jitter_buffer_ctl_set_int(JitterBuffer *jb, int request, spx_int32_t value) {
    if (jb == NULL) {
        return JITTER_BUFFER_BAD_ARGUMENT;
    }
    return jitter_buffer_ctl(jb, request, &value);
}

int mumla_jitter_buffer_ctl_get_int(JitterBuffer *jb, int request, spx_int32_t *out) {
    if (jb == NULL || out == NULL) {
        return JITTER_BUFFER_BAD_ARGUMENT;
    }
    return jitter_buffer_ctl(jb, request, out);
}

int mumla_speex_preprocess_ctl_set_int(SpeexPreprocessState *st, int request, spx_int32_t value) {
    if (st == NULL) {
        return -1;
    }
    return speex_preprocess_ctl(st, request, &value);
}

int mumla_speex_resampler_process_int(
    SpeexResamplerState *st,
    spx_uint32_t channel_index,
    const spx_int16_t *in,
    spx_uint32_t in_len,
    spx_int16_t *out,
    spx_uint32_t out_len
) {
    spx_uint32_t in_samples = in_len;
    spx_uint32_t out_samples = out_len;
    if (st == NULL || in == NULL || out == NULL) {
        return RESAMPLER_ERR_INVALID_ARG;
    }
    return speex_resampler_process_int(st, channel_index, in, &in_samples, out, &out_samples);
}

typedef struct {
    void *dec;
    SpeexBits bits;
} MumlaSpeexDecoder;

MumlaSpeexDecoder *mumla_speex_decoder_create(void) {
    spx_int32_t enh = 1;
    MumlaSpeexDecoder *s = (MumlaSpeexDecoder *)calloc(1, sizeof(MumlaSpeexDecoder));
    if (s == NULL) {
        return NULL;
    }
    speex_bits_init(&s->bits);
    s->dec = speex_decoder_init(speex_lib_get_mode(SPEEX_MODEID_UWB));
    if (s->dec == NULL) {
        speex_bits_destroy(&s->bits);
        free(s);
        return NULL;
    }
    speex_decoder_ctl(s->dec, SPEEX_SET_ENH, &enh);
    return s;
}

int mumla_speex_decoder_decode_float(
    MumlaSpeexDecoder *s,
    const char *data,
    int len,
    float *out,
    int frame_size
) {
    int rc;
    int i;
    if (s == NULL || s->dec == NULL || out == NULL || frame_size <= 0) {
        return -1;
    }
    if (data != NULL && len > 0) {
        speex_bits_read_from(&s->bits, (char *)data, len);
        rc = speex_decode(s->dec, &s->bits, out);
    } else {
        rc = speex_decode(s->dec, NULL, out);
    }
    if (rc < 0) {
        return -1;
    }
    for (i = 0; i < frame_size; i++) {
        out[i] *= (1.0f / 32767.0f);
    }
    return frame_size;
}

int mumla_speex_decoder_decode_short(
    MumlaSpeexDecoder *s,
    const char *data,
    int len,
    spx_int16_t *out,
    int frame_size
) {
    int rc;
    if (s == NULL || s->dec == NULL || out == NULL || frame_size <= 0) {
        return -1;
    }
    if (data != NULL && len > 0) {
        speex_bits_read_from(&s->bits, (char *)data, len);
        rc = speex_decode_int(s->dec, &s->bits, out);
    } else {
        rc = speex_decode_int(s->dec, NULL, out);
    }
    if (rc < 0) {
        return -1;
    }
    return frame_size;
}

void mumla_speex_decoder_destroy(MumlaSpeexDecoder *s) {
    if (s == NULL) {
        return;
    }
    if (s->dec != NULL) {
        speex_decoder_destroy(s->dec);
        s->dec = NULL;
    }
    speex_bits_destroy(&s->bits);
    free(s);
}
