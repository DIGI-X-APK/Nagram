"use strict";
const $ = id => document.getElementById(id);
const esc = s => String(s == null ? "" : s)
  .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
  .replace(/"/g, "&quot;");
const sleep = ms => new Promise(r => setTimeout(r, ms));

let accounts = [];
let account = -1;              // current web account index
let folders = [];
let folderId = 0;              // 0 all, 1 archived, >1 custom; unreadOnly separate
let unreadOnly = false;
let chats = [];                // chat list items
let chatOffset = 0;
let chatsHasMore = false;
let searching = false;
let currentChat = null;        // {id,title,type,pinned,muted,folder_id,...}
let messages = new Map();      // id -> message
let oldestId = 0;
let hasMoreMsgs = false;
let readMaxAtOpen = 0;
let replyTo = null;            // message object
let editingId = 0;
let changesVersion = -1;
let toastTimer = null;
let loadingOlder = false;
let loadingLive = false;

/* velo29 client-side speed layer:
 * - per account+folder chat cache and per chat message cache, so a
 *   switch or re-open paints immediately and refreshes in background
 * - render signatures: skip the innerHTML rebuild when nothing changed
 * - request sequence numbers: late responses from an abandoned account
 *   or chat are dropped instead of repainting the wrong view
 */
const chatsCache = new Map();   // key: acc|folder|unread -> array
const msgsCache = new Map();    // key: acc|chat -> {list, oldestId, hasMore}
const foldersCache = new Map(); // acc -> folders array
let accountsSig = "";
let chatsSig = "";
let msgsSig = "";
let openSeq = 0;
let liveSeq = 0;
let chatSeq = 0;
let chatsLoading = false;

function cacheChatsPut(key, value) {
  chatsCache.set(key, value);
  if (chatsCache.size > 40) {
    const first = chatsCache.keys().next().value;
    if (first !== key) chatsCache.delete(first);
  }
}

function cacheMsgsPut(key, value) {
  msgsCache.set(key, value);
  if (msgsCache.size > 60) {
    const first = msgsCache.keys().next().value;
    if (first !== key) msgsCache.delete(first);
  }
}

const EMOJIS = ["😀","😁","😂","🤣","😊","😍","😘","😎","🤔","😴","😢","😭","😮","😡","🥰","👍","👎","❤️","🔥","🎉","👏","🙏","💪","👌","🤝","💯","⭐","❌","✅","⬆️","⬇️","↗️","↙️","💬","📷","🎥","🎵","⚡","🌟","🍀","☀️","🌙","💧","🔑","🎁","📌","✏️","🗑️"];
const REACTIONS = ["❤️","👍","🔥","🎉","😂","😮","😢","👏"];

function toast(msg) {
  const t = $("toast");
  t.textContent = msg;
  t.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.add("hidden"), 3200);
}

async function tool(name, args) {
  const body = { name, args: Object.assign({}, args, { account }) };
  const res = await fetch("/api/tg/tool", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body)
  });
  if (res.status === 502) {
    const data = await res.json().catch(() => ({}));
    showBanner(true, data.error || ("Phone unreachable: " + phoneUrl));
  } else {
    showBanner(false);
  }
  const data = await res.json().catch(() => ({ ok: false, error: "bad response" }));
  if (data && data.ok === false) {
    throw new Error(shortErr(data.error || "failed"));
  }
  return data;
}

function shortErr(e) {
  const s = String(e || "");
  // unwrap JSON-string errors like {"ok":false,"error":"..."}
  try {
    const p = JSON.parse(s);
    if (p && p.error) return String(p.error);
  } catch (_) {}
  return s.length > 220 ? s.slice(0, 220) + "…" : s;
}

function initials(name) {
  const parts = String(name || "?").trim().split(/\s+/).filter(Boolean);
  if (!parts.length) return "?";
  return (parts[0][0] + (parts[1] ? parts[1][0] : "")).toUpperCase();
}

function avatarHtml(acc, dialogId, name, small) {
  const ini = esc(initials(name));
  const url = "/api/tg/avatar?account=" + acc + "&id=" + encodeURIComponent(dialogId);
  return '<div class="avatar' + (small ? " small" : "") + '">' + ini +
    '<img loading="lazy" src="' + url + '" alt="" onerror="this.remove()"></div>';
}

function fmtClock(ts) {
  const d = new Date(ts * 1000);
  const now = new Date();
  const sameDay = d.toDateString() === now.toDateString();
  const hh = String(d.getHours()).padStart(2, "0");
  const mm = String(d.getMinutes()).padStart(2, "0");
  if (sameDay) return hh + ":" + mm;
  const yest = new Date(now); yest.setDate(now.getDate() - 1);
  if (d.toDateString() === yest.toDateString()) return "Yesterday";
  return d.getDate() + "." + (d.getMonth() + 1) + "." + d.getFullYear();
}

function fmtDay(ts) {
  const d = new Date(ts * 1000);
  const now = new Date();
  if (d.toDateString() === now.toDateString()) return "Today";
  const yest = new Date(now); yest.setDate(now.getDate() - 1);
  if (d.toDateString() === yest.toDateString()) return "Yesterday";
  const months = ["January","February","March","April","May","June","July","August","September","October","November","December"];
  return d.getDate() + " " + months[d.getMonth()] + " " + d.getFullYear();
}

function fmtSize(bytes) {
  if (!bytes) return "";
  if (bytes < 1024) return bytes + " B";
  if (bytes < 1024 * 1024) return Math.round(bytes / 1024) + " KB";
  return (bytes / 1024 / 1024).toFixed(1) + " MB";
}

function fmtCount(n) {
  if (n == null) return "";
  if (n < 1000) return String(n);
  if (n < 1000000) return (n / 1000).toFixed(n < 10000 ? 1 : 0).replace(/\.0$/, "") + "K";
  return (n / 1000000).toFixed(1).replace(/\.0$/, "") + "M";
}

function linkify(text) {
  return esc(text).replace(/(https?:\/\/[^\s<]+|t\.me\/[^\s<]+)/g,
    u => '<a href="' + (u.startsWith("http") ? u : "https://" + u) +
      '" target="_blank" rel="noopener">' + u + "</a>");
}

/* ================= modal & sheet ================= */
let modalResolve = null;
function showModal(opts) {
  return new Promise(resolve => {
    modalResolve = resolve;
    $("modalTitle").textContent = opts.title || "";
    $("modalText").textContent = opts.text || "";
    $("modalOk").textContent = opts.okLabel || "OK";
    const wrap = $("modalCheckWrap");
    if (opts.checkLabel) {
      wrap.classList.remove("hidden");
      $("modalCheckLabel").textContent = opts.checkLabel;
      $("modalCheck").checked = !!opts.checkDefault;
    } else {
      wrap.classList.add("hidden");
    }
    $("modal").classList.remove("hidden");
  });
}
function closeModal(result) {
  $("modal").classList.add("hidden");
  if (modalResolve) {
    const r = modalResolve;
    modalResolve = null;
    r(result);
  }
}
$("modalOk").addEventListener("click", () =>
  closeModal({ ok: true, checked: $("modalCheck").checked }));
$("modalCancel").addEventListener("click", () => closeModal({ ok: false }));

function openSheet(title, html) {
  $("sheetTitle").textContent = title;
  $("sheetBody").innerHTML = html;
  $("overlay").classList.remove("hidden");
}
function closeSheet() { $("overlay").classList.add("hidden"); }
$("sheetClose").addEventListener("click", closeSheet);
$("overlay").addEventListener("click", ev => {
  if (ev.target === $("overlay")) closeSheet();
});
$("lightboxClose").addEventListener("click", () => $("lightbox").classList.add("hidden"));
$("lightbox").addEventListener("click", ev => {
  if (ev.target === $("lightbox")) $("lightbox").classList.add("hidden");
});

/* ================= accounts ================= */
async function loadAccounts() {
  try {
    const res = await fetch("/api/tg/accounts");
    if (res.status === 502) showBanner(true);
    const data = await res.json();
    accounts = data.accounts || [];
    if (account < 0) {
      const sel = accounts.find(a => a.account === data.selected);
      account = sel ? sel.account : (accounts[0] ? accounts[0].account : 0);
    }
    if (!accounts.some(a => a.account === account) && accounts.length) {
      account = accounts[0].account;
    }
    renderAccounts();
    const cur = accounts.find(a => a.account === account);
    $("curAccName").textContent = cur ? ((cur.flag ? cur.flag + " " : "") + cur.name) : "…";
  } catch (e) {
    toast("accounts load failed");
  }
}

