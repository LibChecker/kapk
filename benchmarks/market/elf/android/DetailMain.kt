package io.github.libchecker.kapk

import android.os.Debug
import java.io.File

object DetailMain {
    @JvmStatic fun main(args: Array<String>) {
        runDetail(File(args[0]), args.getOrNull(1) == "profile",
            { Debug.getRuntimeStat("art.gc.bytes-allocated").toLong() }, { Debug.threadCpuTimeNanos() })
    }
}
