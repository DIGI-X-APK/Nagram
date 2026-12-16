/*
 * VeloGram account sidebar (velo32): mounts next to FoldersSidebar in
 * src/components/main/Main.tsx:
 *   <AccountSidebar />
 *   <FoldersSidebar ... />
 *
 * Lists every phone account from window.__VELO__.accounts, grouped
 * "Used Accounts" first, then by country. Click = full navigation to
 * ?account=N (slot = account index + 1), which is tt's own multi-account
 * switch. Unread badges stream from the laptop server GET /badges (SSE).
 * GPL-3.0-or-later, same as the telegram-tt tree it ships in.
 */

import { memo, useEffect, useMemo, useState } from '@teact';

import { ACCOUNT_SLOT } from '../../util/multiaccount';

import styles from './AccountSidebar.module.scss';

interface VeloAccount {
  account: number;
  user_id: number;
  name?: string;
  phone?: string;
  username?: string;
  flag?: string;
  country?: string;
  used?: boolean;
  unread_total?: number;
  has_photo?: boolean;
}

declare global {
  interface Window {
    __VELO__?: {
      phoneBase: string;
      mediaBase?: string;
      mock?: boolean;
      accounts: VeloAccount[];
    };
  }
}

const CURRENT_ACCOUNT = Math.max(0, (ACCOUNT_SLOT || 1) - 1);

// Avatar bytes come through the media origin as blobs (CSP img-src is
// 'self' blob: data:, so a direct cross-port <img> would be blocked).
const avatarCache = new Map<string, string>();

function useAvatar(account: VeloAccount) {
  const [url, setUrl] = useState<string | undefined>(
    avatarCache.get(String(account.user_id)),
  );
  useEffect(() => {
    if (!account.has_photo || url) return undefined;
    let cancelled = false;
    const mediaBase = window.__VELO__?.mediaBase || '';
    const target = `${mediaBase}/media?account=${account.account}`
      + `&url=${encodeURIComponent(`avatar${account.user_id}?v${account.account}_${account.user_id}`)}`;
    fetch(target)
      .then((r) => (r.ok ? r.blob() : Promise.reject(new Error(String(r.status)))))
      .then((blob) => {
        if (cancelled) return;
        const objectUrl = URL.createObjectURL(blob);
        avatarCache.set(String(account.user_id), objectUrl);
        setUrl(objectUrl);
      })
      .catch(() => undefined);
    return () => {
      cancelled = true;
    };
  }, [account, url]);
  return url;
}

function initials(name?: string) {
  return (name || '?').split(' ').map((p) => p[0]).slice(0, 2).join('').toUpperCase();
}

const AccountRow = memo(({ account, unread }: { account: VeloAccount; unread: number }) => {
  const avatarUrl = useAvatar(account);
  const isCurrent = account.account === CURRENT_ACCOUNT;
  return (
    <button
      type="button"
      className={`${styles.row} ${isCurrent ? styles.current : ''}`}
      title={`${account.name || ''} ${account.phone || ''}`}
      onClick={() => {
        if (isCurrent) return;
        const url = new URL(window.location.href);
        url.searchParams.set('account', String(account.account + 1));
        url.hash = '';
        window.location.href = url.toString();
      }}
    >
      <span className={styles.avatar}>
        {avatarUrl ? <img className={styles.avatarImg} src={avatarUrl} alt="" /> : initials(account.name)}
        {unread > 0 && (
          <span className={styles.badge}>{unread > 999 ? '999+' : unread}</span>
        )}
      </span>
      <span className={styles.meta}>
        <span className={styles.name}>
          {account.flag ? `${account.flag} ` : ''}
          {account.name || account.username || 'Account'}
        </span>
        <span className={styles.phone}>{account.phone || account.username || ''}</span>
      </span>
    </button>
  );
});

const AccountSidebar = () => {
  const accounts = useMemo(() => window.__VELO__?.accounts || [], []);
  const [filter, setFilter] = useState('');
  const [badges, setBadges] = useState<Record<number, number>>(() => {
    const initial: Record<number, number> = {};
    accounts.forEach((a) => {
      initial[a.account] = a.unread_total || 0;
    });
    return initial;
  });

  useEffect(() => {
    const source = new EventSource('/badges');
    source.addEventListener('badges', (event) => {
      try {
        const data = JSON.parse(event.data);
        const next: Record<number, number> = {};
        (data.badges || []).forEach((b: { account: number; unread: number }) => {
          next[b.account] = b.unread;
        });
        setBadges(next);
      } catch (err) {
        // Keep last known badges.
      }
    });
    return () => source.close();
  }, []);

  const groups = useMemo(() => {
    const q = filter.trim().toLowerCase();
    const visible = accounts.filter((a) => !q
      || (a.name || '').toLowerCase().includes(q)
      || (a.phone || '').includes(q)
      || (a.username || '').toLowerCase().includes(q)
      || (a.country || '').toLowerCase().includes(q));
    const used = visible.filter((a) => a.used);
    const byCountry = new Map<string, VeloAccount[]>();
    visible.filter((a) => !a.used).forEach((a) => {
      const key = `${a.flag || ''} ${a.country || 'Other'}`.trim();
      if (!byCountry.has(key)) byCountry.set(key, []);
      byCountry.get(key)!.push(a);
    });
    const result: { title: string; accounts: VeloAccount[] }[] = [];
    if (used.length) result.push({ title: 'Used Accounts', accounts: used });
    [...byCountry.entries()]
      .sort((a, b) => a[0].localeCompare(b[0]))
      .forEach(([title, list]) => result.push({ title, accounts: list }));
    return result;
  }, [accounts, filter]);

  if (!accounts.length) return undefined;

  return (
    <div className={styles.sidebar} id="AccountSidebar">
      <input
        className={styles.filter}
        placeholder="Search accounts…"
        value={filter}
        onInput={(e) => setFilter((e.target as HTMLInputElement).value)}
      />
      <div className={styles.list}>
        {groups.map((group) => (
          <div key={group.title}>
            <div className={styles.groupTitle}>{group.title}</div>
            {group.accounts.map((account) => (
              <AccountRow
                key={account.account}
                account={account}
                unread={badges[account.account] || 0}
              />
            ))}
          </div>
        ))}
      </div>
    </div>
  );
};

export default memo(AccountSidebar);