function renderAccounts() {
  const q = ($("accSearch").value || "").toLowerCase();
  const sig = account + "|" + q + "|" + accounts.map(a =>
    a.account + ":" + a.unread + ":" + a.mentions + ":" + a.used + ":" + a.name).join(",");
  if (sig === accountsSig) return;
  accountsSig = sig;
  const list = $("accList");
  list.innerHTML = "";
  const shown = accounts.filter(a => {
    const hay = (a.name + " " + a.phone + " " + a.username + " " + a.country).toLowerCase();
    return !q || hay.includes(q);
  });
  // Grouped by category: Used Accounts first, then by country.
  shown.sort((x, y) =>
    (y.used ? 1 : 0) - (x.used ? 1 : 0) ||
    String(x.country || "").localeCompare(String(y.country || "")) ||
    String(x.name || "").localeCompare(String(y.name || "")));
  let lastGroup = "";
  for (const a of shown) {
    const group = a.used ? "Used Accounts" : (a.country || "Other");
    if (group !== lastGroup) {
      lastGroup = group;
      const head = document.createElement("div");
      head.className = "acc-group";
      head.textContent = (a.flag ? a.flag + " " : "") + group;
      list.appendChild(head);
    }
    const div = document.createElement("div");
    div.className = "acc-item" + (a.account === account ? " active" : "");
    let badges = "";
    if (a.unread > 0) badges += '<span class="badge">' + a.unread + "</span>";
    else if (a.mentions > 0) badges += '<span class="badge mention">@</span>';
    div.innerHTML =
      avatarHtml(a.account, a.id || a.account, a.name) +
      '<div class="meta"><div class="nm">' + (a.flag ? esc(a.flag) + " " : "") +
        esc(a.name || a.phone) +
        (a.used ? ' <span class="star" title="Used Accounts">⭐</span>' : "") +
        "</div><div class=\"ph\">+" + esc(a.phone) +
        (a.username ? " · @" + esc(a.username) : "") + "</div></div>" + badges;
    div.addEventListener("click", () => switchAccount(a.account));
    list.appendChild(div);
  }
}

async function switchAccount(newAccount) {
  if (newAccount === account && currentChat) return;
  account = newAccount;
  changesVersion = -1;
  currentChat = null;
  messages.clear();
  replyTo = null;
  editingId = 0;
  closeSheet();
  hidePicker();
  $("chatMain").classList.add("hidden");
  $("chatEmpty").classList.remove("hidden");
  $("layout").classList.remove("show-chat");
  renderAccounts();
  const cur = accounts.find(a => a.account === account);
  $("curAccName").textContent = cur ? ((cur.flag ? cur.flag + " " : "") + cur.name) : "…";
  // cached folder tabs paint immediately; the refresh runs in parallel
  loadFolders();
  await loadChats(true);
}

/* ================= folders & chat list ================= */
async function loadFolders() {
  const cached = foldersCache.get(account);
  if (cached) {
    folders = cached;
    renderFolderTabs();
  }
  try {
    const data = await tool("manage_folders", { action: "list" });
    folders = data.folders || [];
    foldersCache.set(account, folders);
    renderFolderTabs();
  } catch (e) { /* tabs fall back to All/Unread/Archived */ }
}

function renderFolderTabs() {
  const wrap = $("folderTabs");
  wrap.innerHTML = "";
  const tabs = [
    { id: "all", label: "All" },
    { id: "unread", label: "Unread" },
    ...folders.filter(f => f.id !== 0).map(f => ({ id: "f" + f.id, label: f.name, folder: f.id })),
    { id: "archived", label: "Archived", folder: 1 }
  ];
  for (const t of tabs) {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "folder-tab";
    b.textContent = t.label;
    const active = t.id === "all" ? (!unreadOnly && folderId === 0)
      : t.id === "unread" ? unreadOnly
      : (!unreadOnly && folderId === t.folder);
    if (active) b.classList.add("active");
    b.addEventListener("click", () => {
      if (t.id === "unread") { unreadOnly = true; }
      else { unreadOnly = false; folderId = t.folder || 0; }
      renderFolderTabs();
      loadChats(true);
    });
    wrap.appendChild(b);
  }
  const add = document.createElement("button");
  add.type = "button";
  add.className = "folder-tab";
  add.textContent = "+ Folder";
  add.title = "New folder";
  add.addEventListener("click", async () => {
    const name = prompt("Folder name");
    if (!name || !name.trim()) return;
    try {
      await tool("manage_folders", { action: "create", folder_name: name.trim() });
      await loadFolders();
      toast("folder created");
    } catch (e) { toast(e.message); }
  });
  wrap.appendChild(add);
}

const KIND_LABELS = {
  photo: "Photo", video: "Video", voice: "Voice message", audio: "Audio",
  file: "File", sticker: "Sticker", gif: "GIF", location: "Location",
  contact: "Contact", poll: "Poll", webpage: "Link", game: "Game", media: "Media"
};

async function loadChats(reset) {
  const key = account + "|" + (unreadOnly ? 1 : 0) + "|" + folderId;
  const seq = ++chatSeq;
  if (reset) {
    chatOffset = 0;
    searching = false;
    chatsLoading = true;
    $("chatSearch").value = "";
    const cached = chatsCache.get(key);
    chats = cached ? cached.slice() : [];
    renderChats();
  }
  const requestOffset = reset ? 0 : chatOffset;
  try {
    const data = await tool("list_chats", {
      folder_id: folderId, unread_only: unreadOnly,
      offset: requestOffset, limit: 50
    });
    if (seq !== chatSeq) return;   // account/folder changed meanwhile
    chatsLoading = false;
    const items = data.dialogs || [];
    if (reset) chats = items;
    else {
      const seen = new Set(chats.map(c => c.id));
      for (const it of items) if (!seen.has(it.id)) chats.push(it);
    }
    chatOffset = requestOffset + items.length;
    chatsHasMore = !!data.has_more;
    cacheChatsPut(key, chats.slice());
    renderChats();
  } catch (e) {
    chatsLoading = false;
    renderChats();
    if (reset && !chats.length) toast("chats load failed: " + e.message);
  }
}

function chatPreview(c) {
  let pre = "";
  if (c.preview_outgoing && c.type !== "channel") pre = "You: ";
  else if (c.preview_sender && (c.type === "group" || c.type === "supergroup")) {
    pre = c.preview_sender + ": ";
  }
  let body = c.preview_text || "";
  if (!body && c.preview_kind) body = "[" + (KIND_LABELS[c.preview_kind] || "Media") + "]";
  return pre + body;
}

function renderChats() {
  const list = $("chatList");
  const sig = account + "|" + (currentChat ? currentChat.id : 0) + "|" +
    (chatsLoading ? 1 : 0) + "|" +
    chats.map(c => c.id + ":" + c.unread + ":" + c.unread_mentions +
      ":" + c.last_message_date + ":" + (c.preview_text || "") +
      ":" + c.pinned + ":" + c.muted).join(",");
  if (sig === chatsSig) return;
  chatsSig = sig;
  if (!chats.length) {
    list.innerHTML = '<div class="chat-loading">' +
      (chatsLoading ? "Loading chats…" : "No chats") + "</div>";
    return;
  }
  const scrollTop = list.scrollTop;
  list.innerHTML = "";
  const now = Math.floor(Date.now() / 1000);
  for (const c of chats) {
    const div = document.createElement("div");
    div.className = "chat-item" + (currentChat && currentChat.id === c.id ? " active" : "");
    let badges = "";
    if (c.unread > 0) {
      badges += '<span class="badge' + (c.muted ? " muted-badge" : "") + '">' + c.unread + "</span>";
    } else if (c.unread_mentions > 0) {
      badges += '<span class="badge mention">@ ' + c.unread_mentions + "</span>";
    }
    const online = c.online_expires && c.online_expires > now;
    div.innerHTML =
      '<div class="avatar-wrap">' + avatarHtml(account, c.id, c.title) +
        (online ? '<span class="online-dot"></span>' : "") + "</div>" +
      '<div class="meta"><div class="nm">' + esc(c.title) +
        (c.pinned ? ' <span class="pin-ic" title="Pinned">📌</span>' : "") +
        (c.muted ? ' <span class="mute-ic" title="Muted">🔕</span>' : "") +
        "</div><div class=\"pv\">" + esc(chatPreview(c)) + "</div></div>" +
      '<div class="right"><span class="tm' + (c.unread > 0 ? " unread" : "") + '">' +
        esc(fmtClock(c.last_message_date || 0)) + "</span>" + badges + "</div>";
    div.addEventListener("click", () => openChat(c));
    list.appendChild(div);
  }
  list.scrollTop = scrollTop;
}

$("chatList").addEventListener("scroll", () => {
  const el = $("chatList");
  if (!searching && chatsHasMore &&
      el.scrollTop + el.clientHeight > el.scrollHeight - 240) {
    loadChats(false);
  }
});

let searchTimer = null;
$("chatSearch").addEventListener("input", () => {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(async () => {
    const q = $("chatSearch").value.trim();
    if (!q) { searching = false; await loadChats(true); return; }
    try {
      const data = await tool("search_chats", { query: q });
      searching = true;
      chats = (data.chats || []).map(c => ({
        id: c.id, title: c.title, type: c.type, unread: c.unread || 0,
        last_message_date: 0, preview_text: c.username ? "@" + c.username : ""
      }));
      renderChats();
    } catch (e) { toast(e.message); }
  }, 300);
});

/* ================= chat view ================= */
function mediaUrl(msg, download, thumb) {
  return "/api/tg/media?account=" + account + "&chat=" +
    encodeURIComponent(currentChat.id) + "&message_id=" + msg.id +
    (download ? "&download=1" : "") + (thumb ? "&thumb=1" : "");
}

