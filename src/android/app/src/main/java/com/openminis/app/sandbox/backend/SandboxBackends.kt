package com.openminis.app.sandbox.backend

import android.content.Context
import android.util.Log

/**
 * [T-sandbox-backend-abstraction] Chooses and owns the active [ShellBackend].
 *
 * Callers that need to run a command ask for [current] instead of naming
 * [LocalPRootBackend] directly. [T-code-mode-vm-migration] With a sandbox
 * server configured, VmConnectionStore selects the remote backend at
 * startup; without one, the login gate keeps the user out of the app and
 * the PRoot backend remains only as the not-yet-removed fallback.
 *
 * Selection is intentionally a single mutable field rather than a registry: a
 * process runs one kind of sandbox at a time, and mixed backends would mean two
 * disjoint filesystems for the same chat.
 *
 * [select] is driven by VmConnectionStore (login / Settings disconnect)
 * and remains available to tests and the debug RPC.
 */
object SandboxBackends {

    private const val TAG = "SandboxBackends"

    private val local by lazy { LocalPRootBackend() }

    @Volatile
    private var override: ShellBackend? = null

    /** The backend commands should run on. */
    val current: ShellBackend get() = override ?: local

    /** True when commands are running off-device. */
    val isRemote: Boolean get() = current.kind == ShellBackend.Kind.REMOTE

    /** Force a backend, or pass null to fall back to the on-device sandbox. */
    fun select(backend: ShellBackend?) {
        Log.i(TAG, "Backend override set to ${backend?.kind ?: "<local>"}")
        override = backend
    }

    /**
     * Boot the active backend if it is not ready yet.
     *
     * The local backend delegates to `ExecutionCoordinator`, which already
     * auto-boots on its first command, so this is only a warm-start for
     * callers that want to pay that cost before the user's first prompt.
     */
    suspend fun ensureReady(context: Context) {
        val backend = current
        if (backend.isReady) return
        Log.i(TAG, "Booting ${backend.kind} backend")
        backend.boot(context)
    }
}
