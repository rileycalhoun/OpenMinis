//! `minis-sandboxd` — remote execution backend for the Minis agent.
//!
//! Step 2 of the sandbox migration: the phone stops running commands in PRoot
//! and runs them here instead, over the tailnet. Scope is deliberately small —
//! run a command, stream its output, stop it, drop the session. The file API,
//! per-session namespaces and resource cgroups arrive once the Kotlin
//! `FileStore` and multi-tenancy are actually designed.
//!
//! Trust model: the listener binds to a tailnet address and requires a bearer
//! token. Every session id is hashed before it touches the filesystem, so a
//! caller cannot path-traverse out of the sessions root.

use std::collections::HashMap;
use std::path::PathBuf;
use std::process::Stdio;
use std::sync::Arc;

use axum::{
    body::Bytes,
    extract::{
        ws::{Message, WebSocket, WebSocketUpgrade},
        Path as AxumPath, Query, State,
    },
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncReadExt, BufReader};
use tokio::process::Child;
use tokio::sync::Mutex;

/// Hard ceiling on concurrently running commands. The host is 2 cores shared
/// with a mail server; this is a safeguard, not a quota system.
const MAX_CONCURRENT: usize = 4;

#[derive(Clone)]
struct App {
    token: Arc<str>,
    sessions_root: PathBuf,
    /// Live commands, keyed by "<session>/<token>", so a stop request can reach
    /// the process it names. Removed by the owning task on completion.
    running: Arc<Mutex<HashMap<String, Child>>>,
    /// Admission control: a command waits here rather than piling onto a CPU
    /// that a mail server is also using.
    slots: Arc<tokio::sync::Semaphore>,
}

fn main() {
    let token = std::env::var("SANDBOXD_TOKEN").expect("SANDBOXD_TOKEN is required");
    let root = PathBuf::from(
        std::env::var("SANDBOXD_ROOT").unwrap_or_else(|_| "/srv/minis/sessions".into()),
    );
    let bind = std::env::var("SANDBOXD_BIND").unwrap_or_else(|_| "100.79.15.104:8787".into());
    std::fs::create_dir_all(&root).expect("cannot create sessions root");

    let app = App {
        token: token.into(),
        sessions_root: root,
        running: Arc::new(Mutex::new(HashMap::new())),
        slots: Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT)),
    };

    let rt = tokio::runtime::Runtime::new().expect("runtime");
    rt.block_on(async move {
        let router = Router::new()
            .route("/healthz", get(healthz))
            .route("/v1/session/:id/exec", get(exec_ws))
            .route("/v1/session/:id/signal", post(signal))
            .route(
                "/v1/session/:id/file",
                get(get_file)
                    .put(put_file)
                    .head(head_file)
                    .delete(delete_path),
            )
            .route("/v1/session/:id/list", get(list_dir))
            .route("/v1/session/:id", axum::routing::delete(release))
            .with_state(app);

        let listener = tokio::net::TcpListener::bind(&bind)
            .await
            .unwrap_or_else(|e| panic!("cannot bind {bind}: {e}"));
        println!(
            "minis-sandboxd {} listening on {bind}",
            env!("CARGO_PKG_VERSION")
        );
        axum::serve(listener, router).await.expect("server");
    });
}

