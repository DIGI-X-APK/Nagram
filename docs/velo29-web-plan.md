# VeloGram web frontend plan (velo29 investigation)

This file records the engineering evidence gathered before replacing the
hand-written `/app` UI with an official Telegram Web frontend. It is not
shipped in the APK.

## 1. Base comparison (measured on shallow clones, `--depth 1`)

| | telegram-tt (Web A) | tweb (Web K) |
|---|---|---|
| `src/` size / files | 36 MB / 3,703 | 66 MB / 5,613 |
| UI layer | `src/components` 15 MB | `src/components` 17 MB |
| Data layer | `src/api` 1.5 MB, 42,664 lines | `src/lib/appManagers` 3.0 MB, 60,308 lines |
| Protocol layer | `src/lib/gramjs` 2.2 MB, 68 files | `src/lib/mtproto` 808 KB, 25 files (584 KB is `schema.ts`) |
| UI→API seam | `callApi()` in `src/api/gramjs/worker/connector.ts:263` | `invokeApi()` in `src/lib/appManagers/apiManager.ts:1144` |
| Distinct TL surface | 541 request constructors, 554 `Api.*` type names | 386 distinct literal method names |
| Build | npm + `vite build`; `dist/` is committed (116 MB) | pnpm 11 + tests + typecheck + `vite build`; `dist/` not committed, `public/` 138 MB |
| License | GPL-3.0 | GPL-3.0 |

Measured facts: 70 files import `api/gramjs` in tt; 62 files import
`@lib/mtproto` in tweb (16 outside tests). `.git`-free clone sizes:
tt 213 MB, tweb 278 MB.

## 2. Decision

**telegram-tt** is the base for the replacement UI.

Reasons, in order of weight:

1. The UI never touches the protocol: the protocol runs in a web worker
   and only `callApi()` crosses the boundary. tweb exports a generic
   `invokeApi(method, params)`, so TL method names leak into 242 files.
2. It ships a complete, offline-capable build, and `npm install && vite
   build` is enough in CI. tweb's `build` script gates on vitest,
   typecheck and a bundle check, and needs a separate 138 MB `public/`
   tree that `vite build` does not copy.
3. Asset/version handling is simpler (committed `dist/`), which makes
   reproducible CI builds realistic.

The known downside is the larger TL surface (541 constructors vs 386
method names). At the adapter boundary only the methods a rendered screen
actually calls need a handler; the full count is the long-term ceiling,
not the first milestone.

## 3. Why it is not in this release

- The built tt bundle is 116 MB (39 MB assets, 25 MB source maps). The
  current APK is ~92 MB; shipping the bundle unpruned is not acceptable.
  A first pass must drop source maps, call/wasm assets and unused
  locales, then ship only what the wired screens use.
- Every UI action must be translated from tt's `Api.*` shapes to the
  phone data API and back. That adapter is the actual project; wiring it
  partly would ship broken screens, which is worse than the current UI.
- The dev container used for this release cannot browser-test. Shipping
  an untested full UI swap would violate the "verify, do not guess" rule.

## 4. Target architecture

```
browser (tt UI, no Telegram connection, no login)
   │  POST /api/tg/tool  +  GET /api/tg/changes (long-poll)
   ▼
VeloMcpServer (NanoHTTPD, 0.0.0.0:9010)
   ├── /mcp        MCP, token, unchanged
   ├── /           settings panel, unchanged
   ├── /app        current hand-written UI (kept until the swap lands)
   └── /api/tg/*   data API → VeloMcpTools.callDataTool → VeloAiTools
                        ↓
                  MessagesController / MessagesStorage / FileLoader
                  (session + local DB + already-downloaded files)
```

Rules this keeps: sessions stay on the phone, the browser never logs in,
the phone screen is never touched, safety locks stay in the tool layer.

## 5. Rust verdict

The bridge stays in Java on the already-shipped NanoHTTPD. Evidence:

- Native build is CMake-driven (`jni/CMakeLists.txt`, targets
  `tmessages.49` and `twidget`, `ndkVersion 27.2.12479018`) and CI has no
  Rust step; `jni/prebuild` ships prebuilt Rust archives instead.
- Adding Rust means either committing multi-MB staticlibs per ABI or
  adding rustup/cargo + NDK cross-compilation to three workflows.
  Estimated +0.5–1 MB compressed per ABI.
- Every Telegram object crossing a Rust→Java boundary is a JNI
  transition; tool execution already happens in Java, so Rust only adds
  hand-offs. The latency is in Telegram I/O, not LAN HTTP parsing.

Rust is the right tool only if a hot path appears later (e.g. a binary
WebSocket fan-out), and that would be a separate, measured decision.

## 6. Next steps

1. Prune a tt production build and measure compressed size.
2. Fork `callApi` behind a flag: one adapter with request/response types
   for chats, messages, media, profiles; no edits inside components.
3. Add a `/web` route next to `/app`, keep `/app` until the new UI passes
   the phone/laptop test list.
4. Wire live updates through the existing `/api/tg/changes` long-poll.
