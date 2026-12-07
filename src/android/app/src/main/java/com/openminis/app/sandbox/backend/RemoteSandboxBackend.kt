package com.openminis.app.sandbox.backend

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.network.NetworkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * [T-sandbox-remote-backend] [ShellBackend] over `minis-sandboxd` on the VM.
 *
 * Wire format is documented in minis-sandboxd/README.md: one JSON text frame
 * out, `started`/`stdout`/`stderr` events back, exactly one `exit`.
 *
 * Measuring note: this line exists to time an incremental compile.
 *
 * [T-code-mode-vm-migration] Selected at startup from the saved server +
 * password (VmConnectionStore) and gated by the login screen. Shell and file
 * tools route here; the remaining `/var/minis` call sites (file browser,
 * previews, skills/memory storage, native offload handlers) still resolve
 * through the on-device PRoot mount until later phases — see
 * docs/code-mode-architecture.md.
 */
class RemoteSandboxBackend(
    private val baseUrl: String,
    private val token: String,
) : ShellBackend {

    override val kind = ShellBackend.Kind.REMOTE

    // No PTY and no device offload on the far side yet; the filesystem is the
    // remote session dir, which is what `sharedFilesystem = false` warns about.
    override val capabilities = ShellBackend.Capabilities(
        pty = false,
        sharedFilesystem = false,
        deviceOffload = false,
        localLatency = false,
    )

    /** True once a connection has authenticated; a reconnect is implicit. */
    @Volatile
    private var connected = false

    override val isReady: Boolean get() = connected

    override suspend fun boot(context: Context) {
        // A cheap authenticated GET: proves the token, the tailnet route and
        // that the daemon is up before the user's first prompt pays for it.
        val req = Request.Builder()
            .url("http://$baseUrl/healthz")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "sandboxd health check failed: HTTP ${resp.code}" }
        }
        connected = true
        AppLogger.info(TAG, "Remote sandbox reachable at $baseUrl")
    }

    override suspend fun execute(
        context: Context,
        sessionId: String,
        command: String,
        timeoutMs: Long,
        environment: Map<String, String>,
        lineCallback: ((String) -> Unit)?,
    ): ShellBackend.Result = withContext(Dispatchers.IO) {
        // The server has no per-call env field; fold it in as a prefix so the
        // variables still apply without inventing a protocol version.
        val full = if (environment.isEmpty()) command
        else environment.entries.joinToString(" ") { (k, v) -> "$k=${shellQuote(v)}" } + " " + command

        val callToken = java.util.UUID.randomUUID().toString()
        val started = System.currentTimeMillis()
        val liveTokens = cancelling.computeIfAbsent(sessionId) { ConcurrentHashMap.newKeySet() }
        liveTokens.add(callToken)

        // Accumulate stdout and stderr separately and merge on arrival, the way
        // PRoot's redirectErrorStream does: interleaved, not concatenated.
        val merged = StringBuilder()
        val stdoutBuf = StringBuilder()
        val stderrBuf = StringBuilder()

        suspendCancellableCoroutine { cont ->
            val request = Request.Builder()
                .url("${wsBase(sessionId)}/exec")
                .header("Authorization", "Bearer $token")
                .build()

            val listener = object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    ws.send(
                        JSONObject()
                            .put("command", full)
                            .put("token", callToken)
                            .put("timeout_ms", timeoutMs)
                            .toString()
                    )
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                    when (obj.optString("type")) {
                        "started" -> Unit
                        "stdout", "stderr" -> {
                            val chunk = obj.optString("text")
                            merged.append(chunk)
                            // Line-split here rather than sending every chunk to
                            // the UI: callers expect completed lines.
                            val buf = if (obj.optString("type") == "stdout") stdoutBuf else stderrBuf
                            buf.append(chunk)
                            if (lineCallback != null) {
                                var idx = buf.indexOf("\n")
                                while (idx >= 0) {
                                    lineCallback.invoke(buf.substring(0, idx))
                                    buf.delete(0, idx + 1)
                                    idx = buf.indexOf("\n")
                                }
                            }
                        }
                        "exit" -> {
                            liveTokens.remove(callToken)
                            // Flush any trailing partial line.
                            if (lineCallback != null) {
                                if (stdoutBuf.isNotEmpty()) lineCallback.invoke(stdoutBuf.toString())
                                if (stderrBuf.isNotEmpty()) lineCallback.invoke(stderrBuf.toString())
                            }
                            ws.close(1000, null)
                            if (cont.isActive) {
                                cont.resume(
                                    ShellBackend.Result(
                                        output = merged.toString().trimEnd(),
                                        exitCode = obj.optInt("code", -1),
                                        durationMs = System.currentTimeMillis() - started,
                                    )
                                )
                            }
                        }
                        "error" -> {
                            AppLogger.warning(TAG, "sandboxd error: ${obj.optString("message")}")
                        }
                    }
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    liveTokens.remove(callToken)
                    if (cont.isActive) {
                        // Same shape as a spawn failure, so the caller treats it
                        // as "ran nothing" and may retry.
                        cont.resume(
                            ShellBackend.Result(
                                output = "[Error: ${t.message ?: "connection failed"}]",
                                exitCode = ShellBackend.Result.EXIT_SPAWN_FAILED,
                                durationMs = System.currentTimeMillis() - started,
                            )
                        )
                    }
                }
            }

            val socket = httpClient.newWebSocket(request, listener)
            cont.invokeOnCancellation {
                // Cancellation means Stop. Tell the daemon to kill it rather
                // than leaving a 10-minute command orphaned.
                socket.close(1000, "cancelled")
                sendSignal(sessionId, callToken)
            }
        }
    }

    // -- File API (blocking; callers run on an IO dispatcher) ----------------
    //
    // [T-code-mode-vm-migration] The file tools route here instead of the
    // on-device /var/minis tree. Paths are session-relative (see VmPaths);
    // sandboxd re-checks traversal lexically on its side.

    /** A sandboxd file request failed; [code] is the HTTP status. */
    class FileException(val code: Int, message: String) : Exception(message)

    private fun fileRequest(sessionId: String, relPath: String): Request.Builder =
        Request.Builder()
            .url("http://$baseUrl/v1/session/${enc(sessionId)}/file?path=${enc(relPath)}")
            .header("Authorization", "Bearer $token")

    /** Size of [relPath], or null when it does not exist. */
    fun fileSize(sessionId: String, relPath: String): Long? {
        val req = fileRequest(sessionId, relPath).head().build()
        httpClient.newCall(req).execute().use { resp ->
            return when {
                resp.isSuccessful -> resp.header("content-length")?.toLongOrNull()
                resp.code == 404 -> null
                else -> throw FileException(resp.code, "sandboxd file stat failed: HTTP ${resp.code}")
            }
        }
    }

    /**
     * Whole file as bytes. Refuses files over [maxBytes] (checked via HEAD
     * first) so a huge VM file cannot OOM the phone; the shell is the tool
     * for those.
     */
    fun readFileBytes(sessionId: String, relPath: String, maxBytes: Long): ByteArray {
        val size = fileSize(sessionId, relPath)
            ?: throw FileException(404, "file not found")
        if (size > maxBytes) {
            throw FileException(413, "file is $size bytes; limit is $maxBytes bytes")
        }
        val req = fileRequest(sessionId, relPath).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw FileException(resp.code, "sandboxd file read failed: HTTP ${resp.code}")
            }
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    /** Create/overwrite [relPath]; parent directories are created server-side. */
    fun writeFileBytes(sessionId: String, relPath: String, bytes: ByteArray) {
        val req = fileRequest(sessionId, relPath)
            .put(bytes.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw FileException(resp.code, "sandboxd file write failed: HTTP ${resp.code}")
            }
        }
    }

    override fun cancel(sessionId: String) {
        val tokens = cancelling[sessionId] ?: return
        for (t in tokens.toList()) sendSignal(sessionId, t)
    }

    override suspend fun release(sessionId: String) {
        cancelling.remove(sessionId)
        val req = Request.Builder()
            .url("http://$baseUrl/v1/session/${enc(sessionId)}")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        runCatching { httpClient.newCall(req).execute().close() }
    }

    /** Best-effort: the command's own timeout is the backstop if this is lost. */
    private fun sendSignal(sessionId: String, callToken: String) {
        // House style: the toRequestBody extension, not the deprecated static.
        val body = JSONObject().put("token", callToken).put("kill", true)
            .toString()
            .toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("http://$baseUrl/v1/session/${enc(sessionId)}/signal")
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        // Async: cancel() is called from the Stop button on the main thread,
        // where a blocking execute() would throw NetworkOnMainThreadException.
        httpClient.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = Unit
            override fun onResponse(call: okhttp3.Call, response: Response) = response.close()
        })
    }

    private fun wsBase(sessionId: String) = "ws://$baseUrl/v1/session/${enc(sessionId)}"

    /** Path segment encoding: session ids are opaque and may contain '/'. */
    private fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    private val cancelling = ConcurrentHashMap<String, MutableSet<String>>()

    // No read timeout: a command may legitimately run for its whole budget
    // while streaming nothing.
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
        .let { NetworkHttp.client(NetworkHttp.DEFAULT_TAG, it) }

    private companion object {
        const val TAG = "RemoteSandbox"

        fun shellQuote(v: String): String = "'" + v.replace("'", "'\\''") + "'"
    }
}