/* velo30: the phone may still be downloading a file when the browser asks
 * (the server answers 202 in that case), so retry a few times instead of
 * leaving a broken box. */
function retryMedia(el, left) {
  const n = Number(el.dataset.r || 0) + 1;
  if (n > 5) {
    el.style.opacity = "0.4";
    return;
  }
  el.dataset.r = n;
  const base = el.dataset.src || el.src;
  el.dataset.src = base;
  setTimeout(() => {
    if (el.tagName === "VIDEO") el.src = base;
    else el.src = base + "&r=" + n;
  }, 1500 * n);
}


async function openChat(item) {
  const seq = ++openSeq;
  currentChat = Object.assign({}, item);
  const key = account + "|" + item.id;
  const cached = msgsCache.get(key);
  messages = new Map(cached ? cached.list.map(m => [m.id, m]) : []);
  replyTo = null;
  editingId = 0;
  updateReplyBar();
  updateEditBar();
  hidePicker();
  readMaxAtOpen = item.read_max_id || 0;
  oldestId = cached ? cached.oldestId : 0;
  hasMoreMsgs = cached ? cached.hasMore : false;
  $("chatEmpty").classList.add("hidden");
  $("chatMain").classList.remove("hidden");
  $("layout").classList.add("show-chat");
  renderChats();
  renderHead(item.title, item.type, null);
  $("headAvatarWrap").innerHTML =
    '<div class="avatar-wrap">' + avatarHtml(account, item.id, item.title, true) + "</div>";
  if (cached) {
    renderMessages(true);   // instant paint, refresh below
  }
  try {
    const data = await tool("read_messages", { chat: String(item.id), limit: 50 });
    if (seq !== openSeq) return;   // user already moved on
    const list = data.messages || [];
    messages = new Map(list.map(m => [m.id, m]));
    oldestId = data.oldest_id || 0;
    hasMoreMsgs = !!data.has_more;
    cacheMsgsPut(key, { list, oldestId, hasMore: hasMoreMsgs });
    renderMessages(true);
    if (item.type === "bot" && messages.size === 0) renderBotStart();
  } catch (e) {
    if (seq === openSeq) {
      messages = new Map();
      msgsSig = "";
      renderMessages(true);
      toast(e.message);
    }
  }
  if (seq !== openSeq) return;
  // server-verified read marking, off the critical path
  tool("mark_read", { chat: String(item.id) }).then(() => {
    const row = chats.find(c => c.id === item.id);
    if (row) { row.unread = 0; row.unread_mentions = 0; }
    if (currentChat) currentChat.unread = 0;
    renderChats();
  }).catch(() => { /* read marking is best-effort */ });
  refreshHeadInfo();
}

function renderHead(title, type, info) {
  $("headTitle").textContent = title || "";
  let sub = "";
  if (info) {
    if (info.members) sub = info.members + " members";
    else if (info.status) sub = info.status;
    else if (info.bot_active_users) sub = info.bot_active_users + " users";
  }
  if (!sub) sub = { user: "", bot: "bot", group: "group", supergroup: "group",
    channel: "channel", monoforum: "direct messages", saved: "Saved Messages" }[type] || "";
  $("headSub").textContent = sub;
}

async function refreshHeadInfo() {
  if (!currentChat) return;
  try {
    const info = await tool("chat_info", { chat: String(currentChat.id) });
    if (currentChat) renderHead(currentChat.title, currentChat.type, info);
    if (info && info.title) {
      currentChat.title = info.title;
      $("headTitle").textContent = info.title;
    }
  } catch (e) { /* header subtitle is best-effort */ }
}

function mergeMessages(list, replace) {
  if (replace) messages.clear();
  for (const m of list) messages.set(m.id, m);
}

async function loadOlder() {
  if (loadingOlder || !hasMoreMsgs || !currentChat) return;
  loadingOlder = true;
  const box = $("messages");
  const prevHeight = box.scrollHeight;
  const prevTop = box.scrollTop;
  try {
    const data = await tool("read_messages", {
      chat: String(currentChat.id), limit: 50, before_id: oldestId
    });
    mergeMessages(data.messages || [], false);
    oldestId = data.oldest_id || oldestId;
    hasMoreMsgs = !!data.has_more;
    renderMessages(false);
    box.scrollTop = prevTop + (box.scrollHeight - prevHeight);
  } catch (e) {
    toast(e.message);
  }
  loadingOlder = false;
}

$("messages").addEventListener("scroll", () => {
  if ($("messages").scrollTop < 90) loadOlder();
});

function messageHtml(m) {
  const out = !!m.outgoing;
  let h = '<div class="msg ' + (out ? "out" : "in") + '" data-mid="' + m.id + '">';
  h += '<div class="msg-actions">' +
    '<button type="button" data-act="reply">Reply</button>' +
    '<button type="button" data-act="react">React</button>' +
    (out ? '<button type="button" data-act="edit">Edit</button>' : "") +
    '<button type="button" data-act="forward">Forward</button>' +
    (out ? '<button type="button" data-act="delete" class="dng">Delete</button>' : "") +
    "</div>";
  h += '<div class="bubble">';
  if (m.forwarded_from) {
    const from = m.forwarded_from.from_name ||
      (m.forwarded_from.from_id ? "chat " + m.forwarded_from.from_id : "forwarded");
    h += '<div class="fwd-line">Forwarded from <b>' + esc(from) + "</b></div>";
  }
  if (!out && m.from && currentChat &&
      (currentChat.type === "group" || currentChat.type === "supergroup")) {
    h += '<div class="msg-sender">' + esc(m.from) + "</div>";
  }
  if (m.reply_to_id) {
    const q = m.reply_quote || m.reply_to_text || "";
    const qt = m.reply_to_text || "";
    h += '<div class="reply-quote" data-replyto="' + m.reply_to_id + '">' +
      (qt ? '<div class="rq-t">' + esc(qt.slice(0, 60)) + "</div>" : "") +
      esc(String(q).slice(0, 120)) + "</div>";
  }
  h += mediaHtml(m);
  if (m.text) h += '<div class="msg-text">' + linkify(m.text) + "</div>";
  if (m.buttons && m.buttons.length) {
    h += '<div class="msg-btns">';
    for (const b of m.buttons) {
      if (b.type === "url") {
        h += '<a class="inline-btn url-btn" href="' + esc(b.url) +
          '" target="_blank" rel="noopener">' + esc(b.text) + "</a>";
      } else if (b.type === "webview") {
        h += '<a class="inline-btn url-btn" href="' + esc(b.url) +
          '" target="_blank" rel="noopener">' + esc(b.text) + "</a>";
      } else {
        h += '<button type="button" class="inline-btn" data-btn="' +
          b.index + '">' + esc(b.text) + "</button>";
      }
    }
    h += "</div>";
  }
  if (m.reactions && m.reactions.length) {
    h += '<div class="reactions">';
    for (const r of m.reactions) {
      const label = r.emoji || "⭐";
      h += '<button type="button" class="reaction' +
        (r.chosen_by_me ? " chosen" : "") + '" data-emoji="' +
        esc(r.emoji || "") + '">' + esc(label) + " " + r.count + "</button>";
    }
    h += "</div>";
  }
  h += '<div class="msg-foot">';
  if (m.views || m.forwards) {
    h += '<span class="channels-stats">' +
      (m.views ? "<span>👁 " + fmtCount(m.views) + "</span>" : "") +
      (m.forwards ? "<span>↗ " + fmtCount(m.forwards) + "</span>" : "") +
      "</span>";
  }
  if (m.edited) h += "<span>edited</span>";
  h += "<span>" + fmtClock(m.date || 0) + (out ? " ✓" : "") + "</span>";
  h += "</div></div></div>";
  return h;
}

