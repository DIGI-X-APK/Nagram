# VeloGram local web UI

The Telegram web UI runs on your laptop and talks to the VeloGram API on
the phone. The phone app only serves the API and the small settings panel.

## Run

```bash
python3 velo-web/serve.py
```

Then open <http://localhost:8090>. On first run enter the phone API address
(for example `http://192.168.1.10:9010`); it is saved in `velo-web/.phone`
and reused. `--phone` and `--port` are optional:

```bash
python3 velo-web/serve.py --phone http://192.168.1.10:9010 --port 8090
```

Requirements: Python 3.8+ (standard library only, nothing to install) and
the VeloGram server enabled on the phone (settings panel, MCP server on).

If the phone is unreachable the UI says so immediately and keeps retrying;
it never hangs.

## Layout

- `serve.py` - local server: static files + proxy to the phone API
- `app.html`, `app.css`, `app.js` - the UI

The phone API endpoints used are the same `/api/tg/*` routes that were
previously served from the phone:

- `GET  /api/tg/accounts`
- `GET  /api/tg/avatar?account=&id=`
- `GET  /api/tg/media?account=&chat=&message_id=[&download=1][&thumb=1]`
- `GET  /api/tg/changes?account=&since=&wait=&dialog=` (long-poll)
- `POST /api/tg/tool` `{name, args}`

## Upstream UI

`telegram-tt` (GPL-3.0, <https://github.com/Ajaxy/telegram-tt>) is the chosen
base for the next UI iteration; see `docs/velo29-web-plan.md` for the
measured comparison against `tweb` and the adapter plan. Its license and
copyright notices must be kept when its code is vendored here.
