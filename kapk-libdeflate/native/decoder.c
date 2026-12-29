/* kapk's private, interruptible raw DEFLATE adapter for libdeflate 1.27.
 * The matching patch only changes the decoder. See LICENSE-libdeflate. */
#include "decoder.h"
#ifdef KAPK_STATIC
#include "kapk_license.h"
#endif
#include <stddef.h>

#define KAPK_EMBEDDED
#define KAPK_STEP 32768

struct kapk_progress {
    kapk_cancelled cancelled;
    void *context;
    const unsigned char *input, *output;
    unsigned blocks;
};

/* A first partial slice and a second full one together consume at most
 * 64 KiB, apart from the bounded lookahead of one symbol or block header. */
static inline int kapk_due(const struct kapk_progress *p,
                           const unsigned char *input, const unsigned char *output) {
    return input - p->input >= KAPK_STEP || output - p->output >= KAPK_STEP;
}

static int kapk_poll(struct kapk_progress *p,
                     const unsigned char *input, const unsigned char *output) {
    p->input = input;
    p->output = output;
    p->blocks = 0;
    return p->cancelled(p->context);
}

/* Keep upstream CPU dispatch but never export/interpose public libdeflate symbols. */
#define libdeflate_init_x86_cpu_features kapk_init_x86_cpu_features
#define libdeflate_x86_cpu_features kapk_x86_cpu_features
#if defined(__i386__) || defined(__x86_64__)
#include "lib/x86/cpu_features.c"
#endif
#include "lib/deflate_decompress.c"

_Static_assert(sizeof(struct libdeflate_decompressor) <= 32768, "decoder exceeds stack allowance");

int kapk_inflate_v1(const signed char *input, int count, signed char *output,
                    int length, kapk_cancelled cancelled, void *context) {
    if (!input || !output || !cancelled || count <= 0 || count > (8 << 20) ||
        length <= 0 || length > (32 << 20) || input == output || cancelled(context))
        return ~0;

    struct libdeflate_decompressor decoder = {0};
    decoder.progress = (struct kapk_progress){
        cancelled, context, (const u8 *)input, (const u8 *)output, 0
    };
    size_t written = 0;
    enum libdeflate_result status = decompress_impl(&decoder, input, count, output,
                                                   length, NULL, &written);
    /* Like Inflater, stop at BFINAL. The ZIP layer checks exact length and CRC.
     * Never store the overflow probe in the unused tail of a borrowed array. */
    if (status == LIBDEFLATE_INSUFFICIENT_SPACE)
        return ~(length + 1);
    return status == LIBDEFLATE_SUCCESS ? (int)written : ~(int)written;
}
