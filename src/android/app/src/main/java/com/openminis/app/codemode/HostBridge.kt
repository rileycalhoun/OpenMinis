package com.openminis.app.codemode

/**
 * The one host bridge every generated shim forwards to.
 *
 * Args and results cross as JSON strings so the bridge does not depend on a
 * particular JSON library or on QuickJS value types. Credentials never enter
 * the sandbox: implementations attach them host-side, after the approval
 * gate in [GatedHostBridge] has run.
 */
interface CodeModeHostBridge {
    suspend fun dispatch(specifier: String, method: String, argsJson: String): String
}

/** Host-side approval hook for WRITE methods. Return true to allow the call. */
fun interface ApprovalGate {
    suspend fun approve(schema: ModuleSchema, method: ModuleMethod, argsJson: String): Boolean
}

class CodeModeApprovalDenied(specifier: String, method: String) :
    Exception("user did not approve write call $specifier.$method")

/**
 * Validates every call against the registry and gates writes behind
 * [ApprovalGate] before delegating. Unknown modules/methods are rejected
 * here even if generated code somehow asks for them.
 */
class GatedHostBridge(
    private val registry: ModuleRegistry,
    private val delegate: CodeModeHostBridge,
    private val gate: ApprovalGate,
) : CodeModeHostBridge {

    override suspend fun dispatch(specifier: String, method: String, argsJson: String): String {
        val schema = registry.resolve(specifier)
        val moduleMethod = schema.method(method)
            ?: throw IllegalArgumentException("unknown method '$method' on module '$specifier'")
        if (moduleMethod.access == Access.WRITE && !gate.approve(schema, moduleMethod, argsJson)) {
            throw CodeModeApprovalDenied(specifier, method)
        }
        return delegate.dispatch(specifier, method, argsJson)
    }
}

/** In-memory bridge for tests and for stubbing modules before real dispatch lands. */
class FakeHostBridge(
    private val handler: suspend (specifier: String, method: String, argsJson: String) -> String =
        { _, _, _ -> "{}" },
) : CodeModeHostBridge {

    data class Call(val specifier: String, val method: String, val argsJson: String)

    val calls = mutableListOf<Call>()

    override suspend fun dispatch(specifier: String, method: String, argsJson: String): String {
        calls += Call(specifier, method, argsJson)
        return handler(specifier, method, argsJson)
    }
}
