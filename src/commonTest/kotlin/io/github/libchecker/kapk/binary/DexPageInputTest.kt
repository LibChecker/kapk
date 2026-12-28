package io.github.libchecker.kapk.binary

import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.ReadSession
import io.github.libchecker.kapk.io.withFixture
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DexPageInputTest {
    @Test
    fun cachesOnlyClippedViewsAndPreservesTinyReadLimits() = runTest {
        val data = ByteArray(64) { it.toByte() }
        withFixture(data) { source ->
            ReadSession(source, ReadBudget(16, 0), pageSize = 8).use { session ->
                session.root.window(0, 16)
                val input = DexPageInput(session.root.slice(3, 8))
                val first = input.read(0, 3)
                assertContentEquals(byteArrayOf(3, 4, 5), first.readBytes(3))
                assertContentEquals(byteArrayOf(7, 8, 9, 10), input.read(4, 4).readBytes(4))
                assertEquals(4, input.read(1, 1).readU8())
                assertFailsWith<IllegalArgumentException> { input.read(-1, 1) }
                assertFailsWith<IllegalArgumentException> { input.read(7, 2) }
                assertFailsWith<IllegalArgumentException> { first.windowAt(2, 2) }
                assertEquals(0L, session.budget.inputLeft)
            }
            ReadSession(source, ReadBudget(2, 0), pageSize = 8).use { session ->
                val input = DexPageInput(session.root)
                assertEquals(0x0403, input.read(3, 2).readU16Le())
                assertEquals(4, input.read(4, 1).readU8())
            }
        }
    }
}
