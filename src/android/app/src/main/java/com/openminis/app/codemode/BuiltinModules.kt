package com.openminis.app.codemode

/**
 * Concrete module definitions for the two built-in modules.
 *
 * `minis:vm` mirrors services/sandboxd's API (exec over WebSocket, file API,
 * session release). `minis:device` mirrors the existing native offload
 * handlers (calendar, contacts, browser, notifications, clipboard, location,
 * speech). These are definitions only: real host dispatch lands with the
 * QuickJS integration; until then [FakeHostBridge] stands in.
 */
object BuiltinModules {

    val vm = ModuleSchema(
        specifier = "minis:vm",
        description = "Shell and filesystem on the sandboxed VM. Code mode itself has no filesystem.",
        methods = listOf(
            ModuleMethod(
                name = "exec",
                description = "Run a shell command in the session workspace on the VM.",
                params = listOf(
                    ModuleParam("command", ParamType.STRING, description = "Shell command to run."),
                    ModuleParam("timeoutMs", ParamType.NUMBER, required = false, description = "Timeout in milliseconds."),
                ),
                returns = ParamType.OBJECT,
                returnDescription = "{ exitCode, stdout, stderr }",
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "signal",
                description = "Stop the command currently running in the session.",
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "readFile",
                description = "Read a file from the session workspace. Path is relative to the workspace.",
                params = listOf(ModuleParam("path", ParamType.STRING)),
                returns = ParamType.STRING,
                returnDescription = "the file contents as text",
            ),
            ModuleMethod(
                name = "writeFile",
                description = "Write a file in the session workspace, creating parent directories.",
                params = listOf(
                    ModuleParam("path", ParamType.STRING),
                    ModuleParam("content", ParamType.STRING),
                ),
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "listFiles",
                description = "List a directory in the session workspace.",
                params = listOf(ModuleParam("path", ParamType.STRING, required = false)),
                returns = ParamType.ARRAY,
                returnDescription = "directory entries",
            ),
            ModuleMethod(
                name = "deleteFile",
                description = "Delete a file or directory in the session workspace.",
                params = listOf(ModuleParam("path", ParamType.STRING)),
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "releaseSession",
                description = "Release the VM session and its workspace directory.",
                access = Access.WRITE,
            ),
        ),
    )

    val device = ModuleSchema(
        specifier = "minis:device",
        description = "Phone capabilities, dispatched to the native offload handlers host-side.",
        methods = listOf(
            ModuleMethod(
                name = "calendarList",
                description = "List calendar events in a time range.",
                params = listOf(
                    ModuleParam("startMs", ParamType.NUMBER),
                    ModuleParam("endMs", ParamType.NUMBER),
                ),
                returns = ParamType.ARRAY,
            ),
            ModuleMethod(
                name = "calendarCreate",
                description = "Create a calendar event.",
                params = listOf(
                    ModuleParam("title", ParamType.STRING),
                    ModuleParam("startMs", ParamType.NUMBER),
                    ModuleParam("endMs", ParamType.NUMBER),
                ),
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "contactsSearch",
                description = "Search contacts by name or number.",
                params = listOf(ModuleParam("query", ParamType.STRING)),
                returns = ParamType.ARRAY,
            ),
            ModuleMethod(
                name = "browserOpen",
                description = "Open a URL in the agent browser.",
                params = listOf(ModuleParam("url", ParamType.STRING)),
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "notificationsList",
                description = "List current notifications.",
                returns = ParamType.ARRAY,
            ),
            ModuleMethod(
                name = "clipboardRead",
                description = "Read the clipboard text.",
                returns = ParamType.STRING,
            ),
            ModuleMethod(
                name = "clipboardWrite",
                description = "Set the clipboard text.",
                params = listOf(ModuleParam("text", ParamType.STRING)),
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "locationGet",
                description = "Get the current device location.",
                returns = ParamType.OBJECT,
                returnDescription = "{ latitude, longitude, accuracyMeters }",
            ),
            ModuleMethod(
                name = "speechSpeak",
                description = "Speak text aloud on the device.",
                params = listOf(ModuleParam("text", ParamType.STRING)),
                access = Access.WRITE,
            ),
        ),
    )

    fun registry(): ModuleRegistry =
        ModuleRegistry().register(vm).register(device).register(GithubConnectorModule.schema)
}
