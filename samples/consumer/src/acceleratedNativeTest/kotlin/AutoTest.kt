package dev.kapk.sample

import io.github.libchecker.kapk.spi.InternalDecoderApi
import io.github.libchecker.kapk.spi.hasNativeDecoderV1
import kotlin.test.Test
import kotlin.test.assertTrue

/** Intentionally never reference a declaration from the optional module. */
class AutoTest {
    @OptIn(InternalDecoderApi::class)
    @Test fun linkedDecoderRegistersItself() {
        assertTrue(hasNativeDecoderV1())
    }
}
