package io.github.libchecker.kapk

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Cache only decoded projections. A broader result replaces the subsets it covers. */
internal class ManifestCache(private val limit: Int) {
    private val lock = Mutex()
    private val recent = mutableListOf<ParseResult.Complete<ApkManifest>>()

    suspend fun read(
        query: ManifestQuery,
        decode: suspend () -> ParseResult<ApkManifest>,
    ): ParseResult<ApkManifest> {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (limit == 0) return decode()
        return lock.withLock {
            context.ensureActive()
            val index = recent.indexOfLast { it.value.query.covers(query) }
            if (index >= 0) {
                val hit = recent[index]
                if (index != recent.lastIndex) {
                    recent.removeAt(index)
                    recent.add(hit)
                }
                if (hit.value.query == query) return@withLock hit
                return@withLock ParseResult.Complete(hit.value.project(query))
            }
            val result = decode()
            context.ensureActive()
            if (result is ParseResult.Complete) {
                recent.removeAll { query.covers(it.value.query) }
                if (recent.size == limit) recent.removeAt(0)
                recent.add(result)
            }
            result
        }
    }

    fun clear() = recent.clear()
}

private suspend fun ApkManifest.project(request: ManifestQuery): ApkManifest {
    val context = currentCoroutineContext()
    val selected = components?.takeIf { request.components }?.let { all ->
        if (query.metadata == request.metadata && query.intentFilters == request.intentFilters &&
            query.properties == request.properties
        ) all else buildList(all.size) {
            for (component in all) {
                context.ensureActive()
                add(component.copy(
                    metadata = component.metadata.takeIf { request.metadata },
                    intentFilters = component.intentFilters.takeIf { request.intentFilters },
                    properties = component.properties.takeIf { request.properties },
                ))
            }
        }
    }
    return copy(
        query = request,
        sdk = sdk.takeIf { request.sdk },
        application = application.takeIf { request.application },
        permissions = permissions.takeIf { request.permissions },
        features = features.takeIf { request.features },
        components = selected,
        applicationMetadata = applicationMetadata.takeIf { request.metadata },
        rootAttributes = rootAttributes.takeIf { request.rootAttributes },
        overlay = overlay.takeIf { request.overlay },
        staticLibraries = staticLibraries.takeIf { request.staticLibraries },
        applicationProperties = applicationProperties.takeIf { request.properties },
    )
}
