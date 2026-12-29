/* Independent raw-stream oracle for the patched decoder. Run with ASan + UBSan. */
#include "decoder.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <zlib.h>

struct probe { int calls, stop; };

static int cancel(void *opaque) {
    struct probe *probe = opaque;
    return ++probe->calls == probe->stop;
}

static void check(const signed char *plain, int size, int level, int strategy) {
    z_stream s = {0};
    assert(deflateInit2(&s, level, Z_DEFLATED, -15, 8, strategy) == Z_OK);
    int capacity = (int)deflateBound(&s, size);
    signed char *packed = malloc(capacity);
    signed char *out = malloc(size + 1);
    assert(packed && out);
    s.next_in = (Bytef *)plain;
    s.avail_in = size;
    s.next_out = (Bytef *)packed;
    s.avail_out = capacity;
    assert(deflate(&s, Z_FINISH) == Z_STREAM_END);
    int n = (int)s.total_out;
    assert(deflateEnd(&s) == Z_OK);

    struct probe probe = {0};
    out[size] = 0x55;
    assert(kapk_inflate_v1(packed, n, out, size, cancel, &probe) == size);
    assert(!memcmp(out, plain, size) && out[size] == 0x55);
    assert(kapk_inflate_v1(packed, n - 1, out, size, cancel, &probe) < 0);
    if (size > 1) {
        out[size - 1] = 0x55;
        assert(kapk_inflate_v1(packed, n, out, size - 1, cancel, &probe) == ~size);
        assert(out[size - 1] == 0x55);
    }
    if (size >= 131072) {
        probe = (struct probe){0, 3};
        int result = kapk_inflate_v1(packed, n, out, size, cancel, &probe);
        assert(result < 0 && ~result > 0 && ~result < size && probe.calls == 3);
    }
    free(packed);
    free(out);
}

int main(void) {
    const int sizes[] = {1, 2, 16, 255, 309, 1024, 32767, 32768, 32769,
                         65535, 65536, 65537, 131072, 1048576, 4194305};
    unsigned rng = 17;
    for (size_t i = 0; i < sizeof(sizes)/sizeof(*sizes); i++) {
        int n = sizes[i];
        signed char *data = malloc(n);
        assert(data);
        memset(data, 'A', n);
        check(data, n, 9, Z_DEFAULT_STRATEGY);
        for (int j = 0; j < n; j++) {
            rng = 1664525u * rng + 1013904223u;
            data[j] = rng >> 24;
        }
        check(data, n, 0, Z_DEFAULT_STRATEGY);
        check(data, n, 6, Z_DEFAULT_STRATEGY);
        for (int j = 0; j < n; j++) data[j] &= 7;
        check(data, n, 1, Z_FIXED);
        check(data, n, 6, Z_DEFAULT_STRATEGY);
        free(data);
    }
    signed char empty[5 * 512] = {0}, out[10];
    for (size_t i = 0; i < sizeof(empty); i += 5)
        empty[i + 3] = empty[i + 4] = -1;
    empty[sizeof(empty) - 5] = 1;
    struct probe p = {0, 2};
    assert(kapk_inflate_v1(empty, sizeof(empty), out, 10, cancel, &p) == ~0);
    assert(p.calls == 2);
    assert(kapk_inflate_v1(empty, sizeof(empty), out, 10, cancel, &p) == 0);
    /* Fixed tree, one literal followed by reserved length code 286. */
    signed char reserved[512] = {0x73, 0x1c, 3, 0};
    signed char large[65536];
    assert(kapk_inflate_v1(reserved, 4, large, sizeof(large), cancel, &p) == ~1);
    assert(kapk_inflate_v1(reserved, sizeof(reserved), large, sizeof(large), cancel, &p) == ~1);
    puts("75 zlib round trips with truncation, size, guards and cancellation checks passed");
}
