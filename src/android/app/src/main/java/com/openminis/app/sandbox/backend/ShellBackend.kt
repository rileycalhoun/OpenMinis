package com.openminis.app.sandbox.backend

import android.content.Context
import com.openminis.app.sandbox.FreshProcessShell

/**
 * [T-sandbox-backend-abstraction] The seam between the agent's execution layer
 * and *where* commands actually run.
 *
 * Until this existed, "the sandbox" was PRoot, full stop: [ShellExecutor] built
 * a proot argv and spawned a local process, [ExecutionCoordinator] pooled
 * long-lived `/bin/sh` processes inside the rootfs. Both assumed the guest
 * filesystem was the host filesystem and that a command was a fork away.
 *
 * The migration moves execution to a remote Linux environment (a container on a
 * VM) while the phone keeps only a capability broker. This interface is step 1
 * of that migration: it names the operations the rest of the app actually needs,
 * so a remote implementation can be dropped in without the callers knowing.
 * Nothing here is remote-aware on purpose — a backend is responsible for
 * reporting its own [kind] and capabilities, and callers branch on those rather
 * than on types.
 *
 * Contract notes that are load-bearing and easy to get wrong:
 *
 * - **Output is combined stdout+stderr**, in the order the process produced
 *   them, and is returned *trimmed* of trailing whitespace. The local backend
 *   achieves this with `redirectErrorStream(true)`; a remote backend must
 *   interleave on the server side, not concatenate two buffers.
 * - **[Result.output] may contain `\r`.** Callers keep carriage returns for
 *   progress-overwrite folding (see TerminalSanitizer). Do not normalise.
 * - **Timeout is the caller's budget, and the backend owns enforcing it.** On
 *   expiry the result must be exit code 124 and [Result.output] must end with a
 *   line naming the timeout, matching `timeout(1)`.
 * - **Cancellation must kill the command**, not merely abandon the coroutine.
 *   A blocking pipe read cannot be interrupted; the local backend earns its
 *   timeout with a watchdog that destroys the process.
 * - **No command may depend on state from the previous one.** The tool schema
 *   promises "each invocation spawns a fresh process". Env vars are re-applied
 *   per call by the caller; cwd does not persist. A backend *may* use a warm
 *   session internally (the local one does), but must not surface that.
 */
interface ShellBackend {

    /**
     * Which mechanism this backend drives. Used for logging, for debug toggles,
     * and for deciding which capabilities are meaningful.
     */
    val kind: Kind

    enum class Kind {
        /** In-process PRoot running the bundled Alpine rootfs. */
        LOCAL_PROOT,

        /** A remote Linux environment reached over the network. */
        REMOTE,
    }

    /**
     * What this backend can do beyond the baseline [execute]. Callers must not
     * assume a capability: a remote sandbox may not support PTYs, and the local
     * one has no notion of a remote file API.
     */
    val capabilities: Capabilities

    data class Capabilities(
        /** Interactive PTY sessions (the Terminal screen). */
        val pty: Boolean = false,
        /**
         * The guest filesystem is the same filesystem the host sees, so
         * `/var/minis/...` paths resolve identically on both sides. True for
         * PRoot; false once execution moves off-device.
         */
        val sharedFilesystem: Boolean = true,
        /** Commands can reach the device's own APIs (offload handlers). */
        val deviceOffload: Boolean = true,
        /** Command latency is local, not network-bound. */
        val localLatency: Boolean = true,
    )

    /**
     * Prepare the backend for use. Idempotent; may be called before every first
     * command of a session and must be cheap when already ready.
     *
     * Throwing here is a hard failure: no command will run.
     */
    suspend fun boot(context: Context)

    /**
     * Whether [execute] can run right now. Callers check this to decide between
     * auto-booting and surfacing an error; it must not have side effects.
     */
    val isReady: Boolean

    /**
     * Run [command] to completion in the session identified by [sessionId].
     *
     * @param sessionId identifies the execution context. On the local backend
     *   this is the chat session whose pool the command leases a shell from.
     *   A remote backend keys a remote session/container on it.
     * @param timeoutMs wall-clock budget for the command itself. Backends may
     *   spend additional time connecting; that is not charged against it.
     * @param environment extra variables for this invocation only, applied
     *   after the backend's own base environment.
     * @param lineCallback receives completed output lines as they arrive, for
     *   incremental UI updates. Called on a background dispatcher; may be null.
     * @return the command's combined output, exit status and duration.
     */
    suspend fun execute(
        context: Context,
        sessionId: String,
        command: String,
        timeoutMs: Long,
        environment: Map<String, String> = emptyMap(),
        lineCallback: ((String) -> Unit)? = null,
    ): Result

    /**
     * Stop whatever [execute] is currently running, if anything.
     *
     * Backs the Stop button. Must be safe to call with nothing running, and
     * safe to call concurrently with [execute].
     */
    fun cancel(sessionId: String)

    /**
     * Release everything [sessionId] holds (shells, mounts, remote sessions).
     * Called when a chat session is closed. Must tolerate unknown ids.
     */
    suspend fun release(sessionId: String)

    /**
     * The outcome of one [execute] call.
     *
     * [output] is combined stdout+stderr with trailing whitespace trimmed, and
     * may still contain `\r`. [exitCode] is -1 when the command could not be
     * started at all, and 124 on timeout.
     */
    data class Result(
        val output: String,
        val exitCode: Int,
        val durationMs: Long,
    ) {
        val succeeded: Boolean get() = exitCode == 0

        companion object {
            /** Exit status used by `timeout(1)` and by every backend on expiry. */
            const val EXIT_TIMEOUT = 124

            /** Exit status when the command never got to run. */
            const val EXIT_SPAWN_FAILED = -1

            /**
             * Exit status for "stopped before / while running", as the model
             * sees it (130, the shell's convention for SIGINT). Aliased to the
             * existing constant rather than duplicated so a change there cannot
             * silently diverge from what a remote backend reports.
             */
            val EXIT_CANCELLED: Int get() = FreshProcessShell.CANCELLED_EXIT
        }
    }
}
