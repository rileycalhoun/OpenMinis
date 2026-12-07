package com.openminis.app.sandbox.backend

import android.content.Context
import android.util.Log
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.PRootKernel

/**
 * [T-sandbox-backend-abstraction] The current, on-device sandbox: PRoot running
 * a bundled Alpine rootfs.
 *
 * This is a thin adapter, deliberately. All the pooled-shell, throttle, seccomp
 * self-heal and stop-epoch machinery already lives in [ExecutionCoordinator] and
 * stays there untouched — this class only narrows that surface to the
 * [ShellBackend] contract so a remote backend can be swapped in behind it. If
 * you are tempted to move logic down here, don't: step 1 of the migration is a
 * pure cut along an existing seam, and every line moved is a line that has to be
 * re-verified without a working build.
 */
class LocalPRootBackend : ShellBackend {

    override val kind = ShellBackend.Kind.LOCAL_PROOT

    override val capabilities = ShellBackend.Capabilities(
        pty = true,
        // The guest's "/" is the rootfs directory and /var/minis is bind-mounted
        // from the app's filesDir, so host and guest see the same files.
        sharedFilesystem = true,
        deviceOffload = true,
        localLatency = true,
    )

    override val isReady: Boolean get() = PRootKernel.isBooted

    override suspend fun boot(context: Context) {
        if (PRootKernel.isBooted) return
        Log.i(TAG, "Booting PRootKernel")
        PRootKernel.boot(context)
    }

    override suspend fun execute(
        context: Context,
        sessionId: String,
        command: String,
        timeoutMs: Long,
        environment: Map<String, String>,
        lineCallback: ((String) -> Unit)?,
    ): ShellBackend.Result {
        // [ExecutionCoordinator.execute] takes no per-call environment map: the
        // warm path re-applies the session's env snapshot and the fresh path
        // inherits PRootKernel.customEnvironment. Per-call overrides are not
        // used by any current caller of this backend; rather than silently
        // dropping them, refuse loudly so a future caller sees it immediately
        // instead of debugging a command that ran without its variables.
        require(environment.isEmpty()) {
            "LocalPRootBackend does not support per-call environment overrides; " +
                "put them in the command or PRootKernel.customEnvironment"
        }
        val result = ExecutionCoordinator.execute(
            sessionId = sessionId,
            command = command,
            timeout = timeoutMs,
            lineCallback = lineCallback,
            fsSessionId = null,
            stopEpoch = null,
        )
        return ShellBackend.Result(
            output = result.output,
            exitCode = result.exitCode,
            durationMs = result.durationMs,
        )
    }

    override fun cancel(sessionId: String) {
        ExecutionCoordinator.stopCurrentCommand(sessionId)
    }

    override suspend fun release(sessionId: String) {
        ExecutionCoordinator.sessionDidTerminate(sessionId)
    }

    private companion object {
        const val TAG = "LocalPRootBackend"
    }
}
