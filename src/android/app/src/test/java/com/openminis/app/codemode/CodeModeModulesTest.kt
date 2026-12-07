package com.openminis.app.codemode

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CodeModeModulesTest {

    // --- Specifier validation ---

    @Test
    fun `valid specifiers pass`() {
        for (spec in listOf("minis:vm", "minis:device", "minis:connectors/gmail", "minis:mcp/github-2")) {
            assertEquals(spec, Specifiers.validate(spec))
            assertTrue(Specifiers.isValid(spec))
        }
    }

    @Test
    fun `traversal, urls, relative and node imports are rejected`() {
        val bad = listOf(
            "../etc/passwd", "./local", "/abs/path", "https://evil.example/x.js",
            "//evil.example/x.js", "node:fs", "fs", "minis:vm/../device",
            "minis:connectors/../vm", "minis:unknown", "minis:connectors/Gmail",
            "minis:connectors/", "", "minis:vm\\device",
        )
        for (spec in bad) {
            assertFalse("should reject '$spec'", Specifiers.isValid(spec))
            try {
                Specifiers.validate(spec)
                fail("should throw for '$spec'")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.isNotBlank())
            }
        }
    }

    // --- Registry ---

    @Test
    fun `registry resolves builtins and rejects unknown modules`() {
        val registry = BuiltinModules.registry()
        assertEquals(
            listOf("minis:vm", "minis:device", "minis:connectors/github"),
            registry.specifiers(),
        )
        assertEquals("exec", registry.resolve("minis:vm").methods.first().name)
        val github = registry.resolve("minis:connectors/github")
        assertEquals(Access.READ, github.method("listIssues")!!.access)
        assertEquals(Access.WRITE, github.method("createIssue")!!.access)
        assertEquals(Access.WRITE, github.method("createPullRequest")!!.access)
        try {
            registry.resolve("minis:connectors/gmail")
            fail("unregistered module should throw")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("minis:connectors/gmail"))
        }
    }

    @Test
    fun `duplicate registration is rejected`() {
        val registry = BuiltinModules.registry()
        try {
            registry.register(BuiltinModules.vm)
            fail("duplicate registration should throw")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("already registered"))
        }
    }

    // --- Generation goldens ---

    @Test
    fun `vm shim golden`() {
        val expected = """
            // Generated from the minis:vm module schema. Do not edit.
            export const exec = (args) => __minisHost.call('minis:vm', 'exec', args ?? {});
            export const signal = (args) => __minisHost.call('minis:vm', 'signal', args ?? {});
            export const readFile = (args) => __minisHost.call('minis:vm', 'readFile', args ?? {});
            export const writeFile = (args) => __minisHost.call('minis:vm', 'writeFile', args ?? {});
            export const listFiles = (args) => __minisHost.call('minis:vm', 'listFiles', args ?? {});
            export const deleteFile = (args) => __minisHost.call('minis:vm', 'deleteFile', args ?? {});
            export const releaseSession = (args) => __minisHost.call('minis:vm', 'releaseSession', args ?? {});
            export default { exec, signal, readFile, writeFile, listFiles, deleteFile, releaseSession };
        """.trimIndent() + "\n"
        assertEquals(expected, ModuleGenerators.jsShim(BuiltinModules.vm))
    }

    @Test
    fun `declarations golden`() {
        val schema = ModuleSchema(
            specifier = "minis:connectors/example",
            description = "Example connector.",
            methods = listOf(
                ModuleMethod(
                    name = "search",
                    description = "Search things.",
                    params = listOf(
                        ModuleParam("query", ParamType.STRING, description = "Search text."),
                        ModuleParam("limit", ParamType.NUMBER, required = false),
                    ),
                    returns = ParamType.ARRAY,
                    returnDescription = "matching things",
                ),
                ModuleMethod(
                    name = "send",
                    description = "Send a thing.",
                    params = listOf(ModuleParam("body", ParamType.STRING)),
                    access = Access.WRITE,
                ),
            ),
        )
        val expected = """
            // Generated from the minis:connectors/example module schema. Do not edit.
            declare module 'minis:connectors/example' {
              /** Example connector. */
              export interface SearchArgs {
                /** Search text. */
                query: string;
                limit?: number;
              }
              /** Search things. Returns matching things. */
              export function search(args: SearchArgs): Promise<unknown[]>;
              export interface SendArgs {
                body: string;
              }
              /** Send a thing. (write; may require user approval) */
              export function send(args: SendArgs): Promise<unknown>;
            }
        """.trimIndent() + "\n"
        assertEquals(expected, ModuleGenerators.tsDeclarations(schema))
    }

    @Test
    fun `shim and declarations cover the same methods`() {
        for (schema in BuiltinModules.registry().all()) {
            val shim = ModuleGenerators.jsShim(schema)
            val decls = ModuleGenerators.tsDeclarations(schema)
            for (method in schema.methods) {
                assertTrue(shim.contains("export const ${method.name} ="))
                assertTrue(decls.contains("export function ${method.name}("))
            }
        }
    }

    // --- Host bridge gating ---

    @Test
    fun `reads pass without approval, denied writes never reach the delegate`() = runTest {
        val fake = FakeHostBridge { _, _, _ -> """{"ok":true}""" }
        val bridge = GatedHostBridge(BuiltinModules.registry(), fake, ApprovalGate { _, _, _ -> false })

        assertEquals("""{"ok":true}""", bridge.dispatch("minis:vm", "readFile", """{"path":"a.txt"}"""))
        assertEquals(1, fake.calls.size)

        try {
            bridge.dispatch("minis:vm", "writeFile", """{"path":"a.txt","content":"x"}""")
            fail("denied write should throw")
        } catch (expected: CodeModeApprovalDenied) {
            assertTrue(expected.message!!.contains("writeFile"))
        }
        assertEquals("denied write must not reach delegate", 1, fake.calls.size)
    }

    @Test
    fun `approved writes reach the delegate`() = runTest {
        val fake = FakeHostBridge()
        val bridge = GatedHostBridge(BuiltinModules.registry(), fake, ApprovalGate { _, _, _ -> true })
        bridge.dispatch("minis:device", "clipboardWrite", """{"text":"hi"}""")
        assertEquals(
            listOf(FakeHostBridge.Call("minis:device", "clipboardWrite", """{"text":"hi"}""")),
            fake.calls,
        )
    }

    @Test
    fun `unknown module or method is rejected before dispatch`() = runTest {
        val fake = FakeHostBridge()
        val bridge = GatedHostBridge(BuiltinModules.registry(), fake, ApprovalGate { _, _, _ -> true })
        for ((spec, method) in listOf("minis:vm" to "nope", "minis:mcp/x" to "exec", "node:fs" to "read")) {
            try {
                bridge.dispatch(spec, method, "{}")
                fail("should reject $spec.$method")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.isNotBlank())
            }
        }
        assertTrue(fake.calls.isEmpty())
    }
}
