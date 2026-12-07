# minis-sandboxd

Remote execution backend for the Minis agent — step 2 of moving the sandbox
off-device. Runs on the VM, speaks WebSocket over the tailnet.

## Endpoints

| Method | Path | Purpose |
|---|---|---|
| GET | `/healthz` | liveness, version, running count |
| WS | `/v1/session/{id}/exec` | run a command, stream stdout/stderr/exit |
| POST | `/v1/session/{id}/signal` | stop a running command |
| GET/PUT/HEAD/DELETE | `/v1/session/{id}/file?path=` | read, write, stat, delete |
| GET | `/v1/session/{id}/list?path=` | directory listing (JSON) |
| DELETE | `/v1/session/{id}` | release the session and its directory |

Not here yet, on purpose: per-session namespaces/cgroups (only matter with a
second tenant), PTY, and multi-user isolation.

## File API

Paths are **relative to the session directory**. Every component must be a
normal component: `..`, a leading `/`, and Windows prefixes are rejected with
400 rather than normalised, because normalising is where traversal bugs live.
Encoded traversal (`%2e%2e%2f`) is rejected the same way — the query value is
decoded before resolution.

- `GET` returns `application/octet-stream`; `HEAD` returns `content-length`.
- `PUT` creates parent directories and caps the body at 64 MiB (413 beyond).
- `DELETE` on a directory is recursive; an empty `path` is 400 so the session
  root cannot be removed by accident — that is what the session `DELETE` is for.
- `404` for missing, `403` for permission, `400` for an illegal path.

Verified: PUT → GET round-trip, listing, traversal/absolute/encoded-traversal
all 400, missing 404, unauthenticated 401, oversized 413, and a file written
over the tailnet is visible to `exec` in the same session (they share the
session directory, which is the point).

## Build

The build host is aarch64 Alpine with Cargo 1.83, which cannot parse
edition2024 manifests. Two consequences, both encoded in the repo:

- `Cargo.toml` pins `axum`, `tokio`, `hyper`, `hyper-util`. Bump them together
  with the builder.
- `.cargo/config.toml` links the x86_64 target with `rust-lld`; host gcc
  rejects `-m64`.

```sh
export CARGO_HOME=/opt/cargo RUSTUP_HOME=/opt/rustup PATH=/opt/cargo/bin:$PATH
cargo build --release --target x86_64-unknown-linux-musl
```

Product: `target/x86_64-unknown-linux-musl/release/minis-sandboxd` (~1.1 MB,
static musl).

## Deploy (ch-lax-01)

```sh
scp target/x86_64-unknown-linux-musl/release/minis-sandboxd \
    root@162.35.18.236:/usr/local/bin/minis-sandboxd
scp deploy/minis-sandboxd.service \
    root@162.35.18.236:/etc/systemd/system/minis-sandboxd.service
```

One-time, on the VM:

```sh
useradd --system --home-dir /srv/minis --shell /bin/bash sandboxd
mkdir -p /srv/minis/sessions /etc/minis-sandboxd
chown -R sandboxd:sandboxd /srv/minis
printf 'SANDBOXD_TOKEN=<random>\nSANDBOXD_ROOT=/srv/minis/sessions\nSANDBOXD_BIND=100.79.15.104:8787\n' \
  > /etc/minis-sandboxd/env
chmod 600 /etc/minis-sandboxd/env
systemctl daemon-reload && systemctl enable --now minis-sandboxd
```

## Contract

The phone's `ShellBackend` sends one JSON text frame per command:

```json
{"command": "ls -la", "token": "caller-chosen-id", "timeout_ms": 600000}
```

Server streams back `started` / `stdout` / `stderr` events and exactly one
`exit`. Invariants that match the Kotlin side:

- **exit 124** on timeout, enforced server-side — a phone that lost the
  network cannot enforce anything.
- **exit -1** when the command could not be spawned.
- stdout and stderr are separate events; the client merges them by arrival,
  which is the closest equivalent to PRoot's `redirectErrorStream`.
- Output is raw bytes decoded lossily as UTF-8 and is **not** trimmed; the
  client trims, matching `ShellExecutor`'s `trimEnd()`.

## Security

- Binds `100.79.15.104` only — no public port (`ss` confirms nothing on
  `0.0.0.0:8787`).
- Bearer token required on every route, compared without early exit.
- Session ids are SHA-256 hashed before touching the filesystem, so
  `DELETE /v1/session/../../etc` lands in a hashed directory and removes
  nothing else (tested).
- systemd: `User=sandboxd`, `ProtectSystem=strict`, `ProtectHome=yes`,
  `NoNewPrivileges`, `PrivateTmp`, `CPUQuota=300%`, `MemoryMax=3G`.

## Known gaps

1. **No shell-level sandbox yet.** Commands run as `sandboxd` with only
   systemd's hardening. One tenant today, so this is acceptable; it is *not*
   once a second user exists. bwrap/cgroups go here.
2. **`signal` is SIGKILL only.** The `kill: false` branch takes the same path;
   SIGTERM-with-grace needs process groups.
3. **Guest paths do not resolve.** A command saying `/var/minis/attachments/x`
   fails; the session dir *is* the replacement for that path. The client-side
   rewrite lands with `FileStore`.
4. **No reconnect.** A dropped socket orphans the command until it times out.
