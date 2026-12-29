#ifndef KAPK_DECODER_H
#define KAPK_DECODER_H

typedef int (*kapk_cancelled)(void *context);

/* Nonnegative output length, or bitwise complement of logical output on failure.
 * Both buffers and the synchronous cancellation callback are borrowed. */
int kapk_inflate_v1(const signed char *input, int count, signed char *output,
                    int length, kapk_cancelled cancelled, void *context);

#endif