function mediaHtml(m) {
  const md = m.media;
  if (!md) return "";
  const url = mediaUrl(m);
  const thumbUrl = mediaUrl(m, false, true);
  const kind = md.kind || "media";
  if (kind === "photo") {
    return '<div class="msg-media"><img loading="lazy" src="' + url +
      '" data-src="' + url + '" data-full="1" alt="Photo" onerror="retryMedia(this)"></div>';
  }
  if (kind === "video") {
    return '<div class="msg-media"><video controls preload="none" poster="' +
      thumbUrl + '" src="' + url + '" onerror="retryMedia(this)"></video></div>';
  }
  if (kind === "gif") {
    if (md.mime && md.mime.indexOf("video/") === 0) {
      return '<div class="msg-media"><video autoplay loop muted playsinline src="' +
        url + '" onerror="retryMedia(this)"></video></div>';
    }
    return '<div class="msg-media"><img loading="lazy" src="' + url +
      '" data-src="' + url + '" alt="GIF" onerror="retryMedia(this)"></div>';
  }
  if (kind === "sticker") {
    if (md.mime && md.mime.includes("tgsticker")) {
      return '<div class="msg-media">[Sticker ' + esc(md.description || "") + "]</div>";
    }
    return '<div class="msg-media"><img loading="lazy" src="' + url +
      '" data-src="' + url + '" style="max-width:180px" alt="Sticker" onerror="retryMedia(this)"></div>';
  }
  if (kind === "voice" || kind === "audio") {
    return '<div class="msg-media"><audio controls preload="metadata" src="' +
      url + '"></audio></div>';
  }
  if (kind === "poll") {
    return '<div class="poll-box"><div class="pq">' +
      esc(md.question || "Poll") + '</div><div class="ps">Poll</div></div>';
  }
  if (kind === "location") {
    const qu = "https://www.openstreetmap.org/?mlat=" + md.lat + "&mlon=" + md.lon;
    return '<div class="poll-box"><div class="pq">📍 Location</div><div class="ps">' +
      '<a href="' + qu + '" target="_blank" rel="noopener">' +
      esc(md.lat) + ", " + esc(md.lon) + "</a></div></div>";
  }
  if (kind === "contact") {
    return '<div class="poll-box"><div class="pq">' + esc(md.name || "Contact") +
      '</div><div class="ps">' + esc(md.phone || "") + "</div></div>";
  }
  const label = md.description || (KIND_LABELS[kind] || "File");
  return '<div class="msg-media"><div class="file-card">' +
    '<div class="fc-ic">FILE</div><div class="fc-meta"><div class="fc-name">' +
    esc(label) + '</div><div class="fc-sub">' + esc(kind) +
    (md.size_bytes ? " · " + fmtSize(md.size_bytes) : "") +
    (md.duration_seconds ? " · " + md.duration_seconds + "s" : "") +
    '</div></div><a class="btn small" href="' + url +
    '&download=1" target="_blank" rel="noopener">Download</a></div></div>';
}

function renderMessages(toBottom) {
  const box = $("messages");
  const wasNearBottom =
    box.scrollHeight - box.scrollTop - box.clientHeight < 160;
  const sorted = [...messages.values()].sort((a, b) => a.id - b.id);
  const sig = (currentChat ? currentChat.id : 0) + "|" + account + "|" + readMaxAtOpen + "|" +
    sorted.map(m => m.id + ":" + (m.edit_date || 0) + ":" +
      (m.text || "").length + ":" +
      (m.reactions || []).map(r => r.count).join("")).join(",");
  if (sig === msgsSig && sorted.length) {
    if (toBottom || wasNearBottom) box.scrollTop = box.scrollHeight;
    return;
  }
  msgsSig = sig;
  let h = "";
  let lastDay = "";
  let unreadMarked = false;
  for (const m of sorted) {
    const day = fmtDay(m.date || 0);
    if (day !== lastDay) {
      h += '<div class="date-sep">' + esc(day) + "</div>";
      lastDay = day;
    }
    if (!unreadMarked && readMaxAtOpen > 0 && m.id > readMaxAtOpen && !m.outgoing) {
      h += '<div class="unread-sep">Unread</div>';
      unreadMarked = true;
    }
    h += messageHtml(m);
  }
  box.innerHTML = h || '<div class="date-sep">No messages</div>';
  if (toBottom || wasNearBottom) box.scrollTop = box.scrollHeight;
}

function renderBotStart() {
  const box = $("messages");
  box.innerHTML = '<div style="align-self:center;margin-top:30px">' +
    '<button class="btn primary" id="botStartBtn" type="button">Start</button></div>';
  const btn = $("botStartBtn");
  if (btn) {
    btn.addEventListener("click", async () => {
      try {
        await tool("start_bot", { username: currentChat.username || String(currentChat.id) });
        await openChat(currentChat);
      } catch (e) { toast(e.message); }
    });
  }
}

/* message clicks: buttons, reactions, actions, media open */
$("messages").addEventListener("click", async ev => {
  const msgEl = ev.target.closest(".msg");
  const btn = ev.target.closest("[data-btn]");
  if (btn && msgEl) {
    const mid = +msgEl.dataset.mid;
    const idx = btn.dataset.btn;
    const m = messages.get(mid);
    const def = m && m.buttons ? m.buttons.find(b => b.index === +idx) : null;
    try {
      const res = await tool("press_button", {
        chat: String(currentChat.id), message_id: mid,
        button: def ? def.text : undefined, button_index: +idx
      });
      const text = res.answer || res.alert || res.message || res.text || "";
      if (text) toast(String(text));
      await refreshOpenMessages();
    } catch (e) { toast(e.message); }
    return;
  }
  const reaction = ev.target.closest(".reaction");
  if (reaction && msgEl) {
    const mid = +msgEl.dataset.mid;
    const m = messages.get(mid);
    const rec = m && m.reactions
      ? m.reactions.find(r => (r.emoji || "") === reaction.dataset.emoji)
      : null;
    try {
      await tool("react", {
        chat: String(currentChat.id), message_id: mid,
        emoji: rec && rec.chosen_by_me ? "" : reaction.dataset.emoji
      });
      await refreshOpenMessages();
    } catch (e) { toast(e.message); }
    return;
  }
  const actBtn = ev.target.closest("[data-act]");
  if (actBtn && msgEl) {
    const mid = +msgEl.dataset.mid;
    const m = messages.get(mid);
    handleMessageAction(actBtn.dataset.act, m);
    return;
  }
  const img = ev.target.closest('img[data-full="1"]');
  if (img && msgEl) {
    const m = messages.get(+msgEl.dataset.mid);
    $("lightboxImg").src = mediaUrl(m);
    $("lightboxDownload").href = mediaUrl(m, true);
    $("lightbox").classList.remove("hidden");
  }
});

async function handleMessageAction(act, m) {
  if (!m || !currentChat) return;
  if (act === "reply") {
    replyTo = m;
    editingId = 0;
    updateReplyBar();
    updateEditBar();
    $("composerText").focus();
  } else if (act === "edit") {
    editingId = m.id;
    replyTo = null;
    $("composerText").value = m.text || "";
    autoGrow();
    updateReplyBar();
    updateEditBar();
    $("composerText").focus();
  } else if (act === "react") {
    openReactionPicker(m);
  } else if (act === "forward") {
    openForwardPicker([m]);
  } else if (act === "delete") {
    const r = await showModal({
      title: "Delete message",
      text: "Delete this message?",
      checkLabel: "Also delete for everyone",
      checkDefault: true, okLabel: "Delete"
    });
    if (!r.ok) return;
    try {
      await tool("delete_messages", {
        chat: String(currentChat.id), message_ids: [m.id],
        revoke: r.checked, confirm: true
      });
      messages.delete(m.id);
      renderMessages(false);
      toast("deleted");
    } catch (e) { toast(e.message); }
  }
}

function openReactionPicker(m) {
  const html = '<div class="emoji-grid">' + REACTIONS.map(e =>
    '<button type="button" data-rx="' + esc(e) + '">' + esc(e) +
    "</button>").join("") + "</div>";
  openSheet("React", html);
  $("sheetBody").querySelectorAll("[data-rx]").forEach(b => {
    b.addEventListener("click", async () => {
      closeSheet();
      try {
        await tool("react", {
          chat: String(currentChat.id), message_id: m.id, emoji: b.dataset.rx
        });
        await refreshOpenMessages();
      } catch (e) { toast(e.message); }
    });
  });
}

async function refreshOpenMessages() {
  if (!currentChat || loadingLive || document.hidden) return;
  loadingLive = true;
  const seq = ++liveSeq;
  const chatId = currentChat.id;
  const key = account + "|" + chatId;
  try {
    const data = await tool("read_messages", { chat: String(chatId), limit: 50 });
    if (seq !== liveSeq || !currentChat || currentChat.id !== chatId) return;
    const fresh = data.messages || [];
    const freshIds = new Set(fresh.map(m => m.id));
    // drop locally-known messages the server no longer returns in this
    // newest page only when they are newer than the page's oldest id
    const pageOldest = Math.min(...[...freshIds], Infinity);
    for (const id of [...messages.keys()]) {
      if (!freshIds.has(id) && id >= pageOldest) messages.delete(id);
    }
    mergeMessages(fresh, false);
    oldestId = Math.min(oldestId || Infinity, data.oldest_id || Infinity);
    if (oldestId === Infinity) oldestId = data.oldest_id || 0;
    hasMoreMsgs = !!data.has_more;
    cacheMsgsPut(key, {
      list: [...messages.values()].sort((a, b) => a.id - b.id),
      oldestId, hasMore: hasMoreMsgs
    });
    renderMessages(false);
  } catch (e) { /* live refresh is best-effort; next wake retries */ }
  if (seq === liveSeq) loadingLive = false;
}

/* ================= composer ================= */
function updateReplyBar() {
  const bar = $("replyBar");
  if (replyTo) {
    bar.classList.remove("hidden");
    const t = (replyTo.text || (replyTo.media ? "[" + (replyTo.media.kind || "media") + "]" : "")).slice(0, 80);
    $("replyText").textContent = "Reply to: " + t;
  } else {
    bar.classList.add("hidden");
  }
}
function updateEditBar() {
  $("editBar").classList.toggle("hidden", !editingId);
  $("sendBtn").textContent = editingId ? "Save" : "Send";
}
$("replyCancel").addEventListener("click", () => { replyTo = null; updateReplyBar(); });
$("editCancel").addEventListener("click", () => {
  editingId = 0; $("composerText").value = ""; updateEditBar();
});

