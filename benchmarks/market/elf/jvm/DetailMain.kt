package io.github.libchecker.kapk

import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory

object DetailMain {
    @JvmStatic fun main(args: Array<String>) {
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        runDetail(File(args[0]), args.getOrNull(1) == "profile",
            { bean.currentThreadAllocatedBytes }, { bean.currentThreadCpuTime })
    }
}
