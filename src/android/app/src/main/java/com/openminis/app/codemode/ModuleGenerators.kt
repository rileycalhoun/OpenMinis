package com.openminis.app.codemode

/**
 * Generates the JS shim and the TypeScript declarations for a module from the
 * same [ModuleSchema]. The shim is what the QuickJS module loader returns for
 * the specifier; the declarations are what the model is shown. Generating
 * both from one schema is what keeps them from drifting.
 *
 * The shim contains no credentials and no logic beyond forwarding to the one
 * host bridge global, `__minisHost.call(specifier, method, args)`, which the
 * host injects and which returns a Promise. The host attaches credentials and
 * applies the write-approval gate on its side of that call.
 */
object ModuleGenerators {

    fun jsShim(schema: ModuleSchema): String {
        val sb = StringBuilder()
        sb.append("// Generated from the ${schema.specifier} module schema. Do not edit.\n")
        for (method in schema.methods) {
            sb.append(
                "export const ${method.name} = (args) => " +
                    "__minisHost.call(${jsString(schema.specifier)}, ${jsString(method.name)}, args ?? {});\n"
            )
        }
        sb.append("export default { ${schema.methods.joinToString(", ") { it.name }} };\n")
        return sb.toString()
    }

    fun tsDeclarations(schema: ModuleSchema): String {
        val sb = StringBuilder()
        sb.append("// Generated from the ${schema.specifier} module schema. Do not edit.\n")
        sb.append("declare module '${schema.specifier}' {\n")
        if (schema.description.isNotBlank()) {
            sb.append("  /** ${schema.description} */\n")
        }
        for (method in schema.methods) {
            val argsName = method.name.replaceFirstChar { it.uppercase() } + "Args"
            if (method.params.isNotEmpty()) {
                sb.append("  export interface $argsName {\n")
                for (param in method.params) {
                    if (param.description.isNotBlank()) {
                        sb.append("    /** ${param.description} */\n")
                    }
                    val optional = if (param.required) "" else "?"
                    sb.append("    ${param.name}$optional: ${param.type.tsType};\n")
                }
                sb.append("  }\n")
            }
            val doc = buildString {
                append(method.description)
                if (method.access == Access.WRITE) append(" (write; may require user approval)")
                if (method.returnDescription.isNotBlank()) append(" Returns ${method.returnDescription}.")
            }
            sb.append("  /** $doc */\n")
            val args = if (method.params.isEmpty()) "" else "args: $argsName"
            sb.append("  export function ${method.name}($args): Promise<${method.returns.tsType}>;\n")
        }
        sb.append("}\n")
        return sb.toString()
    }

    private fun jsString(value: String): String =
        "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"
}
