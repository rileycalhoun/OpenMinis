# Sandbox backend abstraction — step 1

Pure seam extraction. **No behavior change**: every command still runs in the
on-device PRoot sandbox exactly as before.

## What this adds

`src/android/app/src/main/java/com/openminis/app/sandbox/backend/`

| File | Purpose |
|---|---|
| `ShellBackend.kt` | Interface naming the operations the app actually needs: `boot`, `isReady`, `execute`, `cancel`, `release`, plus `Capabilities`. |
| `LocalPRootBackend.kt` | Adapter over the existing `ExecutionCoordinator`. All pooling, throttling, seccomp self-heal and stop-epoch logic stays where it is. |
| `SandboxBackends.kt` | Holds the active backend. `current` today is always local; `select()` is the test/debug hook the remote backend will use. |

## What this deliberately does *not* do

- Does not touch `ExecutionCoordinator`, `PersistentShell`, `FreshProcessShell`,
  `PRootKernel`, `RootfsManager` or `NativeOffload`.
- Does not change any call site. `ChatViewModel`, `DebugRPCHandler` and the
  offload handlers keep calling `ExecutionCoordinator.execute` directly.
- Does not add a remote backend.

The point is that the interface is now the thing under review, while the working
system is untouched. Steps 2–3 (VM server, `RemoteSandboxBackend`) implement
`ShellBackend`; step 5 flips call sites over one at a time.

## Why the contract is shaped this way

- **`execute` takes `sessionId` explicitly.** The local backend keys a pool of
  warm shells on it; a remote backend will key a container/session on it. Same
  meaning, different machine.
- **`Capabilities.sharedFilesystem`** is the flag that matters most. PRoot
  reports `true` because `/var/minis` is bind-mounted from the app's filesDir.
  A remote backend reports `false`, and that is what forces the 53 `/var/minis`
  call sites through a `FileStore` in step 6. Making it explicit now means the
  breakage is *found*, not *discovered*.
- **`Result.output` keeps `\r`.** The terminal sanitizer folds carriage returns
  for progress overwrites; normalising would silently break `pip`-style output.
- **Timeout → exit 124.** Matches `timeout(1)` and the existing warm/FreshProcess
  contract, so model-facing behavior is identical across backends.
- **`release` ≠ `cancel`.** `cancel` stops one command and leaves the session
  usable; `release` tears the session down entirely.

## Known gaps to resolve before step 3

1. **Per-call environment.** `ExecutionCoordinator.execute` has no
   `environment` parameter — the warm path re-applies a per-session env snapshot
   and the fresh path inherits `PRootKernel.customEnvironment`. `LocalPRootBackend`
   currently **rejects** a non-empty map with `require(...)` rather than silently
   dropping it. No current caller needs it; the remote backend will, which is
   where the parameter gets a real implementation (and where the warm path needs
   an env-diff decision: import once per session, or re-export per call?).
2. **Stop-epoch forwarding.** `execute` fixes `stopEpoch = null`. The tool layer
   passes the epoch a call started with, so a Stop during a `delay` countdown
   still prevents the command. When call sites migrate, the backend interface
   needs an optional `stopEpoch` or the `[FIX-261025-05]` guarantee is lost.
3. **`fsSessionId`.** Helper fingerprints run commands in the parent's
   `/var/minis` dirs. `execute` currently passes null; same fix as above.
4. **Not compiled.** There is no Xcode/Android SDK in this sandbox, so this has
   been read carefully but not built. First run in Android Studio should be
   clean; if not, the errors will be in `LocalPRootBackend` (signature drift in
   `ExecutionCoordinator.execute`) and `SandboxBackends` (unused `Log` import).

## Next

Step 2: the VM side — one Docker image running Alpine, a small Go/Rust/Node
`minis-sandboxd` exposing WebSocket `exec` with streaming output, a bearer-auth
file API, per-session working dirs, and an idle reaper. Single-user today,
namespaced containers behind a `--multi-user` flag so it can be revisited.
