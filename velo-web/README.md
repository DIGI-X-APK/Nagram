# VeloGram local web UI (velo32)

Official telegram-tt UI, served locally on the laptop, talking to the
VeloGram phone API. The phone keeps only the API; no UI assets in the APK.

## Run

```sh
python3 velo-web/serve.py
```

Open http://localhost:8090 and enter the phone address once
(e.g. `192.168.1.10:9010`). It is remembered in `velo-web/.phone`,
reconnects by itself, and shows plainly when the phone is unreachable.
No password — local only.

Mock mode (heavy fake data, no phone, for testing):

```sh
python3 velo-web/serve.py --mock
python3 velo-web/smoke_test.py 8090
```

## How it fits

- `serve.py` — stdlib-only laptop server. Serves pruned `dist/`, injects
  bootstrap (`window.__VELO__` + fake account sessions, slot = account+1),
  translates tt methods (`POST /call`) to the phone contract, streams
  updates (`GET /updates` SSE) and account badges (`GET /badges` SSE).
- Media is served from a second origin (port 8091) so downloads never
  share the browser's ~6-connection pool with text/API calls; Range is
  passed through untouched and responses stream chunk by chunk.
- `adapter/` — staged telegram-tt changes (connector replacement +
  account sidebar) with exact integration steps in `adapter/INTEGRATION.md`.
- `prune_dist.py` — drops sourcemaps + img-apple-160, keeps GPL notices,
  fails if a GramJS worker chunk sneaks back into the bundle.

## License

The UI is telegram-tt (GPL-3.0-or-later); see NOTICE.md. Keep upstream
license/copyright notices in any distribution.
