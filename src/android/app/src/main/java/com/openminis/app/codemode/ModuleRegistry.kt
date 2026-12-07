package com.openminis.app.codemode

/**
 * Specifier validation and the host-side module registry.
 *
 * Agent code may import bare `minis:` specifiers only:
 * `minis:vm`, `minis:device`, `minis:connectors/<name>`, `minis:mcp/<server>`.
 * Relative paths, URLs, `node:` imports and anything else are rejected here,
 * before the sandbox ever sees them. If it is not in the registry, it does
 * not exist.
 */
object Specifiers {

    private val NAME = Regex("[a-z0-9][a-z0-9_-]*")
    private val ALLOWED = Regex("minis:(vm|device|connectors/[a-z0-9][a-z0-9_-]*|mcp/[a-z0-9][a-z0-9_-]*)")

    /** Returns [specifier] unchanged if valid; throws [IllegalArgumentException] otherwise. */
    fun validate(specifier: String): String {
        when {
            specifier.isEmpty() ->
                throw IllegalArgumentException("empty module specifier")
            specifier.contains("..") ->
                throw IllegalArgumentException("module specifier must not contain '..': '$specifier'")
            specifier.contains('\\') ->
                throw IllegalArgumentException("module specifier must not contain backslashes: '$specifier'")
            specifier.contains("://") || specifier.startsWith("//") ->
                throw IllegalArgumentException("URL imports are not allowed in code mode: '$specifier'")
            specifier.startsWith("./") || specifier.startsWith("../") || specifier.startsWith("/") ->
                throw IllegalArgumentException("relative/absolute imports are not allowed in code mode: '$specifier'")
            specifier.startsWith("node:") ->
                throw IllegalArgumentException("node: imports are not allowed in code mode: '$specifier'")
            !specifier.startsWith("minis:") ->
                throw IllegalArgumentException(
                    "only minis: specifiers can be imported in code mode: '$specifier'"
                )
            !ALLOWED.matches(specifier) ->
                throw IllegalArgumentException(
                    "invalid minis: specifier: '$specifier' " +
                        "(expected minis:vm, minis:device, minis:connectors/<name> or minis:mcp/<server>, " +
                        "names are lowercase letters, digits, '-' and '_')"
                )
        }
        return specifier
    }

    fun isValid(specifier: String): Boolean = runCatching { validate(specifier) }.isSuccess

    /** True for a well-formed connector/MCP name segment. */
    fun isValidName(name: String): Boolean = NAME.matches(name)
}

class ModuleRegistry {
    private val modules = LinkedHashMap<String, ModuleSchema>()

    fun register(schema: ModuleSchema): ModuleRegistry {
        Specifiers.validate(schema.specifier)
        require(schema.specifier !in modules) { "module already registered: '${schema.specifier}'" }
        modules[schema.specifier] = schema
        return this
    }

    /** Resolves a specifier to its schema, or throws with the registered set named. */
    fun resolve(specifier: String): ModuleSchema {
        Specifiers.validate(specifier)
        return modules[specifier]
            ?: throw IllegalArgumentException(
                "unknown code-mode module: '$specifier' (registered: ${modules.keys.joinToString(", ")})"
            )
    }

    fun specifiers(): List<String> = modules.keys.toList()

    fun all(): List<ModuleSchema> = modules.values.toList()
}
