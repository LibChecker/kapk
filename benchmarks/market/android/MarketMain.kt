package io.github.libchecker.kapk

import android.os.Debug
import java.io.File
import kotlin.system.exitProcess

/** Run this entry point with app_process to read the shell's existing files directly. */
object MarketMain {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size >= 2) { "Expected a mode followed by APK paths" }
        try {
            runMarket(args.first(), args.drop(1).map(::File)) {
                Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
            }
        } catch (failure: Exception) {
            failure.printStackTrace()
            exitProcess(1)
        }
    }
}
