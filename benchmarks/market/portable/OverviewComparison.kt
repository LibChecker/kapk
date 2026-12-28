package io.github.libchecker.kapk

import kotlin.time.TimeSource

internal suspend fun assess(key: String, open: suspend () -> ApkArchive) {
    val samples = 21
    val warmups = 4
    suspend fun run(variant: Int): ApkOverview = open().use { apk ->
        if (variant == 0) ApkOverview(
            apk.readManifest().getOrThrow(), apk.entries().getOrThrow().size,
            apk.dexFiles().getOrThrow(), apk.nativeLibraries().getOrThrow(),
            apk.signingInfo().getOrThrow(), apk.resources.locales().getOrThrow(),
            apk.applicationLabel().getOrThrow(),
        ) else apk.overview().getOrThrow()
    }
    val expected = run(0)
    check(expected == run(1))
    println("PROBE verify $key count=${expected.entryCount} dex=${expected.dexFiles.size} " +
        "so=${expected.nativeLibraries.size} package=${expected.identity.packageName}")
    val times = Array(2) { LongArray(samples) }
    repeat(samples + warmups) { round ->
        for (offset in 0..1) {
            val index = (round + offset) % 2
            val start = TimeSource.Monotonic.markNow()
            val result = run(index)
            val elapsed = start.elapsedNow().inWholeNanoseconds
            check(result == expected)
            if (round >= warmups) times[index][round - warmups] = elapsed
        }
    }
    val wins = times[0].indices.count { times[0][it] > times[1][it] }
    for (i in 0..1) {
        val t = times[i].sorted()
        println("PROBE times $key $i warm=$warmups n=$samples p50ns=${t[10]} p95ns=${t[19]} wins=$wins")
    }
    println("PROBE done $key")
}
