package com.openminis.app.codemode

/**
 * Schema model for code-mode modules.
 *
 * One [ModuleSchema] is the single source of truth for a module: the JS shim
 * the sandbox loads and the TypeScript declarations shown to the model are
 * both generated from it (see [ModuleGenerators]), so they cannot drift.
 */

enum class ParamType(val tsType: String) {
    STRING("string"),
    NUMBER("number"),
    BOOLEAN("boolean"),
    OBJECT("Record<string, unknown>"),
    ARRAY("unknown[]"),
    ANY("unknown"),
}

/** Whether a method only reads state or can change it. Writes are approval-gated host-side. */
enum class Access { READ, WRITE }

data class ModuleParam(
    val name: String,
    val type: ParamType,
    val required: Boolean = true,
    val description: String = "",
) {
    init {
        require(IDENTIFIER.matches(name)) { "invalid param name: '$name'" }
    }
}

data class ModuleMethod(
    val name: String,
    val description: String,
    val params: List<ModuleParam> = emptyList(),
    val returns: ParamType = ParamType.ANY,
    val returnDescription: String = "",
    val access: Access = Access.READ,
) {
    init {
        require(IDENTIFIER.matches(name)) { "invalid method name: '$name'" }
        require(params.distinctBy { it.name }.size == params.size) {
            "duplicate param name in method '$name'"
        }
        // Required params after optional ones make the generated TS awkward and
        // usually mean the schema is wrong; reject instead of generating junk.
        val firstOptional = params.indexOfFirst { !it.required }
        require(firstOptional == -1 || params.drop(firstOptional).none { it.required }) {
            "required param after optional param in method '$name'"
        }
    }
}

data class ModuleSchema(
    /** Bare specifier agent code imports, e.g. `minis:vm`. Validated by [Specifiers]. */
    val specifier: String,
    val description: String,
    val methods: List<ModuleMethod>,
) {
    init {
        Specifiers.validate(specifier)
        require(methods.isNotEmpty()) { "module '$specifier' declares no methods" }
        require(methods.distinctBy { it.name }.size == methods.size) {
            "duplicate method name in module '$specifier'"
        }
    }

    fun method(name: String): ModuleMethod? = methods.firstOrNull { it.name == name }
}

internal val IDENTIFIER = Regex("[A-Za-z_$][A-Za-z0-9_$]*")
