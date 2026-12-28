package io.github.libchecker.kapk

private val primitives = mapOf(
    "boolean" to "Z", "byte" to "B", "char" to "C", "short" to "S", "int" to "I",
    "float" to "F", "long" to "J", "double" to "D", "void" to "V",
)

/** Accepts a Java binary name, a primitive name or an existing DEX type descriptor. */
fun Dex.descriptor(type: String): String {
    val raw = type.startsWith('[')
    var dimensions = 0
    var end = type.length
    if (raw) {
        while (dimensions < end && type[dimensions] == '[') dimensions++
    } else {
        while (end >= 2 && type[end - 2] == '[' && type[end - 1] == ']') {
            dimensions++
            end -= 2
        }
    }
    require(dimensions <= 255) { "Too many array dimensions" }
    val name = type.substring(if (raw) dimensions else 0, end)
    val descriptor = when {
        name in primitives.values -> name
        !raw && name in primitives -> primitives.getValue(name)
        name.startsWith('L') && name.endsWith(';') -> {
            require('.' !in name)
            name
        }
        else -> {
            require(!raw && '/' !in name) { "Expected a Java name or DEX descriptor" }
            "L" + name.replace('.', '/') + ";"
        }
    }
    if (descriptor.startsWith('L')) {
        val path = descriptor.substring(1, descriptor.lastIndex)
        require(path.isNotBlank() && !path.startsWith('/') && !path.endsWith('/') && "//" !in path &&
            path.none { it == ';' || it == '[' || it == ']' || it.isWhitespace() }
        ) { "Invalid class name" }
    }
    require(dimensions == 0 || descriptor != "V") { "An array cannot contain void" }
    return if (dimensions == 0) descriptor else "[".repeat(dimensions) + descriptor
}

internal fun classDescriptor(name: String): String = Dex.descriptor(name).also {
    require(it.startsWith('L')) { "Expected a class type" }
}

internal fun descriptorPrefix(prefix: String): String {
    require(prefix.isNotBlank() && prefix.none { it.isWhitespace() || it == '[' || it == ']' })
    if (prefix.endsWith(';')) return classDescriptor(prefix)
    require(';' !in prefix)
    if (prefix.startsWith('L') && '/' in prefix) {
        require('.' !in prefix && "//" !in prefix && !prefix.startsWith("L/"))
        return prefix
    }
    require('/' !in prefix && ".." !in prefix && !prefix.startsWith('.'))
    return "L" + prefix.replace('.', '/')
}

internal fun DexMethodPattern.descriptors(): DexMethodPattern {
    require(name.isNotBlank())
    return copy(
        owner = classDescriptor(owner),
        parameters = parameters?.map { parameter ->
            Dex.descriptor(parameter).also { require(it != "V") { "A parameter cannot be void" } }
        },
        returnType = returnType?.let { Dex.descriptor(it) },
    )
}
