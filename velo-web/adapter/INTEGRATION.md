# Applying the adapter to telegram-tt @ 37a8b9b

Status: APPLIED and built 2026-12-16 (Danial authorized install/build
after the execution-risk notice). Pruned bundle in ../dist (30.7 MiB),
mock render verified headless (account sidebar + chat list + live SSE).
Extra fixes found while applying, beyond the steps below:
- Main.scss grid needs a real extra column for AccountSidebar
  (auto auto 1fr; folders-visible auto auto auto 1fr; areas shifted),
  else the sidebar auto-places below the fold. Sidebar hidden <926px.
- Bootstrap must be an external same-origin script
  (serve.py /velo-bootstrap.js): tt CSP script-src 'self' blocks inline
  injection, leaving __VELO__ undefined and the sidebar empty.
- serve.py index injection crashed on \uXXXX JSON escapes in re.sub
  replacement (fixed via external script + lambda).
- Adapter lint fixes (eslint/stylelint clean on changed files);
  adapter/ copies are the fixed versions, keep them in sync with tt tree.
- tsc needs --max-old-space-size=4096 in this VM (default 2 GiB OOMs);
  app/node/widget tsconfigs then pass clean.

## 1. Clone (fresh, pinned)

```sh
git clone --depth 1 https://github.com/Ajaxy/telegram-tt.git telegram-tt
cd telegram-tt && git fetch --depth 1 origin 37a8b9b && git checkout 37a8b9b
```

## 2. Replace the connector (the seam)

```sh
cp ../velo-web-new/adapter/connector.ts src/api/gramjs/worker/connector.ts
```

Exports are identical to the original (`initApi, closeApi, reconnectApi,
callApi, callApiLocal, cancelApiProgress, cancelApiProgressMaster,
handleMethodCallback, handleMethodResponse, updateLocalDb,
updateFullLocalDb, setShouldEnableDebugLog`, plus `initApiOnMasterTab`).
Method typing still derives from `methods/types.ts` (type-only import), so
all 769 call sites type-check unchanged and GramJS/methods/apiBuilders
drop out of the bundle. Verify after build: no worker chunk in dist
(`ls dist/assets | grep -i worker` must not show an api/gramjs worker;
widgetSandbox/videoProcessing workers may remain).

## 3. Account sidebar

```sh
cp ../velo-web-new/adapter/AccountSidebar.tsx src/components/main/
cp ../velo-web-new/adapter/AccountSidebar.module.scss src/components/main/
```

In `src/components/main/Main.tsx`: import it and mount immediately before
`<FoldersSidebar ... />` (line ~660):

```tsx
import AccountSidebar from './AccountSidebar';
...
<AccountSidebar />
<FoldersSidebar isMobile={isMobile} isActive={isFoldersSidebarShown} />
```

## 4. Disable websync, service worker, push

- `src/util/websync.ts`: make `forceWebsync` a no-op
  (`export const forceWebsync = (_authed: boolean) => {};` and delete the
  t.me script injection). External leak + pointless locally.
- `src/index.tsx`: remove `import './util/setupServiceWorker';`
  (kills SW registration and push init; stale-bundle pain gone).
- `registerDevice` is already a local no-op in the adapter connector.

## 5. Drop dummy API credentials

- `vite.config.ts` (~line 184): delete the
  `throw new Error('Missing required Telegram API credentials')` block.
- `src/config.ts:39-40`: `TELEGRAM_API_ID/HASH` become unused once the
  connector is replaced; leave the constants (harmless, empty) or set to
  `0` / `''` to avoid touching importers.

## 6. Global-state cache decision: DISABLED

`src/config.ts:47`: `GLOBAL_STATE_CACHE_DISABLED = true`.

Rationale: 125 accounts × per-slot IDB global-state cache (200 chats each)
is unbounded growth on the laptop and a stale-data source; the phone is
the source of truth and the first dialogs page is one local request.
Trade-off: account switch refetches the chat list instead of painting
from cache — acceptable, and it guarantees nothing stale is shown as
fresh. Media cache is unaffected (ids are account-prefixed, see
serve.py header).

## 7. Hide logout

`src/components/left/settings/SettingsHeader.tsx:299`: remove the
`logOut` MenuItem. (Adapter `destroy` is a no-op and bootstrap re-seeds
the session on every load, so logout could never stick anyway; hiding it
avoids confusing Danial. No logout/delete-account is exposed.)

## 8. Build + prune

VM node v24.22.1 is fine; npm 10.9.4 is below engines (`^12`): use
`corepack enable && corepack prepare npm@12 --activate` or
`npm install --ignore-engines`.

```sh
npm install --ignore-engines
npm run build:production # NOT web:release:production (that commits+pushes)
python3 ../velo-web-new/prune_dist.py dist ../velo-web-new/dist
```

Prune drops `*.map` (~31 MiB) and `img-apple-160` (~half the 47.5 MiB
emoji set; 64px set kept), keeps LICENSE/NOTICE files. Expected served
size ~15–25 MiB; initial JS ~1.4 MiB raw.

Then: `python3 velo-web/serve.py --mock` and open http://localhost:8090 —
chat list must render with mock data; then without `--mock`, enter the
phone address once.

## 9. Type check

`npm run check:ts` (per tt AGENTS.md). Known risk spots in connector.ts:
`updateSession`/`requestSync`/`requestReconnectApi` payloads cast `as any`
(check exact ApiUpdate variants), `Deferred` generic inference, and
`AnyToVoidFunction` global type availability. Fix casts to exact types if
tsc complains; do not change behaviour.