function autoGrow() {
  const ta = $("composerText");
  ta.style.height = "auto";
  ta.style.height = Math.min(130, ta.scrollHeight) + "px";
}
$("composerText").addEventListener("input", autoGrow);
$("composerText").addEventListener("keydown", ev => {
  if (ev.key === "Enter" && !ev.shiftKey) {
    ev.preventDefault();
    sendComposer();
  }
});

async function sendComposer() {
  const text = $("composerText").value;
  if (!text.trim() || !currentChat) return;
  try {
    if (editingId) {
      await tool("edit_message", {
        chat: String(currentChat.id), message_id: editingId, text
      });
      editingId = 0;
      updateEditBar();
    } else {
      const args = { chat: String(currentChat.id), text };
      if (replyTo) args.reply_to = replyTo.id;
      await tool("send_message", args);
      replyTo = null;
      updateReplyBar();
    }
    $("composerText").value = "";
    autoGrow();
    await refreshOpenMessages();
    const box = $("messages");
    box.scrollTop = box.scrollHeight;
  } catch (e) {
    toast(e.message);
  }
}
$("sendBtn").addEventListener("click", sendComposer);

/* formatting toolbar */
function wrapSelection(before, after) {
  const ta = $("composerText");
  const s = ta.selectionStart, e = ta.selectionEnd;
  const sel = ta.value.slice(s, e) || "text";
  ta.value = ta.value.slice(0, s) + before + sel + after + ta.value.slice(e);
  ta.focus();
  ta.selectionStart = s + before.length;
  ta.selectionEnd = ta.selectionStart + sel.length;
  autoGrow();
}
$("fmtBar").addEventListener("click", ev => {
  const b = ev.target.closest("[data-fmt]");
  if (!b) return;
  const f = b.dataset.fmt;
  if (f === "bold") wrapSelection("**", "**");
  else if (f === "italic") wrapSelection("__", "__");
  else if (f === "code") wrapSelection("`", "`");
  else if (f === "strike") wrapSelection("~~", "~~");
  else if (f === "link") {
    const url = prompt("Link URL");
    if (url) wrapSelection("[", "](" + url + ")");
  }
});

/* pickers */
function hidePicker() { $("picker").classList.add("hidden"); $("picker").innerHTML = ""; }
function showPicker(html) {
  const p = $("picker");
  p.innerHTML = html;
  p.classList.remove("hidden");
}
$("emojiBtn").addEventListener("click", () => {
  if (!$("picker").classList.contains("hidden")) { hidePicker(); return; }
  showPicker('<div class="emoji-grid">' + EMOJIS.map(e =>
    '<button type="button" data-emoji="' + esc(e) + '">' + esc(e) +
    "</button>").join("") + "</div>");
  $("picker").querySelectorAll("[data-emoji]").forEach(b => {
    b.addEventListener("click", () => {
      const ta = $("composerText");
      const s = ta.selectionStart;
      ta.value = ta.value.slice(0, s) + b.dataset.emoji + ta.value.slice(s);
      ta.focus(); autoGrow();
    });
  });
});

$("stickerBtn").addEventListener("click", () => {
  if (!$("picker").classList.contains("hidden")) { hidePicker(); return; }
  showPicker(
    '<div class="p-head">' +
    '<button type="button" class="btn small" data-stab="recent">Recent stickers</button>' +
    '<button type="button" class="btn small" data-stab="saved">Saved GIFs</button>' +
    '<input id="gifQuery" type="text" placeholder="Search GIFs">' +
    '<button type="button" class="btn small primary" id="gifSearchBtn">Search</button>' +
    "</div><div id=\"stickerGridWrap\">…</div>");
  $("picker").querySelectorAll("[data-stab]").forEach(b =>
    b.addEventListener("click", () => loadStickers(b.dataset.stab, "")));
  $("gifSearchBtn").addEventListener("click", () =>
    loadStickers("search", $("gifQuery").value.trim()));
  loadStickers("recent", "");
});

async function loadStickers(kind, query) {
  const wrap = $("stickerGridWrap");
  if (!wrap) return;
  wrap.textContent = "loading…";
  try {
    let data;
    if (kind === "recent") data = await tool("list_recent_stickers", { limit: 24 });
    else if (kind === "saved") data = await tool("list_saved_gifs", { limit: 24 });
    else {
      if (!query) { wrap.textContent = "type a search query"; return; }
      data = await tool("search_gifs", { query, limit: 24 });
    }
    const items = data.stickers || data.gifs || [];
    const images = data._images || [];
    if (!items.length) { wrap.textContent = "nothing found"; return; }
    let h = '<div class="sticker-grid">';
    items.forEach((it, i) => {
      const img = images[i];
      const src = img ? "data:" + img.mime + ";base64," + img.data : "";
      h += '<button type="button" data-media="' + esc(it.media_id) +
        '" data-sk="' + (kind === "recent" ? "sticker" : "gif") + '">' +
        (src ? '<img src="' + src + '" alt="">' : esc(it.description || it.media_id)) +
        "</button>";
    });
    h += "</div>";
    wrap.innerHTML = h;
    wrap.querySelectorAll("[data-media]").forEach(b => {
      b.addEventListener("click", async () => {
        try {
          await tool(b.dataset.sk === "sticker" ? "send_sticker" : "send_gif", {
            chat: String(currentChat.id), media_id: b.dataset.media
          });
          hidePicker();
          await refreshOpenMessages();
          const box = $("messages"); box.scrollTop = box.scrollHeight;
        } catch (e) { toast(e.message); }
      });
    });
  } catch (e) {
    wrap.textContent = e.message;
  }
}

/* attach + voice */
$("attachBtn").addEventListener("click", () => $("fileInput").click());
$("fileInput").addEventListener("change", async ev => {
  const file = ev.target.files && ev.target.files[0];
  ev.target.value = "";
  if (!file || !currentChat) return;
  if (file.size > 24 * 1024 * 1024) {
    toast("file is too big (max 24 MB in web panel)");
    return;
  }
  const caption = $("composerText").value.trim();
  try {
    const b64 = await fileToBase64(file);
    if (file.type.startsWith("image/")) {
      await tool("send_photo", {
        chat: String(currentChat.id), data_base64: b64,
        file_name: file.name, caption: caption || undefined
      });
    } else {
      await tool("send_file", {
        chat: String(currentChat.id), data_base64: b64,
        file_name: file.name, caption: caption || undefined
      });
    }
    $("composerText").value = "";
    await refreshOpenMessages();
    const box = $("messages"); box.scrollTop = box.scrollHeight;
  } catch (e) { toast(e.message); }
});

function fileToBase64(file) {
  return new Promise((resolve, reject) => {
    const r = new FileReader();
    r.onload = () => {
      const s = String(r.result);
      const comma = s.indexOf(",");
      resolve(comma >= 0 ? s.slice(comma + 1) : s);
    };
    r.onerror = () => reject(new Error("read failed"));
    r.readAsDataURL(file);
  });
}

let recorder = null;
let recording = false;
async function toggleMic() {
  if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    toast("voice recording needs HTTPS or localhost; attach an audio file instead");
    return;
  }
  if (recording) {
    recorder.stop();
    recording = false;
    $("micBtn").textContent = "Mic";
    return;
  }
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    recorder = new MediaRecorder(stream);
    const chunks = [];
    recorder.ondataavailable = ev => chunks.push(ev.data);
    recorder.onstop = async () => {
      stream.getTracks().forEach(t => t.stop());
      const blob = new Blob(chunks, { type: recorder.mimeType || "audio/ogg" });
      const ext = blob.type.includes("mp4") ? "m4a" : "ogg";
      try {
        const b64 = await fileToBase64(new File([blob], "voice." + ext));
        await tool("send_file", {
          chat: String(currentChat.id), data_base64: b64,
          file_name: "voice." + ext
        });
        await refreshOpenMessages();
      } catch (e) { toast(e.message); }
    };
    recorder.start();
    recording = true;
    $("micBtn").textContent = "Stop";
  } catch (e) {
    toast("microphone blocked");
  }
}
$("micBtn").addEventListener("click", toggleMic);
if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
  $("micBtn").classList.add("hidden");
}

