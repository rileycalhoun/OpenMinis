# Code-mode modules

Phase-2 groundwork for Cloudflare-style code mode: the agent writes one ES
module (default-exported async function, top-level await allowed) and imports
capabilities as modules. The runtime is QuickJS in a separate Android process
(integration later); this layer is the module system it will load.

## Imports

Bare `minis:` specifiers only, resolved by the host-side registry
(`ModuleRegistry` / `Specifiers`):

| Specifier | What it is |
|---|---|
| `minis:vm` | Shell + filesystem on the sandboxed VM (`services/sandboxd`) |
| `minis:device` | Phone capabilities (calendar, contacts, browser, notifications, clipboard, location, speech) |
| `minis:connectors/<name>` | One connector, generated from its schema |
| `minis:mcp/<server>` | One MCP server, generated from its tool schemas |

No relative paths, URLs, `node:` imports, or dynamic import outside the
registry. Names are lowercase letters, digits, `-`, `_`. Anything else is
rejected with a clear error before the sandbox sees it. Code mode has no
filesystem of its own; files and shell go through `minis:vm`.

## One schema, two generated artifacts

Each module is a `ModuleSchema` (methods, params, returns, READ/WRITE
classification). `ModuleGenerators` derives both artifacts from it, so they
cannot drift:

- **JS shim** — what the QuickJS module loader returns for the specifier.
  Each export forwards to the one host bridge global:
  `__minisHost.call(specifier, method, args)`, returning a Promise.
- **TypeScript declarations** — what the model is shown. The model writes
  JavaScript against these declarations.

Credentials never enter the sandbox. The host attaches them on its side of
the bridge call, and `GatedHostBridge` runs WRITE methods through an
approval gate before dispatch. Unknown modules/methods are rejected
host-side even if generated code asks for them.

## Built-in modules

`BuiltinModules.vm` mirrors sandboxd's API: `exec`, `signal`, `readFile`,
`writeFile`, `listFiles`, `deleteFile`, `releaseSession`.
`BuiltinModules.device` mirrors the existing native offload handlers.
Definitions only for now — real dispatch lands with the QuickJS integration;
`FakeHostBridge` stands in for tests.

## First connector: GitHub (managed OAuth)

`minis:connectors/github` (`GithubConnectorModule`) is the first connector:
repos/issues/pulls reads, issue/comment/pull-request writes classified WRITE
for approval gating. The module definition is provider-agnostic: whichever
integration platform backs it (managed OAuth, token refresh, API proxy) is an
implementation detail behind the host bridge and is not exposed to agent
code; the specifier stays `minis:connectors/github`. Riley requires managed
OAuth (no registering his own OAuth apps), which rules out
bring-your-own-OAuth-app platforms. Backend locked in 2026-12-07: Pipedream Connect (managed auth with
official OAuth clients, API proxy, remote MCP; free dev tier for solo use).

Dispatch path:

```
code mode -> host bridge -> VM-side connector service
  (holds the Pipedream client credentials)
  -> Pipedream Connect proxy/actions -> GitHub
```

Provider credentials must not live in the Android app or the sandbox; only
the VM-side connector service holds them.

## Still to come (real QuickJS integration)

- QuickJS engine in a `:codemode` process, module loader backed by the
  registry, `__minisHost` binding over Binder.
- Fresh context per run; memory/time/output/concurrency limits; interrupt
  handling and structured errors back to the model.
- Connector/MCP schema ingestion generating `minis:connectors/*` and
  `minis:mcp/*` modules; approval UI for writes.
- Wiring `minis:vm` dispatch to sandboxd and `minis:device` to the offload
  handlers; agent loop emitting code instead of tool calls.