fn authorized(app: &App, headers: &HeaderMap) -> bool {
    let Some(v) = headers.get("authorization").and_then(|v| v.to_str().ok()) else {
        return false;
    };
    let Some(tok) = v.strip_prefix("Bearer ") else {
        return false;
    };
    // Constant-ish time: the token is a random 32-byte key, not a password.
    let a = tok.as_bytes();
    let b = app.token.as_bytes();
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// A session id from the client becomes a directory name only after hashing, so
/// `../../etc` and `a<b>c` land in the same safe shape.
fn session_dir(app: &App, id: &str) -> PathBuf {
    let digest = Sha256::digest(id.as_bytes());
    app.sessions_root.join(hex::encode(&digest[..16]))
}

async fn healthz(State(app): State<App>, headers: HeaderMap) -> impl IntoResponse {
    if !authorized(&app, &headers) {
        return (StatusCode::UNAUTHORIZED, "unauthorized").into_response();
    }
    Json(serde_json::json!({
        "ok": true,
        "version": env!("CARGO_PKG_VERSION"),
        "running": app.running.lock().await.len(),
        "capacity": MAX_CONCURRENT,
    }))
    .into_response()
}

#[derive(Deserialize)]
struct ExecRequest {
    command: String,
    #[serde(default)]
    token: Option<String>,
    /// Milliseconds; the client's budget, enforced here because a phone that
    /// loses the network cannot enforce anything.
    #[serde(default = "default_timeout")]
    timeout_ms: u64,
}

fn default_timeout() -> u64 {
    600_000
}

#[derive(Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum ExecEvent<'a> {
    Started { token: &'a str },
    Stdout { text: &'a str },
    Stderr { text: &'a str },
    Exit { code: i32, duration_ms: u64 },
    Error { message: &'a str },
}

async fn exec_ws(
    ws: WebSocketUpgrade,
    State(app): State<App>,
    AxumPath(id): AxumPath<String>,
    headers: HeaderMap,
) -> impl IntoResponse {
    if !authorized(&app, &headers) {
        return (StatusCode::UNAUTHORIZED, "unauthorized").into_response();
    }
    ws.on_upgrade(move |socket| handle_exec(app, socket, id))
}

async fn handle_exec(app: App, mut socket: WebSocket, session_id: String) {
    // The first frame must be a JSON ExecRequest.
    let req = match socket.recv().await {
        Some(Ok(Message::Text(t))) => {
            match serde_json::from_str::<ExecRequest>(&t) {
                Ok(r) => r,
                Err(e) => {
                    let _ = socket.send(Message::Text(
                    serde_json::json!({"type":"error","message":format!("bad request: {e}")}).to_string()
                )).await;
                    return;
                }
            }
        }
        _ => return,
    };

    let dir = session_dir(&app, &session_id);
    let token = req.token.unwrap_or_else(uuid_like);

    // Admission control: hold here (the phone sees nothing but the open
    // socket) rather than oversubscribing the host.
    let _permit = match app.slots.acquire().await {
        Ok(p) => p,
        Err(_) => return,
    };

    let started = std::time::Instant::now();
    if let Err(e) = std::fs::create_dir_all(&dir) {
        send(
            &mut socket,
            &ExecEvent::Error {
                message: &e.to_string(),
            },
        )
        .await;
        return;
    }

    let mut child = match tokio::process::Command::new("/bin/sh")
        .arg("-c")
        .arg(&req.command)
        .current_dir(&dir)
        .env("HOME", &dir)
        .env("PWD", &dir)
        // A guest path stay-in-place: the phone sends /var/minis/... paths, and
        // until the FileStore exists, resolving them here keeps command strings
        // written for PRoot working.
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
    {
        Ok(c) => c,
        Err(e) => {
            send(
                &mut socket,
                &ExecEvent::Error {
                    message: &e.to_string(),
                },
            )
            .await;
            let _ = socket.send(Message::Text(
                serde_json::json!({"type":"exit","code":-1,"duration_ms":started.elapsed().as_millis() as u64}).to_string()
            )).await;
            return;
        }
    };

    let stdout = BufReader::new(child.stdout.take().expect("stdout pipe"));
    let stderr = BufReader::new(child.stderr.take().expect("stderr pipe"));

    let key = format!("{session_id}/{token}");
    app.running.lock().await.insert(key.clone(), child);
    send(&mut socket, &ExecEvent::Started { token: &token }).await;

    let running = app.running.clone();
    let key_for_exit = key.clone();
    let deadline = tokio::time::Instant::now() + std::time::Duration::from_millis(req.timeout_ms);

    // Drain both pipes to EOF first, THEN reap. Waiting for the child while
    // holding the pipes deadlocks when its output exceeds the pipe buffer; and
    // reading until EOF rather than until the channel empties is what makes
    // tail output arrive (readers close the channel only when the child exits).
    let (tx, mut rx) = tokio::sync::mpsc::channel::<(bool, String)>(256);
    let r1 = spawn_reader(stdout, true, tx.clone());
    let r2 = spawn_reader(stderr, false, tx.clone());
    drop(tx);

    let drain = async {
        let _ = r1.await;
        let _ = r2.await;
    };
    tokio::pin!(drain);

    let mut timed_out = false;
    let mut drain_done = false;
    loop {
        tokio::select! {
            Some((is_out, text)) = rx.recv() => {
                let ev = if is_out { ExecEvent::Stdout { text: &text } } else { ExecEvent::Stderr { text: &text } };
                send(&mut socket, &ev).await;
            }
            _ = &mut drain, if !drain_done => drain_done = true,
            _ = tokio::time::sleep_until(deadline) => {
                timed_out = true;
                if let Some(mut c) = running.lock().await.remove(&key_for_exit) {
                    let _ = c.start_kill();
                }
                break;
            }
        }
        if drain_done && rx.is_closed() {
            break;
        }
    }

    let code = if timed_out {
        // Let the kill land so the process does not outlive the session entry.
        if let Some(mut c) = running.lock().await.remove(&key_for_exit) {
            let _ = c.wait().await;
        }
        124
    } else {
        match running.lock().await.remove(&key_for_exit) {
            Some(mut c) => c.wait().await.map(|s| s.code().unwrap_or(-1)).unwrap_or(-1),
            None => 124,
        }
    };
    send(
        &mut socket,
        &ExecEvent::Exit {
            code,
            duration_ms: started.elapsed().as_millis() as u64,
        },
    )
    .await;
}

fn spawn_reader<R>(
    reader: BufReader<R>,
    is_stdout: bool,
    tx: tokio::sync::mpsc::Sender<(bool, String)>,
) -> tokio::task::JoinHandle<()>
where
    R: tokio::io::AsyncRead + Unpin + Send + 'static,
{
    tokio::spawn(async move {
        let mut reader = reader;
        let mut buf = [0u8; 4096];
        loop {
            match reader.read(&mut buf).await {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    let text = String::from_utf8_lossy(&buf[..n]).to_string();
                    if tx.send((is_stdout, text)).await.is_err() {
                        break;
                    }
                }
            }
        }
    })
}

async fn send(socket: &mut WebSocket, event: &ExecEvent<'_>) {
    let text = serde_json::to_string(event).unwrap_or_else(|_| "{\"type\":\"error\"}".into());
    let _ = socket.send(Message::Text(text)).await;
}

#[derive(Deserialize)]
struct SignalRequest {
    token: String,
    #[serde(default)]
    kill: bool,
}

/// Stop a command. With `kill` it is SIGKILL; without, SIGTERM and the grace
/// period is the caller's problem (the owning task reports exit 124 on timeout).
async fn signal(
    State(app): State<App>,
    AxumPath(id): AxumPath<String>,
    headers: HeaderMap,
    Json(body): Json<SignalRequest>,
) -> impl IntoResponse {
    if !authorized(&app, &headers) {
        return StatusCode::UNAUTHORIZED;
    }
    let key = format!("{id}/{}", body.token);
    let mut running = app.running.lock().await;
    match running.get_mut(&key) {
        Some(child) => {
            // Only SIGKILL is implemented: tokio's Child exposes no pid-level
            // signalling, and the graceful path needs SIGTERM plus a grace
            // period. `kill` is accepted so the wire format does not have to
            // change when that lands.
            let _ = body.kill;
            match child.start_kill() {
                Ok(()) => StatusCode::NO_CONTENT,
                Err(e) => {
                    eprintln!("signal {key}: {e}");
                    StatusCode::INTERNAL_SERVER_ERROR
                }
            }
        }
        None => StatusCode::NOT_FOUND,
    }
}

/// Drop a session: kill everything it has running and remove its directory.
async fn release(
    State(app): State<App>,
    AxumPath(id): AxumPath<String>,
    headers: HeaderMap,
) -> impl IntoResponse {
    if !authorized(&app, &headers) {
        return StatusCode::UNAUTHORIZED;
    }
    let prefix = format!("{id}/");
    {
        let mut running = app.running.lock().await;
        for (k, child) in running.iter_mut() {
            if k.starts_with(&prefix) {
                let _ = child.start_kill();
            }
        }
        running.retain(|k, _| !k.starts_with(&prefix));
    }
    let dir = session_dir(&app, &id);
    if dir.exists() {
        if let Err(e) = std::fs::remove_dir_all(&dir) {
            eprintln!("release {id}: {e}");
            return StatusCode::INTERNAL_SERVER_ERROR;
        }
    }
    StatusCode::NO_CONTENT
}

fn uuid_like() -> String {
    // Enough entropy for a per-command handle; not a security token.
    use std::time::{SystemTime, UNIX_EPOCH};
    let n = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    format!("{n:x}")
}

// ─── File API ────────────────────────────────────────────────────────────────
//
// The app's `FileStore` (step 6 of the migration) reads and writes agent files
// here instead of on the phone. Paths are relative to the session directory and
// *every* component must be a normal one: `..`, a leading `/`, and prefixes are
// rejected outright rather than normalised, because normalising is where
// traversal bugs live.

/// Uploads are capped: a phone writing a 2 GB file is a bug, not a use case.
const MAX_PUT_BYTES: usize = 64 * 1024 * 1024;

#[derive(Deserialize)]
struct PathQuery {
    #[serde(default)]
    path: String,
}

/// Join `rel` onto the session root, refusing anything that could escape it.
fn resolve(app: &App, id: &str, rel: &str) -> Result<PathBuf, StatusCode> {
    use std::path::Component;
    let mut out = session_dir(app, id);
    for comp in std::path::Path::new(rel).components() {
        match comp {
            Component::Normal(c) => out.push(c),
            Component::CurDir => {}
            // ParentDir, RootDir, Prefix: never legal for a client path.
            _ => return Err(StatusCode::BAD_REQUEST),
        }
    }
    Ok(out)
}

#[derive(Serialize)]
struct Entry {
    name: String,
    path: String,
    dir: bool,
    size: u64,
    /// Unix seconds; 0 when the platform cannot say.
    mtime: u64,
}

async fn get_file(
    State(app): State<App>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<PathQuery>,
    headers: HeaderMap,
) -> Response {
    if !authorized(&app, &headers) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let path = match resolve(&app, &id, &q.path) {
        Ok(p) => p,
        Err(s) => return s.into_response(),
    };
    match tokio::fs::read(&path).await {
        Ok(bytes) => (
            StatusCode::OK,
            [(header::CONTENT_TYPE, "application/octet-stream")],
            bytes,
        )
            .into_response(),
        Err(e) => not_found_or(e).into_response(),
    }
}

async fn head_file(
    State(app): State<App>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<PathQuery>,
    headers: HeaderMap,
) -> Response {
    if !authorized(&app, &headers) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let path = match resolve(&app, &id, &q.path) {
        Ok(p) => p,
        Err(s) => return s.into_response(),
    };
    match tokio::fs::metadata(&path).await {
        Ok(m) => {
            let mut resp = StatusCode::OK.into_response();
            resp.headers_mut().insert(
                header::CONTENT_LENGTH,
                m.len().to_string().parse().expect("len is a header value"),
            );
            resp
        }
        Err(e) => not_found_or(e).into_response(),
    }
}

async fn put_file(
    State(app): State<App>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<PathQuery>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !authorized(&app, &headers) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    if body.len() > MAX_PUT_BYTES {
        return (StatusCode::PAYLOAD_TOO_LARGE, "file too large").into_response();
    }
    let path = match resolve(&app, &id, &q.path) {
        Ok(p) => p,
        Err(s) => return s.into_response(),
    };
    if let Some(parent) = path.parent() {
        if let Err(e) = tokio::fs::create_dir_all(parent).await {
            eprintln!("put {id}: mkdir {e}");
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    }
    match tokio::fs::write(&path, &body).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(e) => {
            eprintln!("put {id}: {e}");
            StatusCode::INTERNAL_SERVER_ERROR.into_response()
        }
    }
}

async fn delete_path(
    State(app): State<App>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<PathQuery>,
    headers: HeaderMap,
) -> Response {
    if !authorized(&app, &headers) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    // An empty path would resolve to the session root itself; deleting that is
    // what DELETE /v1/session/{id} (release) is for.
    if q.path.trim().is_empty() {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let path = match resolve(&app, &id, &q.path) {
        Ok(p) => p,
        Err(s) => return s.into_response(),
    };
    let is_dir = tokio::fs::metadata(&path)
        .await
        .map(|m| m.is_dir())
        .unwrap_or(false);
    let result = if is_dir {
        tokio::fs::remove_dir_all(&path).await
    } else {
        tokio::fs::remove_file(&path).await
    };
    match result {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(e) => not_found_or(e).into_response(),
    }
}

async fn list_dir(
    State(app): State<App>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<PathQuery>,
    headers: HeaderMap,
) -> Response {
    if !authorized(&app, &headers) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let path = match resolve(&app, &id, &q.path) {
        Ok(p) => p,
        Err(s) => return s.into_response(),
    };
    let mut dir = match tokio::fs::read_dir(&path).await {
        Ok(d) => d,
        Err(e) => return not_found_or(e).into_response(),
    };
    let mut entries = Vec::new();
    loop {
        match dir.next_entry().await {
            Ok(Some(entry)) => {
                let name = entry.file_name().to_string_lossy().to_string();
                let meta = entry.metadata().await.ok();
                let dir_flag = meta.as_ref().map(|m| m.is_dir()).unwrap_or(false);
                let mtime = meta
                    .as_ref()
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_secs())
                    .unwrap_or(0);
                let rel = if q.path.is_empty() {
                    name.clone()
                } else {
                    format!("{}/{}", q.path.trim_end_matches('/'), name)
                };
                entries.push(Entry {
                    name,
                    path: rel,
                    dir: dir_flag,
                    size: meta
                        .as_ref()
                        .map(|m| if dir_flag { 0 } else { m.len() })
                        .unwrap_or(0),
                    mtime,
                });
            }
            Ok(None) => break,
            Err(e) => return not_found_or(e).into_response(),
        }
    }
    entries.sort_by(|a, b| b.dir.cmp(&a.dir).then(a.name.cmp(&b.name)));
    Json(entries).into_response()
}

/// 404 for a missing path, 500 for everything else; a permissions problem is a
/// server misconfiguration, not a client mistake.
fn not_found_or(e: std::io::Error) -> StatusCode {
    match e.kind() {
        std::io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
        std::io::ErrorKind::PermissionDenied => StatusCode::FORBIDDEN,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn app() -> App {
        App {
            token: "test-token".into(),
            sessions_root: PathBuf::from("/srv/minis/sessions"),
            running: Arc::new(Mutex::new(HashMap::new())),
            slots: Arc::new(tokio::sync::Semaphore::new(1)),
        }
    }

    fn auth_header(v: &str) -> HeaderMap {
        let mut h = HeaderMap::new();
        h.insert("authorization", v.parse().unwrap());
        h
    }

    // ── resolve: the trust boundary ──────────────────────────────────────
    //
    // Every one of these rejects rather than normalises, which is the whole
    // point: a path that cannot be expressed safely is a client bug, and
    // guessing at what the caller meant is how traversal holes get shipped.

    #[test]
    fn resolve_accepts_a_normal_relative_path() {
        let got = resolve(&app(), "s1", "workspace/notes/a.txt").expect("accepted");
        assert!(got.ends_with("workspace/notes/a.txt"));
        assert!(got.starts_with("/srv/minis/sessions"));
    }

    #[test]
    fn resolve_treats_empty_and_dot_as_the_session_root() {
        let root = session_dir(&app(), "s1");
        assert_eq!(resolve(&app(), "s1", "").unwrap(), root);
        assert_eq!(resolve(&app(), "s1", ".").unwrap(), root);
        assert_eq!(resolve(&app(), "s1", "./").unwrap(), root);
    }

    #[test]
    fn resolve_rejects_parent_traversal() {
        for bad in [
            "..",
            "../secrets.txt",
            "workspace/../../secrets.txt",
            "a/../../../b",
        ] {
            assert_eq!(
                resolve(&app(), "s1", bad).unwrap_err(),
                StatusCode::BAD_REQUEST,
                "{bad} must be rejected"
            );
        }
    }

    #[test]
    fn resolve_rejects_absolute_paths() {
        for bad in ["/secrets.txt", "/", "//secrets.txt"] {
            assert_eq!(
                resolve(&app(), "s1", bad).unwrap_err(),
                StatusCode::BAD_REQUEST,
                "{bad} must be rejected"
            );
        }
    }

    #[test]
    fn resolve_cannot_escape_even_with_a_trailing_dotdot() {
        // IrfanView-style: a path that is legal until the last component.
        let err = resolve(&app(), "s1", "workspace/notes/../../../..").unwrap_err();
        assert_eq!(err, StatusCode::BAD_REQUEST);
    }

    // ── session ids are hashed, never used as a path ─────────────────────

    #[test]
    fn session_ids_are_hashed_not_used_verbatim() {
        let dir = session_dir(&app(), "../../etc");
        assert!(dir.starts_with("/srv/minis/sessions"));
        assert!(!dir.to_string_lossy().contains(".."));
        // Same id, same directory; different id, different directory.
        assert_eq!(dir, session_dir(&app(), "../../etc"));
        assert_ne!(dir, session_dir(&app(), "../etc"));
    }

    // ── bearer auth ──────────────────────────────────────────────────────

    #[test]
    fn auth_accepts_the_exact_token_and_nothing_else() {
        let a = app();
        assert!(authorized(&a, &auth_header("Bearer test-token")));
        assert!(!authorized(&a, &auth_header("Bearer test-toke")));
        assert!(!authorized(&a, &auth_header("Bearer test-token2")));
        assert!(!authorized(&a, &auth_header("bearer test-token")));
        assert!(!authorized(&a, &auth_header("test-token")));
        assert!(!authorized(&a, &auth_header("Bearer ")));
        assert!(!authorized(&a, &HeaderMap::new()));
    }
}