/* ================= forward picker ================= */
async function openForwardPicker(msgs) {
  if (!currentChat) return;
  openSheet("Forward to", '<div id="fwdBody">loading…</div>');
  const body = $("fwdBody");
  let h = '<label class="fl"><input type="checkbox" id="fwdDrop"> Hide original sender</label>' +
    '<input class="fi" id="fwdSearch" type="text" placeholder="Search chats">' +
    '<div id="fwdList"></div>';
  body.innerHTML = h;
  const renderList = async query => {
    const listEl = $("fwdList");
    let targets = [];
    try {
      if (query) {
        const data = await tool("search_chats", { query });
        targets = (data.chats || []).map(c => ({ id: c.id, title: c.title, type: c.type }));
      } else {
        const data = await tool("list_chats", { limit: 30, offset: 0, folder_id: 0 });
        targets = (data.dialogs || []).map(c => ({ id: c.id, title: c.title, type: c.type }));
      }
    } catch (e) { listEl.textContent = e.message; return; }
    let hh = "";
    for (const t of targets) {
      hh += '<div class="result-item"><div class="avatar-wrap">' +
        avatarHtml(account, t.id, t.title, true) +
        '</div><div class="meta"><div class="nm">' + esc(t.title) +
        '</div><div class="sub">' + esc(t.type || "") + "</div></div>" +
        '<button type="button" class="btn small" data-fwd="' + t.id + '">Send</button></div>';
    }
    // other accounts: text messages are copied as new messages there
    const textOnly = msgs.every(m => m.text && !m.media);
    if (textOnly) {
      hh += '<div class="sec">Other accounts (text copy)</div>';
      for (const a of accounts) {
        if (a.account === account) continue;
        hh += '<div class="result-item"><div class="meta"><div class="nm">' +
          esc(a.flag ? a.flag + " " : "") + esc(a.name || a.phone) +
          '</div><div class="sub">pick a chat after choosing the account</div></div>' +
          '<button type="button" class="btn small" data-fwdacc="' + a.account + '">Choose</button></div>';
      }
    }
    listEl.innerHTML = hh || "nothing found";
    listEl.querySelectorAll("[data-fwd]").forEach(b => {
      b.addEventListener("click", async () => {
        const drop = $("fwdDrop").checked;
        try {
          await tool("forward_messages", {
            from_chat: String(currentChat.id), to_chat: b.dataset.fwd,
            message_ids: msgs.map(m => m.id), drop_author: drop
          });
          closeSheet();
          toast("forwarded");
        } catch (e) { toast(e.message); }
      });
    });
    listEl.querySelectorAll("[data-fwdacc]").forEach(b => {
      b.addEventListener("click", async () => {
        const targetAcc = +b.dataset.fwdacc;
        listEl.innerHTML = "loading chats of that account…";
        try {
          const data = await tool("list_chats", {
            limit: 30, offset: 0, folder_id: 0, account: targetAcc
          });
          let hh2 = "";
          for (const t of (data.dialogs || [])) {
            hh2 += '<div class="result-item"><div class="meta"><div class="nm">' +
              esc(t.title) + '</div><div class="sub">' + esc(t.type || "") +
              '</div></div><button type="button" class="btn small" data-copyto="' +
              t.id + '">Send copy</button></div>';
          }
          listEl.innerHTML = hh2 || "no chats";
          listEl.querySelectorAll("[data-copyto]").forEach(cb => {
            cb.addEventListener("click", async () => {
              try {
                for (const m of msgs) {
                  await tool("send_message", {
                    chat: String(cb.dataset.copyto), text: m.text,
                    account: targetAcc
                  });
                }
                closeSheet();
                toast("copied as new messages");
              } catch (e) { toast(e.message); }
            });
          });
        } catch (e) { listEl.textContent = e.message; }
      });
    });
  };
  let timer = null;
  $("fwdSearch").addEventListener("input", ev => {
    clearTimeout(timer);
    timer = setTimeout(() => renderList(ev.target.value.trim()), 300);
  });
  await renderList("");
}

/* ================= header actions / profile ================= */
$("backBtn").addEventListener("click", () => {
  $("layout").classList.remove("show-chat");
});

$("headInfo").addEventListener("click", () => { if (currentChat) openProfile(currentChat.id); });
$("headProfileBtn").addEventListener("click", () => { if (currentChat) openProfile(currentChat.id); });

function isJoinedKnown(c) {
  return c && c.joined !== false;
}

async function openProfile(chatId) {
  openSheet("Profile", "loading…");
  let info;
  try {
    info = await tool("chat_info", { chat: String(chatId) });
  } catch (e) {
    $("sheetBody").textContent = e.message;
    return;
  }
  const c = currentChat && currentChat.id === chatId ? currentChat : null;
  const type = info.type || (c && c.type) || "";
  let h = "";
  h += '<div class="member-item"><div class="avatar-wrap">' +
    avatarHtml(account, chatId, info.title || "Chat") +
    '</div><div class="meta"><div class="nm">' + esc(info.title || "Chat") +
    '</div><div class="sub">' + esc(type) +
    (info.username ? " · @" + esc(info.username) : "") +
    (info.members ? " · " + info.members + " members" : "") +
    (info.verified ? " · verified" : "") +
    (info.premium ? " · premium" : "") +
    (info.scam ? " · SCAM" : "") +
    (info.fake ? " · FAKE" : "") +
    "</div></div></div>";
  h += '<div class="actions">';
  if (c) {
    if (c && c.joined === false && (type === "channel" || type === "group" || type === "supergroup")) {
      h += '<button type="button" class="btn primary" id="pfJoin">Join</button>';
    }
    if (type === "bot") {
      h += '<button type="button" class="btn primary" id="pfStart">Start bot</button>';
    }
    if (type === "group" || type === "supergroup" || type === "channel") {
      h += '<button type="button" class="btn" id="pfMembers">Members</button>';
    }
    if (info.blocked_by_me) {
      h += '<button type="button" class="btn" id="pfBlock">Unblock</button>';
    } else if (type === "user" || type === "bot") {
      h += '<button type="button" class="btn danger" id="pfBlock">Block</button>';
    }
  }
  h += "</div>";

  const skip = new Set(["ok", "id", "title", "type", "has_photo", "status"]);
  const labels = {
    first_name: "First name", last_name: "Last name", usernames: "Usernames",
    phone: "Phone", bio: "About", common_groups_count: "Common groups",
    bot_active_users: "Bot users", bot: "Bot", premium: "Premium",
    verified: "Verified", scam: "Scam", fake: "Fake", restricted: "Restricted",
    support: "Support", contact: "Contact", mutual_contact: "Mutual contact",
    deleted: "Deleted", blocked_by_me: "Blocked by me", members: "Members",
    description: "Description", personal_channel_id: "Personal channel id",
    pinned_msg_id: "Pinned message", ttl_period: "Auto-delete",
    send_paid_messages_stars: "Paid messages (stars)",
    voice_messages_forbidden: "Voice messages forbidden",
    contact_require_premium: "Contact needs Premium",
    phone_calls_available: "Calls", has_scheduled: "Scheduled",
    monoforum: "Direct messages", direct_messages_price_stars: "Direct price (stars)"
  };
  let kv = "";
  for (const [k, v] of Object.entries(info)) {
    if (skip.has(k) || v === null || v === undefined || v === "") continue;
    if (k === "birthday" && typeof v === "object") {
      const parts = [];
      if (v.day && v.month) parts.push(v.day + "." + v.month);
      if (v.year) parts.push(String(v.year));
      if (v.age) parts.push("(" + v.age + ")");
      kv += kvRow("Birthday", parts.join(" "));
      continue;
    }
    if (k === "personal_channel" && typeof v === "object") {
      const t = v.title || "Channel";
      kv += kvRow("Personal channel",
        '<a href="#" id="pfPersonal">' + esc(t) + "</a>" +
        (v.username ? " @" + esc(v.username) : "") +
        (v.members ? " · " + v.members : ""));
      continue;
    }
    if (typeof v === "object") {
      if (Array.isArray(v)) {
        const flat = v.map(x => typeof x === "object"
          ? (x.username || x.text || x.url || JSON.stringify(x))
          : String(x)).join(", ");
        if (flat) kv += kvRow(labels[k] || k, flat);
      }
      continue;
    }
    const label = labels[k] || k.replace(/_/g, " ");
    const val = typeof v === "boolean" ? (v ? "yes" : "no") : String(v);
    kv += kvRow(label, val);
  }
  if (info.linked_group || info.linked_chat) {
    const lg = info.linked_group || info.linked_chat;
    const lid = typeof lg === "object" ? (lg.dialog_id || lg.id) : lg;
    const lt = typeof lg === "object" ? (lg.title || "Linked group") : "Linked group";
    kv += kvRow("Linked group",
      lid ? '<a href="#" id="pfLinked">' + esc(lt) + "</a>" : esc(lt));
  }
  if (kv) h += '<div class="sec">Info</div>' + kv;
  h += '<div id="pfExtra"></div>';
  $("sheetBody").innerHTML = h;

  const bind = (id, fn) => {
    const el = $(id);
    if (el) el.addEventListener("click", fn);
  };
  bind("pfJoin", async () => {
    try {
      await tool("join_chat", { chat: String(chatId) });
      closeSheet();
      if (currentChat && currentChat.id === chatId) currentChat.joined = true;
      await loadChats(true);
      toast("joined");
    } catch (e) { toast(e.message); }
  });
  bind("pfStart", async () => {
    try {
      await tool("start_bot", {
        username: (info.username || String(chatId)).replace(/^@/, "")
      });
      closeSheet();
      if (currentChat) await openChat(currentChat);
    } catch (e) { toast(e.message); }
  });
  bind("pfMembers", () => openMembers(chatId));
  bind("pfBlock", async () => {
    const blocking = !info.blocked_by_me;
    const r = await showModal({
      title: blocking ? "Block user" : "Unblock user",
      text: blocking ? "Block this user?" : "Unblock this user?",
      okLabel: blocking ? "Block" : "Unblock"
    });
    if (!r.ok) return;
    try {
      await tool(blocking ? "block_user" : "unblock_user", {
        chat: String(chatId), confirm: true
      });
      closeSheet();
      toast(blocking ? "blocked" : "unblocked");
    } catch (e) { toast(e.message); }
  });
  bind("pfPersonal", ev => {
    ev.preventDefault();
    const p = info.personal_channel;
    if (p && p.dialog_id) { closeSheet(); openChat({ id: p.dialog_id, title: p.title || "Channel", type: "channel" }); }
  });
  bind("pfLinked", ev => {
    ev.preventDefault();
    const lg = info.linked_group || info.linked_chat;
    const lid = typeof lg === "object" ? (lg.dialog_id || lg.id) : lg;
    if (lid) { closeSheet(); openChat({ id: lid, title: (typeof lg === "object" && lg.title) || "Linked group", type: "supergroup" }); }
  });
}

