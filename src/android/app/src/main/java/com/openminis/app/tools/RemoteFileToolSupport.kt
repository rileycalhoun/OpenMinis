package com.openminis.app.tools

import android.content.Context
import com.openminis.app.sandbox.backend.RemoteSandboxBackend
import com.openminis.app.sandbox.backend.SandboxBackends
import com.openminis.app.sandbox.vm.VmPaths
import java.io.File

/**
 * [T-code-mode-vm-migration] Shared plumbing for routing the file tools to
 * the VM session workspace through sandboxd's file API.
 *
 * The tools keep their existing local implementations (and their carefully
 * tuned output formats) by materialising remote bytes into a cache temp
 * file, running the same pure read/edit logic, and uploading the result.
 * That temp file is a scratch copy, not a second source of truth: it is
 * deleted before the tool returns.
 */
internal object RemoteFileToolSupport {

    /** The active remote backend, or null when execution is still local. */
    fun backend(): RemoteSandboxBackend? =
        SandboxBackends.current as? RemoteSandboxBackend

    /**
     * Map a model-facing path to a session-relative VM path, or return the
     * error result the tool should surface.
     */
    fun mapPath(path: String, toolTitle: String): Pair<String?, ToolExecutionResult?> {
        val rel = VmPaths.mapToSessionRelative(path)
        if (rel.isNullOrEmpty()) {
            return null to ToolExecutionResult(
                "Error: $path is not inside the session workspace. " +
                    "Use a path under ${VmPaths.GUEST_ROOT}/ (e.g. ${VmPaths.GUEST_ROOT}/workspace/file.txt) " +
                    "or a workspace-relative path.",
                false, toolTitle = toolTitle,
            )
        }
        return rel to null
    }

    /** Download [relPath] into a cache temp file. Caller deletes it. */
    fun download(
        backend: RemoteSandboxBackend,
        sessionId: String,
        relPath: String,
        context: Context,
        maxBytes: Long,
    ): File {
        val bytes = backend.readFileBytes(sessionId, relPath, maxBytes)
        val tmp = File.createTempFile("vm-file-", ".tmp", context.cacheDir)
        tmp.writeBytes(bytes)
        return tmp
    }

    /** Human-readable error for a failed sandboxd file request. */
    fun errorResult(e: RemoteSandboxBackend.FileException, path: String, toolTitle: String): ToolExecutionResult =
        ToolExecutionResult(
            when (e.code) {
                404 -> "Error: File not found: $path"
                401 -> "Error: The sandbox server rejected the saved password. Reconnect in Settings."
                413 -> "Error: ${e.message}. Use the shell (head / tail / grep) for large files."
                else -> "Error: Sandbox server file request failed (HTTP ${e.code}) for $path"
            },
            false, toolTitle = toolTitle,
        )
}
