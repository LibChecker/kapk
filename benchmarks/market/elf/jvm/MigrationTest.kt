package io.github.libchecker.kapk

import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test

class MigrationTest {
    @Test fun compare() {
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val files = File(System.getProperty("kapk.marketInputs")).listFiles()!!
        files.filter { it.extension == "apk" }.sorted().forEach {
            migration(it, File(it.parentFile.parentFile, "xml"), { bean.currentThreadAllocatedBytes }, { bean.currentThreadCpuTime })
        }
    }
}