function kvRow(k, v) {
  return '<div class="kv"><span class="k">' + esc(k) +
    '</span><span class="v">' + v + "</span></div>";
}

async function openMembers(chatId) {
  openSheet("Members",
    '<div class="tabs" id="memTabs">' +
    '<button type="button" class="tab active" data-f="admins">Admins</button>' +
    '<button type="button" class="tab" data-f="recent">Recent</button>' +
    '<button type="button" class="tab" data-f="bots">Bots</button>' +
    '<button type="button" class="tab" data-f="search">Search</button></div>' +
    '<div id="memSearchRow" class="hidden" style="margin-bottom:10px">' +
    '<input class="fi" id="memQuery" type="text" placeholder="Search members"></div>' +
    '<div id="memList">loading…</div>' +
    '<button type="button" class="btn" id="memMore" style="margin-top:10px">Load more</button>');
  let filter = "admins";
  let offset = 0;
  let busy = false;
  const listEl = $("memList");
  async function load(reset) {
    if (busy) return;
    busy = true;
    if (reset) { offset = 0; listEl.innerHTML = "loading…"; }
    try {
      const args = { chat: String(chatId), filter, limit: 100, offset };
      if (filter === "search") args.query = $("memQuery").value.trim();
      const data = await tool("get_members", args);
      const items = data.members || [];
      if (reset) listEl.innerHTML = "";
      if (!items.length && reset) listEl.textContent = "nothing found";
      for (const m of items) {
        const div = document.createElement("div");
        div.className = "member-item";
        div.innerHTML =
          '<div class="avatar-wrap">' + avatarHtml(account, m.user_id, m.name, true) +
          '</div><div class="meta"><div class="nm">' + esc(m.name || m.user_id) +
          (m.verified ? " ✓" : "") + (m.premium ? " ⭐" : "") +
          "</div><div class=\"sub\">" +
          (m.username ? "@" + esc(m.username) + " · " : "") +
          (m.bot ? "bot · " : "") + esc(m.role || "") +
          (m.rank ? " · " + esc(m.rank) : "") +
          "</div></div>" +
          (m.role && m.role !== "member" ? '<span class="role-tag">' + esc(m.role) + "</span>" : "");
        div.addEventListener("click", () => {
          if (m.user_id) { closeSheet(); openChat({ id: m.user_id, title: m.name || "User", type: m.bot ? "bot" : "user" }); }
        });
        listEl.appendChild(div);
      }
      offset += items.length;
      $("memMore").classList.toggle("hidden", items.length < 100);
    } catch (e) {
      if (reset) listEl.textContent = e.message;
      else toast(e.message);
    }
    busy = false;
  }
  $("memTabs").querySelectorAll("[data-f]").forEach(b => {
    b.addEventListener("click", () => {
      $("memTabs").querySelectorAll("[data-f]").forEach(x =>
        x.classList.toggle("active", x === b));
      filter = b.dataset.f;
      $("memSearchRow").classList.toggle("hidden", filter !== "search");
      load(true);
    });
  });
  $("memQuery").addEventListener("keydown", ev => {
    if (ev.key === "Enter") load(true);
  });
  $("memMore").addEventListener("click", () => load(false));
  load(true);
}

/* header menu */
$("headMenuBtn").addEventListener("click", async () => {
  if (!currentChat) return;
  const c = currentChat;
  const type = c.type || "";
  const isGroupish = type === "group" || type === "supergroup" || type === "channel";
  let h = '<div class="menu" style="box-shadow:none;border:0;padding:0">';
  h += '<button type="button" data-m="profile">Profile</button>';
  if (type === "group" || type === "supergroup" || type === "channel") {
    h += '<button type="button" data-m="members">Members</button>';
  }
  h += '<button type="button" data-m="pin">' + (c.pinned ? "Unpin" : "Pin") + "</button>";
  h += '<button type="button" data-m="mute">' + (c.muted ? "Unmute" : "Mute forever") + "</button>";
  h += '<button type="button" data-m="archive">' +
    (c.folder_id === 1 ? "Unarchive" : "Archive") + "</button>";
  h += '<button type="button" data-m="read">Mark as read</button>';
  h += '<button type="button" data-m="folders">Folders…</button>';
  if (type === "user" || type === "bot") {
    h += '<button type="button" data-m="block" class="dng">Block / Unblock</button>';
  }
  if (isGroupish) {
    h += '<button type="button" data-m="leave" class="dng">Leave</button>';
  }
  h += "</div>";
  openSheet(c.title || "Chat", h);
  $("sheetBody").querySelectorAll("[data-m]").forEach(b => {
    b.addEventListener("click", () => headMenuAction(b.dataset.m));
  });
});

async function headMenuAction(act) {
  const c = currentChat;
  if (!c) return;
  const chatArg = String(c.id);
  try {
    if (act === "profile") { openProfile(c.id); return; }
    if (act === "members") { openMembers(c.id); return; }
    closeSheet();
    if (act === "pin") {
      await tool("set_dialog_pin", { chat: chatArg, pinned: !c.pinned });
      c.pinned = !c.pinned;
    } else if (act === "mute") {
      await tool("set_dialog_mute", { chat: chatArg, muted: !c.muted });
      c.muted = !c.muted;
    } else if (act === "archive") {
      const arch = c.folder_id !== 1;
      await tool("set_dialog_archive", { chat: chatArg, archived: arch });
      c.folder_id = arch ? 1 : 0;
      toast(arch ? "archived" : "unarchived");
      if (arch) {
        currentChat = null;
        $("chatMain").classList.add("hidden");
        $("chatEmpty").classList.remove("hidden");
        $("layout").classList.remove("show-chat");
      }
    } else if (act === "read") {
      await tool("mark_read", { chat: chatArg });
      c.unread = 0;
      toast("marked as read");
    } else if (act === "folders") {
      openFoldersMenu(c);
      return;
    } else if (act === "block") {
      const r = await showModal({
        title: "Block / Unblock",
        text: "Toggle block for this user?",
        checkLabel: "Block (uncheck to unblock)",
        checkDefault: true, okLabel: "Apply"
      });
      if (!r.ok) return;
      await tool(r.checked ? "block_user" : "unblock_user", { chat: chatArg, confirm: true });
      toast(r.checked ? "blocked" : "unblocked");
    } else if (act === "leave") {
      const r = await showModal({
        title: "Leave chat",
        text: "Leave \"" + (c.title || "") + "\"?",
        okLabel: "Leave"
      });
      if (!r.ok) return;
      await tool("leave_chat", { chat: chatArg, confirm: true });
      currentChat = null;
      $("chatMain").classList.add("hidden");
      $("chatEmpty").classList.remove("hidden");
      $("layout").classList.remove("show-chat");
      toast("left");
    }
    await loadChats(true);
  } catch (e) {
    toast(e.message);
  }
}

async function openFoldersMenu(c) {
  let h = "";
  for (const f of folders) {
    if (f.id === 0) continue;
    h += '<div class="result-item"><div class="meta"><div class="nm">' +
      esc(f.name) + '</div></div>' +
      '<button type="button" class="btn small" data-fadd="' + f.id + '">Add</button>' +
      '<button type="button" class="btn small" data-frem="' + f.id + '">Remove</button></div>';
  }
  h += '<div class="actions"><button type="button" class="btn" id="fNew">New folder</button></div>';
  openSheet("Folders", h || "no folders");
  $("sheetBody").querySelectorAll("[data-fadd]").forEach(b => {
    b.addEventListener("click", async () => {
      try {
        await tool("manage_folders", { action: "add", folder_id: +b.dataset.fadd, chat: String(c.id) });
        toast("added");
      } catch (e) { toast(e.message); }
    });
  });
  $("sheetBody").querySelectorAll("[data-frem]").forEach(b => {
    b.addEventListener("click", async () => {
      try {
        await tool("manage_folders", { action: "remove", folder_id: +b.dataset.frem, chat: String(c.id) });
        toast("removed");
      } catch (e) { toast(e.message); }
    });
  });
  const nf = $("fNew");
  if (nf) nf.addEventListener("click", async () => {
    const name = prompt("Folder name");
    if (!name || !name.trim()) return;
    try {
      await tool("manage_folders", { action: "create", folder_name: name.trim() });
      await loadFolders();
      openFoldersMenu(c);
    } catch (e) { toast(e.message); }
  });
}

