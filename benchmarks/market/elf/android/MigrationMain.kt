package io.github.libchecker.kapk

import android.os.Debug
import java.io.File

object MigrationMain {
    @JvmStatic fun main(args: Array<String>) {
        for (path in args.drop(1)) {
            migration(File(path), File(args.first()), { Debug.getRuntimeStat("art.gc.bytes-allocated").toLong() }, { Debug.threadCpuTimeNanos() })
            println(File("/proc/self/status").readLines().single { it.startsWith("VmHWM:") })
        }
    }
}
