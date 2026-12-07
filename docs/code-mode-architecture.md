# Code mode + VM sandbox — target architecture

Status: phase 1 implemented on `code-mode-vm-migration`. Runtime and import
decisions below are locked (2026-12-07); the code-mode engine itself is
phase 2+.

## Where this is going

OpenMinis becomes a full agent product with three execution tiers:

1. **Code mode (on-device).** The agent writes JavaScript that runs in a
   sandboxed JS engine on the phone. Code mode has **no filesystem of its
   own** and no direct network. Everything it can do arrives as imported
   modules (below).
2. **The VM sandbox (`minis-sandboxd` on the user's server).** Real shell,
   real filesystem, per-session workspace directories. Reached over
   Tailscale. This replaces the on-device Alpine/PRoot container entirely.
3. **Device host bindings.** Calendar, contacts, browser, accessibility,
   notifications, speech, etc. stay on the phone, exposed to code mode as
   host functions instead of shell stubs inside PRoot.

Offline means the agent does not work. That is accepted: inference is
already remote, so a local-only fallback would be a second product.

## Code-mode runtime (decided — approved by Riley 2026-12-07)

- **Embedded QuickJS** (e.g. `dokar3/quickjs-kt`: async host functions, ES
  modules with a custom `ModuleLoader`, memory limits; or vendor QuickJS-ng
  directly for interrupt-handler control), running in a **separate Android
  process (`:codemode`) over Binder**, fresh context per run, no
  filesystem/network globals, bindings only.
- **Jetpack JavaScriptEngine is ruled out**: its API is
  evaluate-string-in/string-out with `provideNamedData` only — no
  host-function callbacks, so code could not call connector/MCP/VM bindings
  mid-run.
- **Hermes is ruled out**: AOT/no-eval posture.
- The model writes **JavaScript**; generated **TypeScript declarations**
  describe the modules in the prompt. Type-stripping/transpilation of model
  output can come later if needed.

## Import design (locked)

- Bare **`minis:` specifiers only**: `minis:vm`, `minis:device`,
  `minis:connectors/<name>`, `minis:mcp/<server>`, resolved by a host
  registry. No relative, URL, or `node:` imports.
- Modules are **generated shims over one host bridge**; the same schema
  generates the JS shim and the TS declarations, so they cannot drift.
- **Credentials stay host-side.** Code mode never sees connector tokens,
  MCP credentials, or the VM password; the bridge attaches them.
- **Writes are approval-gated** at the bridge.
- Agent code is **one ES module with a default-exported async function**,
  fresh context per run.

## Auth (temporary)

Phase 1 is password-only: the app asks which server on open, the password
is verified against sandboxd's authenticated `/healthz`, stored in
Keystore-backed encrypted prefs, and sent as the bearer token sandboxd
already expects. This is explicitly **not** the long-term scheme — real
accounts/tokens, rotation, and scopes replace it. The VM module inside code
mode owns auth in the target design; phase 1's `VmConnectionStore` is its
precursor.

## Phase 1 (done on this branch)

- Server + password login screen on app open when unconfigured; change /
  disconnect in Settings → Sandbox server.
- `SandboxBackends` selects `RemoteSandboxBackend` from the saved
  connection at startup.
- Agent shell execution (`shell_execute`) routes to sandboxd, keyed by the
  filesystem session id so shell and file tools share one VM workspace;
  env vars ride per call; Stop cancels on the VM. The PRoot-only
  bash-install path is skipped when remote.
- `file_read` / `file_write` / `file_edit` route through sandboxd's file
  API. Model paths under `/var/minis/...` map into the session workspace
  (`VmPaths`) — the one deliberate compatibility shim, because prompts,
  skills and history speak that vocabulary. Other absolute paths and `..`
  are rejected. Append is read-modify-write until sandboxd grows an append
  verb.
- PRoot/Alpine and device offloads are **not** ripped out yet: the file
  browser, previews, skills/memory storage, terminal screen, mounted
  folders and the `minis-*` offload CLIs still resolve through the
  on-device mount. They compile and work as before; they just no longer
  see the same files the agent's shell sees. That split is the phase-2
  burn-down list.

Known phase-1 limits:

- Shell commands that reference `/var/minis/...` literally fail on the VM
  (the session directory is the workspace root; there is no `/var/minis`
  bind). File tools translate; shell strings do not.
- Remote file reads download whole-file with an 8 MiB cap; sandboxd's
  effective upload cap is ~2 MiB (Axum default body limit) despite the
  handler's 64 MiB check — fix server-side with `DefaultBodyLimit`.
- `DELETE /v1/session/{id}` removes the workspace, so the app deliberately
  never calls `release()` on chat close yet; session lifecycle/GC on the
  VM needs its own design.
- sandboxd has no shell-level sandbox yet (commands run as the `sandboxd`
  user under systemd hardening), no PTY, SIGKILL-only signal, no reconnect
  for dropped sockets. Single-tenant assumption throughout.

## Remaining phases

1. **Code-mode engine**: QuickJS in `:codemode`, host bridge, `minis:`
   registry, generated shims + declarations, approval gate.
2. **Connector/MCP modules**: move connectors and MCP servers into code
   mode as `minis:connectors/*` / `minis:mcp/*`; credentials host-side.
   First connector: **GitHub via Pipedream Connect** (decided 2026-12-07:
   managed OAuth / official OAuth clients, API proxy, MCP; free dev tier
   for solo use, production from $99/mo billed yearly if shipped to
   others). No registering our own OAuth apps; Composio rejected, Nango
   ruled out (bring-your-own OAuth app). Connector calls are **dispatched
   VM-side**, so Pipedream credentials never enter the app or the code-mode
   sandbox. The module stays `minis:connectors/github` regardless of what
   backs it.
3. **Device host bindings**: re-expose the offload handlers as
   `minis:device` host functions; delete the `minis-*` shell stubs.
4. **`/var/minis` burn-down**: file browser, previews, attachments,
   skills/memory storage, backups, mounted/shared folders, terminal
   (needs sandboxd PTY), webapp shortcuts — everything that still resolves
   paths through PRoot. Then rewrite the model-facing path vocabulary.
5. **PRoot/Alpine removal**: rootfs extraction, `PRootKernel`,
   `ExecutionCoordinator` warm/fresh shells, `default_mount`, native
   offload server. Hard cut preferred; shim only where a device feature
   would otherwise break mid-migration.
6. **Real auth**: accounts/tokens replacing the shared password; per-user
   session isolation on the VM (bwrap/cgroups) before any second tenant.