/* ================= global search ================= */
$("globalBtn").addEventListener("click", () => {
  openSheet("Global search",
    '<label class="fl">Query<input class="fi" id="gsQuery" type="text" placeholder="Channel, group, bot or user"></label>' +
    '<label class="fl"><input type="checkbox" id="gsBc"> Channels only</label>' +
    '<label class="fl"><input type="checkbox" id="gsBot"> Bots only</label>' +
    '<div class="actions"><button type="button" class="btn primary" id="gsGo">Search</button></div>' +
    '<div id="gsResults"></div>');
  const run = async () => {
    const q = $("gsQuery").value.trim();
    if (!q) return;
    const out = $("gsResults");
    out.textContent = "searching…";
    try {
      const data = await tool("global_search", {
        query: q, limit: 30,
        broadcasts: $("gsBc").checked, bots: $("gsBot").checked
      });
      const items = data.results || [];
      if (!items.length) { out.textContent = "nothing found"; return; }
      let h = "";
      for (const r of items) {
        const uname = (r.usernames && r.usernames[0]) || r.username || "";
        h += '<div class="result-item"><div class="avatar-wrap">' +
          avatarHtml(account, r.dialog_id, r.title, true) +
          '</div><div class="meta"><div class="nm">' + esc(r.title) +
          (r.verified ? " ✓" : "") + (r.scam ? " · SCAM" : "") +
          '</div><div class="sub">' + esc(r.type || "") +
          (uname ? " · @" + esc(uname) : "") +
          (r.members ? " · " + r.members + " members" : "") +
          (r.joined ? " · joined" : "") +
          "</div></div>" +
          '<button type="button" class="btn small" data-open="' + r.dialog_id +
          '" data-title="' + esc(r.title) + '" data-type="' + esc(r.type || "") +
          '" data-joined="' + (r.joined ? "1" : "0") +
          '" data-uname="' + esc(uname) + '">Open</button>' +
          (!r.joined && (r.type === "channel" || r.type === "group" || r.type === "supergroup")
            ? '<button type="button" class="btn small" data-join="' + esc(uname) +
              '" data-jid="' + r.dialog_id + '">Join</button>' : "") +
          "</div>";
      }
      out.innerHTML = h;
      out.querySelectorAll("[data-open]").forEach(b => {
        b.addEventListener("click", () => {
          closeSheet();
          openChat({
            id: +b.dataset.open, title: b.dataset.title, type: b.dataset.type,
            joined: b.dataset.joined === "1", username: b.dataset.uname,
            unread: 0, read_max_id: 0
          });
        });
      });
      out.querySelectorAll("[data-join]").forEach(b => {
        b.addEventListener("click", async () => {
          try {
            await tool("join_chat", { chat: b.dataset.join || String(b.dataset.jid) });
            toast("joined");
            run();
          } catch (e) { toast(e.message); }
        });
      });
    } catch (e) {
      out.textContent = e.message;
    }
  };
  $("gsGo").addEventListener("click", run);
  $("gsQuery").addEventListener("keydown", ev => {
    if (ev.key === "Enter") run();
  });
  setTimeout(() => $("gsQuery").focus(), 50);
});

/* ================= edit own profile ================= */
$("editProfileBtn").addEventListener("click", async () => {
  const cur = accounts.find(a => a.account === account);
  const nameParts = (cur && cur.name ? cur.name : "").split(" ");
  const first = nameParts[0] || "";
  const last = nameParts.slice(1).join(" ") || "";
  openSheet("Edit profile",
    '<label class="fl">First name<input class="fi" id="epFirst" type="text" value="' + esc(first) + '"></label>' +
    '<label class="fl">Last name<input class="fi" id="epLast" type="text" value="' + esc(last) + '"></label>' +
    '<label class="fl">Username (without @)<input class="fi" id="epUser" type="text" value="' + esc(cur && cur.username ? cur.username : "") + '"></label>' +
    '<label class="fl">Bio<textarea class="fi" id="epBio" rows="3"></textarea></label>' +
    '<label class="fl">Photo<input class="fi" id="epPhoto" type="file" accept="image/*"></label>' +
    '<div class="actions"><button type="button" class="btn primary" id="epSave">Save</button></div>');
  $("epSave").addEventListener("click", async () => {
    const args = { account };
    const fn = $("epFirst").value.trim();
    const ln = $("epLast").value.trim();
    const un = $("epUser").value.trim().replace(/^@/, "");
    const bio = $("epBio").value.trim();
    if (fn || ln) { args.first_name = fn; args.last_name = ln; }
    if (un) args.username = un;
    if (bio) args.bio = bio;
    const photoFile = $("epPhoto").files && $("epPhoto").files[0];
    if (photoFile) {
      args.photo_data_base64 = await fileToBase64(photoFile);
      args.photo_file_name = photoFile.name || "photo.jpg";
    }
    if (!Object.keys(args).some(k => k !== "account")) {
      toast("nothing to save");
      return;
    }
    try {
      const res = await tool("set_profile", args);
      closeSheet();
      toast(res.ok ? "profile saved" : "saved with errors (see results)");
      await loadAccounts();
    } catch (e) { toast(e.message); }
  });
});

/* ================= live updates ================= */
let liveTimer = null;
function scheduleLiveRefresh() {
  if (document.hidden) return;
  clearTimeout(liveTimer);
  liveTimer = setTimeout(() => {
    loadAccounts();
    if (currentChat) refreshOpenMessages();
    if (!searching && $("chatList").scrollTop < 300) loadChats(true);
  }, 600);
}

async function changesLoop() {
  while (true) {
    try {
      const dialog = currentChat ? currentChat.id : 0;
      const url = "/api/tg/changes?account=" + account +
        "&since=" + changesVersion + "&wait=15000&dialog=" + dialog;
      const res = await fetch(url);
      const data = await res.json();
      changesVersion = data.version;
      // typing
      const bar = $("typingBar");
      if (currentChat && data.typing && data.typing.length) {
        bar.textContent = data.typing.join(", ") + " is typing…";
        bar.classList.remove("hidden");
      } else {
        bar.classList.add("hidden");
      }
      if (data.changed) scheduleLiveRefresh();
    } catch (e) {
      if (String(e).includes("502")) {
        showBanner(true);
      }
      await sleep(1500);
    }
  }
}

/* ================= keyboard & init ================= */
$("accSearch").addEventListener("input", renderAccounts);
document.addEventListener("keydown", ev => {
  if (ev.key === "Escape") {
    closeSheet();
    $("lightbox").classList.add("hidden");
    hidePicker();
  }
  if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "k") {
    ev.preventDefault();
    $("chatSearch").focus();
    $("chatSearch").select();
  }
  if ((ev.ctrlKey || ev.metaKey) && /^[1-9]$/.test(ev.key)) {
    ev.preventDefault();
    const idx = +ev.key - 1;
    if (accounts[idx]) switchAccount(accounts[idx].account);
  }
});

/* ================= phone connection ================= */
let phoneUrl = "";
async function initPhone() {
  try {
    const res = await fetch("/api/phone");
    const data = await res.json();
    if (data && data.url) {
      phoneUrl = data.url;
      $("connectModal").classList.add("hidden");
      return true;
    }
  } catch (_) {}
  $("phoneInput").value = "";
  $("connectModal").classList.remove("hidden");
  $("phoneInput").focus();
  return false;
}
async function connectPhone() {
  const url = ($("phoneInput").value || "").trim().replace(/\/+$/, "");
  if (!url) return;
  $("phoneConnect").disabled = true;
  try {
    const res = await fetch("/api/phone", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ url })
    });
    const data = await res.json();
    if (!data.ok) throw new Error(data.error || "connect failed");
    phoneUrl = data.url;
    $("connectModal").classList.add("hidden");
    showBanner(false);
    await loadAccounts();
    await loadFolders();
    await loadChats(true);
    changesLoop();
  } catch (e) {
    toast(e.message);
  }
  $("phoneConnect").disabled = false;
}
$("phoneConnect").addEventListener("click", connectPhone);
$("phoneInput").addEventListener("keydown", ev => {
  if (ev.key === "Enter") connectPhone();
});
function showBanner(show, text) {
  const b = $("connBanner");
  if (show) {
    $("connBannerText").textContent = text || ("Phone unreachable: " + (phoneUrl || "?"));
    b.classList.remove("hidden");
  } else {
    b.classList.add("hidden");
  }
}
$("connRetry").addEventListener("click", async () => {
  if (await initPhone()) {
    showBanner(false);
    loadAccounts();
    loadChats(true);
  }
});
$("connChange").addEventListener("click", () => {
  $("connectModal").classList.remove("hidden");
  $("phoneInput").value = phoneUrl;
  $("phoneInput").focus();
});

(async function init() {
  if (!(await initPhone())) return;
  await loadAccounts();
  await loadFolders();
  await loadChats(true);
  setInterval(loadAccounts, 60000);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) {
      loadAccounts();
      if (currentChat) refreshOpenMessages();
    }
  });
  changesLoop();
})();
