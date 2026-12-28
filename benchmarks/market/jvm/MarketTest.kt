package io.github.libchecker.kapk

import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test

class MarketTest {
    @Test fun measure() {
        val dir = File(System.getProperty("kapk.marketInputs"))
        val files = requireNotNull(dir.listFiles()).filter { it.extension == "apk" }.sortedBy { it.name }
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        check(bean.isThreadAllocatedMemorySupported)
        bean.isThreadAllocatedMemoryEnabled = true
        val mode = System.getProperty("kapk.marketBenchmark")
        runMarket(mode, files, parallel = { query -> scanDexParallel(query).getOrThrow() }) {
            if (mode == "dex") bean.getThreadAllocatedBytes(bean.allThreadIds).sumOf { it.coerceAtLeast(0L) }
            else bean.currentThreadAllocatedBytes
        }
    }
}
