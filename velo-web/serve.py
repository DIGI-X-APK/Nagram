#!/usr/bin/env python3
"""
VeloGram local web UI server (velo32).

Runs on the laptop. Serves the pruned official telegram-tt bundle from
./dist, injects the bootstrap (accounts + phone base), and translates
telegram-tt Api method calls (POST /call) to the phone API described in
CONTRACT.md. ALL tt shape translation lives here; the phone stays dumb.

Usage:
    python3 velo-web/serve.py                 # port 8090, media on 8091
    python3 velo-web/serve.py --phone http://192.168.1.10:9010
    python3 velo-web/serve.py --mock          # heavy fake data, no phone

Then open http://localhost:8090 . On first run enter the phone address in
the page; it is remembered in .phone next to this file and reconnects by
itself. No password: local only, by design.

Why two ports: browsers allow ~6 concurrent HTTP/1.1 connections per
origin. Media/avatar traffic on its own origin (port+1) can never queue
text/API commands behind downloads in the browser. The API lane and the
media lane also have separate concurrency caps server-side.

Standard library only. No install, no build.
"""

import argparse
import base64
import gzip
import hashlib
import io
import json
import mimetypes
import os
import random
import re
import struct
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.dirname(os.path.abspath(__file__))
DIST = os.path.join(ROOT, "dist")
PHONE_FILE = os.path.join(ROOT, ".phone")

# --------------------------------------------------------------------------
# Phone address persistence / normalization
# --------------------------------------------------------------------------

def read_phone():
    try:
        with open(PHONE_FILE, "r", encoding="utf-8") as f:
            return f.read().strip().rstrip("/")
    except OSError:
        return ""


def write_phone(url):
    with open(PHONE_FILE, "w", encoding="utf-8") as f:
        f.write(url.rstrip("/") + "\n")


def normalize_phone(raw):
    """Accept '192.168.1.10', '192.168.1.10:9010', 'http://host' etc."""
    s = (raw or "").strip().rstrip("/")
    if not s:
        return ""
    if "://" not in s:
        s = "http://" + s
    parts = urllib.parse.urlsplit(s)
    host = parts.hostname or ""
    if not host:
        return ""
    port = parts.port or 9010
    return "%s://%s:%d" % (parts.scheme or "http", host, port)


# --------------------------------------------------------------------------
# Backend: real phone (urllib) or mock. One interface:
#   request(method, path, params, json_body, files, timeout, range_header)
#     -> (status, headers_dict, body_bytes)   for JSON/small responses
#   open_stream(path, params, range_header) -> (status, headers, fileobj)
# --------------------------------------------------------------------------

class PhoneError(Exception):
    def __init__(self, message, status=502):
        super().__init__(message)
        self.status = status


class RealPhone:
    def __init__(self, base_getter):
        self.base_getter = base_getter

    def base(self):
        b = self.base_getter()
        if not b:
            raise PhoneError("no phone address yet: open the page and enter it", 428)
        return b

    def _url(self, path, params):
        url = self.base() + path
        if params:
            clean = {k: v for k, v in params.items() if v is not None}
            if clean:
                url += "?" + urllib.parse.urlencode(clean)
        return url

    def request(self, method, path, params=None, json_body=None, files=None,
                timeout=25, range_header=None):
        url = self._url(path, params)
        headers = {"Accept": "application/json"}
        data = None
        if files:
            boundary = "----velo" + hashlib.md5(os.urandom(8)).hexdigest()
            buf = io.BytesIO()
            for k, v in (json_body or {}).items():
                if v is None:
                    continue
                buf.write(("--%s\r\nContent-Disposition: form-data; "
                           "name=\"%s\"\r\n\r\n%s\r\n" % (boundary, k, v)).encode())
            for k, (filename, content, ctype) in files.items():
                buf.write(("--%s\r\nContent-Disposition: form-data; "
                           "name=\"%s\"; filename=\"%s\"\r\n"
                           "Content-Type: %s\r\n\r\n"
                           % (boundary, k, filename, ctype)).encode())
                buf.write(content)
                buf.write(b"\r\n")
            buf.write(("--%s--\r\n" % boundary).encode())
            data = buf.getvalue()
            headers["Content-Type"] = "multipart/form-data; boundary=" + boundary
        elif json_body is not None:
            data = json.dumps(json_body).encode()
            headers["Content-Type"] = "application/json"
        if range_header:
            headers["Range"] = range_header
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.status, dict(r.headers), r.read()
        except urllib.error.HTTPError as e:
            return e.code, dict(e.headers), e.read()
        except (urllib.error.URLError, OSError) as e:
            raise PhoneError("phone unreachable at %s (%s)"
                             % (self.base(), getattr(e, "reason", e)))

    def open_stream(self, path, params=None, range_header=None):
        url = self._url(path, params)
        headers = {"Accept-Encoding": "identity"}
        if range_header:
            headers["Range"] = range_header
        req = urllib.request.Request(url, headers=headers, method="GET")
        try:
            r = urllib.request.urlopen(req, timeout=30)
            return r.status, dict(r.headers), r
        except urllib.error.HTTPError as e:
            return e.code, dict(e.headers), e
        except (urllib.error.URLError, OSError) as e:
            raise PhoneError("phone unreachable at %s (%s)"
                             % (self.base(), getattr(e, "reason", e)))

    def json(self, method, path, params=None, json_body=None, files=None, timeout=25):
        status, _h, body = self.request(method, path, params, json_body, files, timeout)
        try:
            data = json.loads(body or b"{}")
        except ValueError:
            raise PhoneError("phone returned non-JSON for %s (HTTP %d)" % (path, status))
        if status >= 400:
            raise PhoneError(str(data.get("error") or ("phone HTTP %d" % status)), status)
        return data


# --------------------------------------------------------------------------
# Mock phone: heavy fake data implementing CONTRACT phone shapes internally.
# 125 accounts, ~90 dialogs each, 240 messages per chat on demand, media
# placeholders, live change events. Deterministic per account/chat.
# --------------------------------------------------------------------------

COUNTRIES = [
    ("Iran", "🇮🇷", "+98"), ("United Kingdom", "🇬🇧", "+44"),
    ("Sweden", "🇸🇪", "+46"), ("Netherlands", "🇳🇱", "+31"),
    ("United States", "🇺🇸", "+1"), ("Germany", "🇩🇪", "+49"),
]
FIRST = ["Danial", "Sara", "Ali", "Maryam", "Reza", "Fatemeh", "Amir", "Zahra",
         "Hossein", "Narges", "Mehdi", "Leila", "Karim", "Anna", "John", "Emma",
         "Lars", "Sofia", "Pieter", "Eva", "Hans", "Julia", "Omar", "Layla"]
LAST = ["Pahlavan", "Ahmadi", "Karimi", "Hosseini", "Mohammadi", "Smith",
        "Johnson", "Andersson", "de Vries", "Mueller", "Brown", "Taylor"]
CHAT_TITLES = ["Family", "Shop orders", "FaniNam dev", "VeloGram channel",
               "Mashhad news", "Crypto signals", "Football fans", "University",
               "Work group", "Old friends", "Tech daily", "Movies club",
               "Support Bot", "Weather Bot", "Music Bot", "Games Bot",
               "بازار مشهد", "گروه خانواده", "اخبار روز", "برنامه‌نویسی"]
TEXTS = ["سلام! چطوری؟", "Hello, how are you?", "Did you see the update?",
         "فایل رو فرستادم، چک کن", "Meeting at 5, don't be late",
         "این خیلی خوبه 😄", "Check this link https://example.com/page",
         "**Important** read this", "Ok, done ✅", "قیمت جدید رو دیدی؟",
         "Voice message below", "Photo from yesterday", "LOL 😂😂",
         "فردا میام مغازه", "The build is green now", "Ping me when free"]


def _png(width, height, rgb):
    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xffffffff)
    raw = b"".join(b"\x00" + bytes(rgb) * width for _ in range(height))
    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw))
            + chunk(b"IEND", b""))


class MockPhone:
    """Implements the CONTRACT phone API in-process for smoke tests."""

    def __init__(self):
        self.lock = threading.Lock()
        self.seq = 0
        self.events = []            # global change log
        self.sent = {}              # (account, chat) -> [message]
        self.flags = {}             # (account, chat) -> {pinned, archived, muted, unread_mark}
        self.drafts = {}            # (account, chat) -> {text, date}
        self.reactions = {}         # (account, chat, msg) -> reaction str
        self.deleted = set()        # (account, chat, msg)
        self.edited = {}            # (account, chat, msg) -> text
        self.read_max = {}          # (account, chat) -> max_id
        self.folders_override = {}  # account -> [folder]
        self.blocked = set()
        self.next_msg_id = 100000
        self.accounts = []
        for i in range(125):
            country, flag, prefix = COUNTRIES[i % len(COUNTRIES)] if i >= 8 else COUNTRIES[0]
            used = i < 8
            self.accounts.append({
                "account": i, "user_id": 500000000 + i * 137,
                "name": "%s %s" % (FIRST[i % len(FIRST)], LAST[(i * 7) % len(LAST)]),
                "phone": "%s 9%02d %03d %04d" % (prefix, i % 90 + 10, i * 3 % 1000, i * 17 % 10000),
                "username": "velo_user_%d" % i, "flag": flag, "country": country,
                "used": used, "unread_total": (i * 13) % 47 if used else (i * 7) % 9,
                "has_photo": i % 3 != 0,
            })
        self._live_thread = threading.Thread(target=self._live, daemon=True)
        self._live_thread.start()

    # -- data generation --------------------------------------------------
    def _rng(self, *seed):
        return random.Random(hashlib.md5(repr(seed).encode()).hexdigest())

    def _dialogs(self, account):
        rng = self._rng("dialogs", account)
        out = []
        now = int(time.time())
        for j in range(90):
            kind = ["user", "user", "group", "supergroup", "channel", "bot"][j % 6]
            if kind in ("user", "bot"):
                cid = 700000000 + account * 100000 + j * 991
            elif kind == "group":
                cid = -(400000000 + account * 10000 + j * 331)
            else:
                cid = -(1500000000 + account * 100000 + j * 7717)  # phone: -channel_id
            title = (CHAT_TITLES[j % len(CHAT_TITLES)] if j < 40
                     else "%s %s %d" % (FIRST[(j + account) % len(FIRST)],
                                        LAST[j % len(LAST)], j))
            if kind in ("user", "bot") and j >= 12:
                title = "%s %s" % (FIRST[(j * 3 + account) % len(FIRST)], LAST[j % len(LAST)])
            flags = self.flags.get((account, cid), {})
            last = self._message(account, cid, 240, kind)
            sent = self.sent.get((account, cid))
            if sent:
                last = sent[-1]
            unread = 0 if (account, cid) in self.read_max else (j * 7 + account) % 23
            out.append({
                "chat_id": cid, "peer_type": kind, "title": title,
                "username": ("chat_%d_%d" % (account, j)) if kind != "user" else None,
                "unread_count": unread, "unread_mentions": unread // 5,
                "read_inbox_max_id": 240 - unread, "read_outbox_max_id": 238,
                "pinned": flags.get("pinned", j < 3),
                "archived": flags.get("archived", j >= 84),
                "muted": flags.get("muted", j % 9 == 0),
                "unread_mark": flags.get("unread_mark", False),
                "folder_ids": [2] if j % 5 == 0 else ([3] if kind == "channel" else []),
                "draft": self.drafts.get((account, cid)),
                "last_message": last,
                "peer": self._peer(account, cid, kind, title),
                "_date": last["date"] if last else now - j * 3600,
            })
        out.sort(key=lambda d: (not d["pinned"], -d["_date"]))
        return out

    def _peer(self, account, cid, kind, title):
        if kind in ("user", "bot"):
            parts = title.split(" ", 1)
            return {"id": cid, "first_name": parts[0],
                    "last_name": parts[1] if len(parts) > 1 else "",
                    "username": ("bot_%d" % (abs(cid) % 10000)) if kind == "bot" else None,
                    "phone": "+98 912 000 0000" if kind == "user" else "",
                    "bot": kind == "bot", "premium": cid % 5 == 0,
                    "verified": kind == "bot" and cid % 2 == 0,
                    "scam": False, "fake": False, "deleted": False,
                    "online": cid % 4 == 0, "last_seen": int(time.time()) - cid % 86400,
                    "has_photo": cid % 3 != 0}
        return {"id": cid, "type": kind, "title": title,
                "username": "chat_%d" % (abs(cid) % 100000),
                "members_count": 100 + abs(cid) % 50000,
                "verified": abs(cid) % 7 == 0, "scam": False, "fake": False,
                "has_photo": abs(cid) % 3 != 0, "linked_chat_id": None}

    def _message(self, account, cid, mid, kind="user"):
        if (account, cid, mid) in self.deleted:
            return None
        rng = self._rng("msg", account, cid, mid)
        now = int(time.time())
        out = mid % 4 == 0
        text = self.edited.get((account, cid, mid), TEXTS[mid % len(TEXTS)])
        media = None
        slot = mid % 11
        if slot == 3:
            media = {"kind": "photo", "width": 800, "height": 600, "size": 184320,
                     "mime": "image/jpeg", "thumb_available": True}
        elif slot == 5:
            media = {"kind": "video", "width": 640, "height": 360, "duration": 42,
                     "size": 1048576, "mime": "video/mp4", "file_name": "clip.mp4",
                     "thumb_available": True}
        elif slot == 6:
            media = {"kind": "document", "size": 512000, "mime": "application/pdf",
                     "file_name": "report-%d.pdf" % mid, "thumb_available": False}
        elif slot == 7:
            media = {"kind": "voice", "duration": 17, "size": 68000,
                     "mime": "audio/ogg", "waveform": [rng.randint(0, 31) for _ in range(40)]}
        elif slot == 8:
            media = {"kind": "sticker", "width": 512, "height": 512, "size": 24000,
                     "mime": "image/webp", "emoji": "😄", "thumb_available": True}
        elif slot == 9:
            media = {"kind": "poll", "poll": {
                "question": "Best time to meet?", "closed": False,
                "options": [{"text": "Morning", "voters": 12, "chosen": mid % 2 == 0},
                            {"text": "Evening", "voters": 30, "chosen": False},
                            {"text": "Night", "voters": 5, "chosen": False}]}}
        elif slot == 10:
            media = {"kind": "audio", "duration": 213, "size": 3400000,
                     "mime": "audio/mpeg", "file_name": "song.mp3",
                     "title": "Mock Song", "performer": "Mock Artist"}
        entities = []
        if "https://" in text:
            i = text.index("https://")
            entities.append({"type": "url", "offset": i, "length": len(text) - i})
        if text.startswith("**"):
            entities.append({"type": "bold", "offset": 2, "length": 9})
            text = text.replace("**", "")
        reactions = []
        if mid % 6 == 0:
            reactions = [{"reaction": "👍", "count": 3 + mid % 9, "chosen": False},
                         {"reaction": "❤️", "count": 1 + mid % 4, "chosen": False}]
        own = self.reactions.get((account, cid, mid))
        if own:
            reactions = [r for r in reactions if r["reaction"] != own]
            reactions.append({"reaction": own, "count": 1, "chosen": True})
        buttons = []
        if kind == "bot" and mid % 3 == 0:
            buttons = [[{"text": "✅ Confirm", "data": "confirm:%d" % mid},
                        {"text": "❌ Cancel", "data": "cancel:%d" % mid}],
                       [{"text": "🌐 Website", "url": "https://example.com"}]]
        return {
            "id": mid, "chat_id": cid, "date": now - (241 - mid) * 1733 - (abs(cid) % 500),
            "out": out, "sender_id": (self.accounts[account]["user_id"] if out
                                      else (cid if cid > 0 else 700000000 + mid * 13)),
            "text": text if not media or media["kind"] in ("photo", "video", "document") else "",
            "entities": entities,
            "reply_to_id": mid - 2 if mid % 13 == 0 and mid > 2 else None,
            "forward": ({"from_id": None, "from_name": "Forwarded Channel",
                         "date": now - 90000} if mid % 17 == 0 else None),
            "views": 100 + mid * 3 if kind == "channel" else None,
            "forwards": mid % 20 if kind == "channel" else None,
            "reactions": reactions, "buttons": buttons, "media": media,
            "edit_date": now - 3600 if (account, cid, mid) in self.edited else None,
            "pinned": mid == 100, "peer_type": kind,
        }

    def _kind_of(self, account, cid):
        for d in self._dialogs(account):
            if d["chat_id"] == cid:
                return d["peer_type"], d["title"]
        return ("user" if cid > 0 else "supergroup"), "Chat %s" % cid

    def _emit(self, event):
        with self.lock:
            self.seq += 1
            event = dict(event, seq=self.seq)
            self.events.append(event)
            self.events = self.events[-500:]
        return event

    def _live(self):
        n = 0
        while True:
            time.sleep(7)
            n += 1
            account = 0
            dialogs = self._dialogs(account)
            d = dialogs[n % 6]
            with self.lock:
                self.next_msg_id += 1
                mid = self.next_msg_id
            msg = self._message(account, d["chat_id"], 240, d["peer_type"])
            msg = dict(msg, id=mid, date=int(time.time()), out=False,
                       text="Live mock message #%d" % n, media=None, buttons=[])
            self.sent.setdefault((account, d["chat_id"]), []).append(msg)
            self._emit({"account": account, "type": "new_message",
                        "chat_id": d["chat_id"], "peer_type": d["peer_type"],
                        "message": msg})
            if n % 3 == 0:
                self._emit({"account": account, "type": "typing",
                            "chat_id": d["chat_id"], "peer_type": d["peer_type"],
                            "user_id": d["chat_id"] if d["chat_id"] > 0 else 700000001,
                            "action": "typing"})

    # -- CONTRACT endpoint dispatch ---------------------------------------
    def json(self, method, path, params=None, json_body=None, files=None, timeout=25):
        params = params or {}
        body = json_body or {}
        account = int(params.get("account", body.get("account", 0)) or 0)
        now = int(time.time())

        if path == "/api/health":
            return {"ok": True, "mock": True}
        if path == "/api/tg/accounts":
            return self.accounts
        if path == "/api/tg/me":
            a = self.accounts[account]
            parts = a["name"].split(" ", 1)
            return {"user": {"id": a["user_id"], "first_name": parts[0],
                             "last_name": parts[1] if len(parts) > 1 else "",
                             "username": a["username"], "phone": a["phone"],
                             "bot": False, "premium": account % 4 == 0,
                             "verified": False, "scam": False, "fake": False,
                             "deleted": False, "online": True,
                             "last_seen": now, "has_photo": a["has_photo"]}}
        if path == "/api/tg/dialogs":
            limit = int(params.get("limit", 100))
            archived = params.get("archived") in ("1", 1, True)
            folder = params.get("folder")
            dialogs = [d for d in self._dialogs(account)
                       if bool(d["archived"]) == archived
                       and (folder is None or int(folder) in d["folder_ids"])]
            offset_date = int(params.get("offset_date") or 0)
            offset_id = int(params.get("offset_id") or 0)
            if offset_date:
                dialogs = [d for d in dialogs
                           if d["_date"] < offset_date
                           or (d["_date"] == offset_date
                               and (d["last_message"] or {}).get("id", 0) < offset_id)]
            page = dialogs[:limit]
            users, chats = [], []
            for d in page:
                (users if d["peer_type"] in ("user", "bot") else chats).append(d["peer"])
            last = page[-1] if page else None
            return {"dialogs": [{k: v for k, v in d.items() if not k.startswith("_")}
                                for d in page],
                    "users": users, "chats": chats, "total": len(dialogs),
                    "next_offset_date": last["_date"] if last else None,
                    "next_offset_id": (last["last_message"] or {}).get("id") if last else None,
                    "next_offset_peer": last["chat_id"] if last else None,
                    "is_fully_loaded": len(dialogs) <= limit}
        if path == "/api/tg/history":
            cid = int(params["chat"])
            limit = int(params.get("limit", 50))
            offset_id = int(params.get("offset_id") or 0)
            add_offset = int(params.get("add_offset") or 0)
            kind, title = self._kind_of(account, cid)
            all_msgs = [m for m in (self._message(account, cid, i, kind)
                                    for i in range(1, 241)) if m]
            all_msgs += self.sent.get((account, cid), [])
            all_msgs.sort(key=lambda m: m["id"])
            if offset_id:
                idx = next((i for i, m in enumerate(all_msgs) if m["id"] >= offset_id),
                           len(all_msgs))
                start = max(0, idx + add_offset)
                page = all_msgs[start:start + limit]
            else:
                page = all_msgs[-limit:]
            return {"messages": list(reversed(page)),
                    "users": [self._peer(account, cid, kind, title)]
                    if kind in ("user", "bot") else [],
                    "chats": [] if kind in ("user", "bot")
                    else [self._peer(account, cid, kind, title)],
                    "count": len(all_msgs)}
        if path == "/api/tg/message":
            cid, mid = int(params["chat"]), int(params["message_id"])
            kind, title = self._kind_of(account, cid)
            msg = next((m for m in self.sent.get((account, cid), []) if m["id"] == mid),
                       self._message(account, cid, mid, kind))
            return {"message": msg, "users": [], "chats": []}
        if path == "/api/tg/messages_by_id":
            cid = int(body["chat"])
            kind, _t = self._kind_of(account, cid)
            msgs = [self._message(account, cid, int(i), kind) for i in body.get("ids", [])]
            return {"messages": [m for m in msgs if m], "users": [], "chats": []}
        if path == "/api/tg/peer":
            cid = int(params["id"])
            kind, title = self._kind_of(account, cid)
            peer = self._peer(account, cid, kind, title)
            full = {"about": "Mock profile for %s" % title,
                    "members_count": peer.get("members_count"),
                    "online_count": 42, "linked_chat_id": None,
                    "blocked": (account, cid) in self.blocked,
                    "pinned_message_id": 100}
            key = "user" if kind in ("user", "bot") else "chat"
            return {key: peer, "full": full}
        if path == "/api/tg/folders":
            if account in self.folders_override:
                return {"folders": self.folders_override[account]}
            dialogs = self._dialogs(account)
            return {"folders": [
                {"id": 2, "title": "Work", "emoticon": "💼",
                 "chat_ids": [d["chat_id"] for d in dialogs if 2 in d["folder_ids"]],
                 "pinned_ids": []},
                {"id": 3, "title": "Channels", "emoticon": "📢",
                 "chat_ids": [d["chat_id"] for d in dialogs if 3 in d["folder_ids"]],
                 "pinned_ids": []}]}
        if path == "/api/tg/members":
            cid = int(params["chat"])
            offset, limit = int(params.get("offset", 0)), int(params.get("limit", 50))
            members = []
            for i in range(offset, min(offset + limit, 200)):
                uid = 710000000 + i * 101
                members.append({"user": {
                    "id": uid, "first_name": FIRST[i % len(FIRST)],
                    "last_name": LAST[i % len(LAST)], "username": "member_%d" % i,
                    "phone": "", "bot": False, "premium": i % 6 == 0,
                    "verified": False, "scam": False, "fake": False, "deleted": False,
                    "online": i % 5 == 0, "last_seen": now - i * 600,
                    "has_photo": i % 2 == 0},
                    "role": "owner" if i == 0 else ("admin" if i < 4 else "member")})
            return {"members": members, "total": 200}
        if path == "/api/tg/search":
            q = (params.get("q") or "").lower()
            chats, users = [], []
            for d in self._dialogs(account):
                if q in d["title"].lower():
                    (users if d["peer_type"] in ("user", "bot") else chats).append(d["peer"])
            return {"chats": chats[:20], "users": users[:20]}
        if path == "/api/tg/search_messages":
            q = (params.get("q") or "").lower()
            limit = int(params.get("limit", 30))
            chat = params.get("chat")
            found = []
            dialogs = self._dialogs(account)
            if chat:
                dialogs = [d for d in dialogs if d["chat_id"] == int(chat)]
            for d in dialogs[:30]:
                for mid in range(240, 200, -1):
                    m = self._message(account, d["chat_id"], mid, d["peer_type"])
                    if m and q in (m["text"] or "").lower():
                        found.append(m)
                        if len(found) >= limit:
                            break
                if len(found) >= limit:
                    break
            return {"messages": found, "users": [], "chats": [],
                    "total": len(found), "next_offset_id": None}
        if path == "/api/tg/changes":
            since = int(params.get("since") or 0)
            wait = min(float(params.get("wait") or 0), 25)
            deadline = time.time() + wait
            while True:
                with self.lock:
                    events = [e for e in self.events if e["seq"] > since
                              and (account == -1 or e["account"] == account)]
                    seq = self.seq
                if events or time.time() >= deadline:
                    return {"events": events, "seq": seq}
                time.sleep(0.25)
        if path == "/api/tg/stickers":
            q = params.get("q") or ""
            return {"stickers": [{"media_id": "mock-sticker-%d" % i, "emoji": e,
                                  "width": 512, "height": 512}
                                 for i, e in enumerate(["😄", "😂", "❤️", "👍", "🔥", "🎉"])
                                 if not q or q in e]}
        if path == "/api/tg/gifs":
            return {"gifs": [{"media_id": "mock-gif-%d" % i, "width": 320,
                              "height": 240, "duration": 3, "size": 400000,
                              "mime": "video/mp4"} for i in range(8)]}

        # -- POST mutations -------------------------------------------------
        cid = int(body.get("chat") or 0)
        if path in ("/api/tg/send", "/api/tg/send_media", "/api/tg/send_sticker",
                    "/api/tg/send_gif"):
            with self.lock:
                self.next_msg_id += 1
                mid = self.next_msg_id
            media = None
            if path == "/api/tg/send_media" and files:
                _fn, content, ctype = next(iter(files.values()))
                kind = ("photo" if ctype.startswith("image/")
                        else "video" if ctype.startswith("video/") else "document")
                media = {"kind": kind, "width": 800, "height": 600,
                         "size": len(content), "mime": ctype,
                         "file_name": _fn, "thumb_available": kind == "photo"}
            elif path == "/api/tg/send_sticker":
                media = {"kind": "sticker", "width": 512, "height": 512,
                         "size": 24000, "mime": "image/webp", "emoji": "😄"}
            elif path == "/api/tg/send_gif":
                media = {"kind": "gif", "width": 320, "height": 240, "duration": 3,
                         "size": 400000, "mime": "video/mp4"}
            msg = {"id": mid, "chat_id": cid, "date": now, "out": True,
                   "sender_id": self.accounts[account]["user_id"],
                   "text": body.get("text") or body.get("caption") or "",
                   "entities": body.get("entities") or [],
                   "reply_to_id": body.get("reply_to"), "forward": None,
                   "views": None, "forwards": None, "reactions": [],
                   "buttons": [], "media": media, "edit_date": None,
                   "pinned": False}
            self.sent.setdefault((account, cid), []).append(msg)
            return {"message": msg}
        if path == "/api/tg/edit":
            self.edited[(account, cid, int(body["message_id"]))] = body.get("text", "")
            kind, _t = self._kind_of(account, cid)
            return {"message": self._message(account, cid, int(body["message_id"]), kind)}
        if path == "/api/tg/delete":
            for mid in body.get("ids", []):
                self.deleted.add((account, cid, int(mid)))
            return {"ok": True}
        if path == "/api/tg/forward":
            from_chat, to_chat = int(body["from_chat"]), int(body["to_chat"])
            kind, _t = self._kind_of(account, from_chat)
            out = []
            for mid in body.get("ids", []):
                src = self._message(account, from_chat, int(mid), kind)
                if not src:
                    continue
                with self.lock:
                    self.next_msg_id += 1
                    new_id = self.next_msg_id
                msg = dict(src, id=new_id, chat_id=to_chat, date=now, out=True,
                           forward=None if body.get("hide_sender") else {
                               "from_id": src["sender_id"], "from_name": None,
                               "date": src["date"]})
                self.sent.setdefault((account, to_chat), []).append(msg)
                out.append(msg)
            return {"messages": out}
        if path == "/api/tg/read":
            self.read_max[(account, cid)] = int(body.get("max_id") or 0)
            return {"ok": True}
        if path == "/api/tg/typing":
            return {"ok": True}
        if path == "/api/tg/draft":
            if body.get("text"):
                self.drafts[(account, cid)] = {"text": body["text"], "date": now}
            else:
                self.drafts.pop((account, cid), None)
            return {"ok": True}
        if path == "/api/tg/react":
            key = (account, cid, int(body["message_id"]))
            if body.get("reaction"):
                self.reactions[key] = body["reaction"]
            else:
                self.reactions.pop(key, None)
            kind, _t = self._kind_of(account, cid)
            return {"message": self._message(account, cid, int(body["message_id"]), kind)}
        if path == "/api/tg/press_button":
            return {"ok": True, "text": "Mock button answer: %s" % body.get("data"),
                    "alert": False}
        if path == "/api/tg/join":
            return {"ok": True}
        if path == "/api/tg/leave":
            return {"ok": True}
        if path == "/api/tg/block":
            if body.get("blocked"):
                self.blocked.add((account, cid))
            else:
                self.blocked.discard((account, cid))
            return {"ok": True}
        if path == "/api/tg/dialog_flags":
            flags = self.flags.setdefault((account, cid), {})
            for k in ("pinned", "archived", "muted", "unread_mark"):
                if k in body and body[k] is not None:
                    flags[k] = bool(body[k])
            return {"ok": True}
        if path == "/api/tg/folder_edit":
            folders = self.json("GET", "/api/tg/folders", {"account": account})["folders"]
            fid = body.get("id") or (max([f["id"] for f in folders], default=1) + 1)
            folders = [f for f in folders if f["id"] != fid]
            folders.append({"id": fid, "title": body.get("title") or "Folder",
                            "emoticon": body.get("emoticon"),
                            "chat_ids": body.get("chat_ids") or [],
                            "pinned_ids": body.get("pinned_ids") or []})
            self.folders_override[account] = folders
            return {"ok": True, "id": fid}
        if path == "/api/tg/folder_delete":
            folders = self.json("GET", "/api/tg/folders", {"account": account})["folders"]
            self.folders_override[account] = [f for f in folders
                                              if f["id"] != int(body["id"])]
            return {"ok": True}
        if path == "/api/tg/folders_order":
            folders = self.json("GET", "/api/tg/folders", {"account": account})["folders"]
            order = {int(i): n for n, i in enumerate(body.get("ids", []))}
            folders.sort(key=lambda f: order.get(f["id"], 999))
            self.folders_override[account] = folders
            return {"ok": True}
        if path == "/api/tg/pin":
            return {"ok": True}
        if path == "/api/tg/vote":
            return {"ok": True}
        raise PhoneError("mock: unknown endpoint %s" % path, 404)

    def request(self, method, path, params=None, json_body=None, files=None,
                timeout=25, range_header=None):
        data = self.json(method, path, params, json_body, files, timeout)
        return 200, {"Content-Type": "application/json"}, json.dumps(data).encode()

    def open_stream(self, path, params=None, range_header=None):
        params = params or {}
        seed = repr(sorted(params.items())).encode()
        h = hashlib.md5(seed).digest()
        if path == "/api/tg/avatar":
            body, ctype = _png(160, 160, (h[0], h[1], h[2])), "image/png"
        elif params.get("thumb"):
            body, ctype = _png(320, 240, (h[3], h[4], h[5])), "image/png"
        else:
            # 1 MiB deterministic placeholder so Range behaviour is testable.
            block = bytes(h) * 4096
            body = (block * 16)[:1024 * 1024]
            ctype = "video/mp4"
        headers = {"Content-Type": ctype, "Accept-Ranges": "bytes"}
        status = 200
        if range_header:
            m = re.match(r"bytes=(\d*)-(\d*)", range_header)
            if m:
                start = int(m.group(1)) if m.group(1) else 0
                end = int(m.group(2)) if m.group(2) else len(body) - 1
                end = min(end, len(body) - 1)
                headers["Content-Range"] = "bytes %d-%d/%d" % (start, end, len(body))
                body = body[start:end + 1]
                status = 206
        headers["Content-Length"] = str(len(body))
        return status, headers, io.BytesIO(body)


# --------------------------------------------------------------------------
# tt shape builders (phone JSON -> ApiChat/ApiUser/ApiMessage/...)
#
# Peer ids: tt uses user +id, basic group -id, channel/supergroup
# -(10^12 + id). The PHONE dialogId is different for channels: it is
# -channel_id (verified in phone code 2026-12-16), NOT -(10^12+id).
# So every phone->tt id needs peer_type (or the registry below, learned
# from dialogs/chats) to tell a channel -id from a basic-group -id, and
# every tt->phone id strips the 10^12 offset. tt->phone is unambiguous
# by magnitude; phone->tt without type/registry is not, hence registry.
#
# Media ids: tt media cache keys are NOT account-scoped, so every synthetic
# media id embeds the account: "v<account>_<chatId>_<messageId>". The
# downloadMedia url is then e.g. "photov0_-100123_456?size=x" and /media
# parses it back to (account, chat, message). Avatar ids likewise:
# avatarPhotoId = "v<account>_<peerId>", url "avatar<peerId>?v<account>_<peerId>".
# --------------------------------------------------------------------------

CHANNEL_OFFSET = 10 ** 12
# (account, phone_id) -> tt_id, learned from dialogs/chat objects.
_PEER_REGISTRY = {}


def phone_to_tt_id(raw_id, peer_type=None, account=None):
    """Phone dialogId -> tt peer id (str). Channel: -id -> -(10^12+id).
    Idempotent if already in tt form; raw positive channel id also ok."""
    if raw_id is None:
        return None
    cid = int(raw_id)
    if peer_type in ("channel", "supergroup"):
        raw = abs(cid)
        if raw > CHANNEL_OFFSET:
            raw -= CHANNEL_OFFSET
        return str(-(CHANNEL_OFFSET + raw))
    if peer_type == "group":
        return str(-abs(cid))
    if peer_type in ("user", "bot"):
        return str(abs(cid))
    if account is not None and (account, cid) in _PEER_REGISTRY:
        return _PEER_REGISTRY[(account, cid)]
    return str(cid)


def tt_to_phone_id(raw_id):
    """tt peer id -> phone dialogId (int). -(10^12+id) -> -id; else as-is.
    None passes through (optional params)."""
    if raw_id is None:
        return None
    cid = int(raw_id)
    if cid < -CHANNEL_OFFSET:
        return cid + CHANNEL_OFFSET
    return cid


def register_peer(account, phone_id, peer_type):
    tt = phone_to_tt_id(phone_id, peer_type)
    _PEER_REGISTRY[(account, int(phone_id))] = tt
    return tt


def peer_id(raw_id, peer_type=None, account=None):
    return phone_to_tt_id(raw_id, peer_type, account)


def media_id(account, chat_id, message_id):
    return "v%d_%s_%s" % (account, chat_id, message_id)


ENTITY_TO_TT = {
    "bold": "MessageEntityBold", "italic": "MessageEntityItalic",
    "underline": "MessageEntityUnderline", "strikethrough": "MessageEntityStrike",
    "strike": "MessageEntityStrike", "spoiler": "MessageEntitySpoiler",
    "code": "MessageEntityCode", "pre": "MessageEntityPre",
    "url": "MessageEntityUrl", "text_url": "MessageEntityTextUrl",
    "email": "MessageEntityEmail", "phone": "MessageEntityPhone",
    "mention": "MessageEntityMention", "mention_name": "MessageEntityMentionName",
    "hashtag": "MessageEntityHashtag", "cashtag": "MessageEntityCashtag",
    "bot_command": "MessageEntityBotCommand",
    "blockquote": "MessageEntityBlockquote",
    "custom_emoji": "MessageEntityCustomEmoji",
}
ENTITY_FROM_TT = {v: k for k, v in ENTITY_TO_TT.items()}
ENTITY_FROM_TT["MessageEntityStrike"] = "strikethrough"


def build_entities(entities):
    out = []
    for e in entities or []:
        t = ENTITY_TO_TT.get(e.get("type"))
        if not t:
            continue
        item = {"type": t, "offset": int(e.get("offset", 0)),
                "length": int(e.get("length", 0))}
        if t == "MessageEntityTextUrl" and e.get("url"):
            item["url"] = e["url"]
        if t == "MessageEntityMentionName" and e.get("user_id"):
            item["userId"] = str(e["user_id"])
        if t == "MessageEntityPre" and e.get("language"):
            item["language"] = e["language"]
        if t == "MessageEntityCustomEmoji" and e.get("document_id"):
            item["documentId"] = str(e["document_id"])
        out.append(item)
    return out


def entities_to_phone(entities):
    out = []
    for e in entities or []:
        t = ENTITY_FROM_TT.get(e.get("type"))
        if not t:
            continue
        item = {"type": t, "offset": int(e.get("offset", 0)),
                "length": int(e.get("length", 0))}
        if e.get("url"):
            item["url"] = e["url"]
        if e.get("userId"):
            item["user_id"] = int(e["userId"])
        if e.get("language"):
            item["language"] = e["language"]
        out.append(item)
    return out


def build_user(account, u, is_self=False):
    if not u:
        return None
    user = {
        "id": str(u["id"]), "isMin": False,
        "type": ("userTypeDeleted" if u.get("deleted")
                 else "userTypeBot" if u.get("bot") else "userTypeRegular"),
        "firstName": u.get("first_name") or "",
        "phoneNumber": u.get("phone") or "",
    }
    if u.get("last_name"):
        user["lastName"] = u["last_name"]
    if u.get("username"):
        user["usernames"] = [{"username": u["username"], "isActive": True}]
        user["hasUsername"] = True
    if u.get("premium"):
        user["isPremium"] = True
    if u.get("verified"):
        user["isVerified"] = True
    if u.get("scam"):
        user["fakeType"] = "scam"
    elif u.get("fake"):
        user["fakeType"] = "fake"
    if u.get("has_photo"):
        user["avatarPhotoId"] = "v%d_%s" % (account, u["id"])
    if is_self:
        user["isSelf"] = True
    return user


def user_status(u):
    if not u:
        return {"type": "userStatusEmpty"}
    if u.get("online"):
        return {"type": "userStatusOnline", "expires": int(time.time()) + 300}
    if u.get("last_seen"):
        return {"type": "userStatusOffline", "wasOnline": int(u["last_seen"])}
    return {"type": "userStatusRecently"}


CHAT_TYPE = {"group": "chatTypeBasicGroup", "supergroup": "chatTypeSuperGroup",
             "channel": "chatTypeChannel"}


def build_chat(account, c, peer_type=None):
    if not c:
        return None
    ptype = peer_type or c.get("type") or "supergroup"
    if ptype in ("user", "bot"):
        return None
    chat = {"id": register_peer(account, c["id"], ptype),
            "type": CHAT_TYPE.get(ptype, "chatTypeSuperGroup"),
            "title": c.get("title") or "", "isListed": True}
    if c.get("username"):
        chat["usernames"] = [{"username": c["username"], "isActive": True}]
        chat["hasUsername"] = True
    if c.get("members_count") is not None:
        chat["membersCount"] = int(c["members_count"])
    if c.get("verified"):
        chat["isVerified"] = True
    if c.get("scam"):
        chat["fakeType"] = "scam"
    elif c.get("fake"):
        chat["fakeType"] = "fake"
    if c.get("has_photo"):
        chat["avatarPhotoId"] = "v%d_%s" % (account, chat["id"])
    if c.get("linked_chat_id"):
        chat["isLinkedInDiscussion"] = True
    return chat


def chat_from_dialog(account, d):
    """ApiChat for a dialog; private/bot dialogs become a chat shell whose id
    is the user id (tt represents private chats that way)."""
    ptype = d.get("peer_type") or "user"
    cid = register_peer(account, d["chat_id"], ptype)
    if ptype in ("user", "bot"):
        chat = {"id": cid, "type": "chatTypePrivate",
                "title": d.get("title") or "", "isListed": True}
        peer = d.get("peer") or {}
        if peer.get("has_photo"):
            chat["avatarPhotoId"] = "v%d_%s" % (account, cid)
        return chat
    chat = build_chat(account, d.get("peer") or {"id": d["chat_id"],
                                                 "title": d.get("title")}, ptype)
    chat["title"] = d.get("title") or chat["title"]
    return chat


def build_poll(account, chat_id, message_id, poll):
    pid = media_id(account, chat_id, message_id)
    answers, results = [], {}
    total = 0
    for i, opt in enumerate(poll.get("options") or []):
        key = str(i)
        answers.append({"text": {"text": opt.get("text") or ""}, "option": key})
        voters = int(opt.get("voters") or 0)
        total += voters
        r = {"option": key, "votersCount": voters}
        if opt.get("chosen"):
            r["isChosen"] = True
        results[key] = r
    summary = {"id": pid, "hash": "0",
               "question": {"text": poll.get("question") or ""},
               "answers": answers}
    if poll.get("closed"):
        summary["isClosed"] = True
    if poll.get("multiple"):
        summary["isMultipleChoice"] = True
    if poll.get("quiz"):
        summary["isQuiz"] = True
    return {"mediaType": "poll", "summary": summary,
            "results": {"resultByOption": results, "totalVoters": total}}


def build_message(account, m, polls_out=None, tt_chat_id=None):
    if not m:
        return None
    # tt_chat_id: caller already knows the tt id (history/send/edit/...).
    chat_id = str(tt_chat_id) if tt_chat_id is not None else \
        phone_to_tt_id(m["chat_id"], m.get("peer_type"), account)
    mid = int(m["id"])
    content = {}
    text = m.get("text") or ""
    if text:
        ft = {"text": text}
        ents = build_entities(m.get("entities"))
        if ents:
            ft["entities"] = ents
        content["text"] = ft
    media = m.get("media")
    if media:
        kind = media.get("kind")
        mid_str = media_id(account, chat_id, mid)
        w, h = media.get("width"), media.get("height")
        sizes = [{"type": "x", "width": w or 800, "height": h or 600}] if w else \
            [{"type": "x", "width": 800, "height": 600}]
        if kind == "photo":
            content["photo"] = {"mediaType": "photo", "id": mid_str,
                                "date": int(m.get("date") or 0), "sizes": sizes}
        elif kind in ("video", "gif"):
            content["video"] = {
                "mediaType": "video", "id": mid_str,
                "mimeType": media.get("mime") or "video/mp4",
                "duration": int(media.get("duration") or 0),
                "fileName": media.get("file_name") or "video.mp4",
                "width": w, "height": h, "supportsStreaming": True,
                "size": int(media.get("size") or 0),
                "previewPhotoSizes": sizes}
            if kind == "gif":
                content["video"]["isGif"] = True
        elif kind == "sticker":
            content["sticker"] = {
                "mediaType": "sticker", "id": mid_str,
                "stickerSetInfo": {"isMissing": True},
                "emoji": media.get("emoji"), "isLottie": False,
                "isVideo": (media.get("mime") or "").startswith("video"),
                "width": w or 512, "height": h or 512}
        elif kind == "audio":
            content["audio"] = {
                "mediaType": "audio", "id": mid_str,
                "size": int(media.get("size") or 0),
                "mimeType": media.get("mime") or "audio/mpeg",
                "fileName": media.get("file_name") or "audio.mp3",
                "duration": int(media.get("duration") or 0),
                "title": media.get("title"), "performer": media.get("performer")}
        elif kind == "voice":
            content["voice"] = {"mediaType": "voice", "id": mid_str,
                                "duration": int(media.get("duration") or 0),
                                "size": int(media.get("size") or 0),
                                "waveform": media.get("waveform")}
        elif kind == "poll" and media.get("poll"):
            poll = build_poll(account, chat_id, mid, media["poll"])
            content["pollId"] = poll["summary"]["id"]
            if polls_out is not None:
                polls_out.append(poll)
        elif kind == "location":
            content["location"] = {"mediaType": "geo", "geo": {
                "long": float(media.get("long") or 0),
                "lat": float(media.get("lat") or 0), "accessHash": "0"}}
        elif kind == "contact":
            content["contact"] = {"mediaType": "contact",
                                  "firstName": media.get("first_name") or "",
                                  "lastName": media.get("last_name") or "",
                                  "phoneNumber": media.get("phone") or "",
                                  "userId": str(media.get("user_id") or "0")}
        elif kind == "webpage":
            content["webPage"] = {"id": mid_str}
        else:  # document and anything else file-like
            content["document"] = {
                "mediaType": "document", "id": mid_str,
                "fileName": media.get("file_name") or "file",
                "size": int(media.get("size") or 0),
                "mimeType": media.get("mime") or "application/octet-stream"}
            if media.get("thumb_available"):
                content["document"]["previewPhotoSizes"] = sizes
    if not content:
        content["text"] = {"text": ""}
    msg = {"id": mid, "chatId": chat_id, "content": content,
           "date": int(m.get("date") or 0), "isOutgoing": bool(m.get("out"))}
    if m.get("sender_id"):
        sid = int(m["sender_id"])
        # Channel-post sender is the channel itself: phone -id -> tt form.
        msg["senderId"] = (chat_id if sid < 0 and
                           tt_to_phone_id(chat_id) == sid
                           else phone_to_tt_id(sid, None, account)
                           if sid < 0 else str(sid))
    if m.get("reply_to_id"):
        msg["replyInfo"] = {"type": "message",
                            "replyToMsgId": int(m["reply_to_id"])}
    fwd = m.get("forward")
    if fwd:
        info = {"date": int(fwd.get("date") or m.get("date") or 0),
                "isChannelPost": False}
        if fwd.get("from_id"):
            fid = int(fwd["from_id"])
            if fid < 0:
                # Forward origin chat is a channel/supergroup in practice.
                info["fromChatId"] = phone_to_tt_id(fid, "channel", account)
                info["isChannelPost"] = True
            else:
                info["fromId"] = str(fid)
        if fwd.get("from_name"):
            info["hiddenUserName"] = fwd["from_name"]
        msg["forwardInfo"] = info
    if m.get("views") is not None:
        msg["viewsCount"] = int(m["views"])
    if m.get("forwards") is not None:
        msg["forwardsCount"] = int(m["forwards"])
    if m.get("edit_date"):
        msg["isEdited"] = True
        msg["editDate"] = int(m["edit_date"])
    if m.get("pinned"):
        msg["isPinned"] = True
    reactions = m.get("reactions") or []
    if reactions:
        results = []
        for r in reactions:
            item = {"reaction": {"type": "emoji", "emoticon": r.get("reaction") or "👍"},
                    "count": int(r.get("count") or 0)}
            if r.get("chosen"):
                item["chosenOrder"] = 0
            results.append(item)
        msg["reactions"] = {"results": results}
    buttons = m.get("buttons") or []
    if buttons:
        rows = []
        for row in buttons:
            out_row = []
            for b in row:
                if b.get("url"):
                    action = {"type": "url", "url": b["url"]}
                elif b.get("data") is not None:
                    action = {"type": "callback", "data": str(b["data"])}
                else:
                    action = {"type": "command"}
                out_row.append({"text": b.get("text") or "", "action": action})
            rows.append(out_row)
        msg["inlineButtons"] = rows
    return {k: v for k, v in msg.items() if v is not None}


def build_users_chats(account, data, self_id=None):
    users, statuses = [], {}
    for u in data.get("users") or []:
        built = build_user(account, u, is_self=(str(u.get("id")) == str(self_id)))
        if built:
            users.append(built)
            statuses[built["id"]] = user_status(u)
    chats = []
    for c in data.get("chats") or []:
        built = build_chat(account, c)
        if built:
            chats.append(built)
    return users, chats, statuses


# --------------------------------------------------------------------------
# Translator: tt method -> phone endpoints -> tt result.
# Returns (result, extra) where extra may carry _polls for updateEntities.
# Unknown method -> (None, {"stub": True}); connector logs and resolves
# undefined. Never return True for a stubbed mutation.
# --------------------------------------------------------------------------

MAIN_THREAD_ID = -1
DEFAULT_REACTIONS = ["👍", "❤️", "🔥", "🥰", "👏", "😁", "🤔", "🤯", "😱",
                     "🤬", "😢", "🎉", "🤩", "🤮", "💩", "🙏", "👌", "🕊️",
                     "🤡", "🥱", "🥴", "😍", "🐳", "❤️‍🔥", "🌚", "🌭",
                     "💯", "🤣", "⚡", "🍌", "🏆", "💔", "🤨", "😐", "🍓",
                     "🍾", "💋", "🖕", "😈", "😴", "😭", "🤓", "👻", "👨‍💻",
                     "👀", "🎃", "🙈", "😇", "😨", "🤝", "✍️", "🤗", "🫡",
                     "🎅", "🎄", "☃️", "💅", "🤪", "🗿", "🆒", "💘", "🙉",
                     "🦄", "😘", "💊", "🙊", "😎", "👾", "🤷‍♂️", "🤷",
                     "🤷‍♀️", "😡"]


class Translator:
    def __init__(self, backend):
        self.backend = backend
        self._me_cache = {}

    def me(self, account):
        if account not in self._me_cache:
            data = self.backend.json("GET", "/api/tg/me", {"account": account})
            self._me_cache[account] = data.get("user") or {}
        return self._me_cache[account]

    # -- chat list ---------------------------------------------------------
    def chat_list(self, account, data, archived=False):
        polls = []
        chat_ids, chats, users, statuses = [], [], [], {}
        drafts, read_states, thread_infos = {}, {}, []
        notify, last_by_chat, messages = {}, {}, []
        pinned_ids = []
        seen_users = set()
        for d in data.get("dialogs") or []:
            chat = chat_from_dialog(account, d)
            cid = chat["id"]
            chat_ids.append(cid)
            chats.append(chat)
            if d.get("peer_type") in ("user", "bot") and d.get("peer"):
                u = build_user(account, d["peer"])
                if u and u["id"] not in seen_users:
                    seen_users.add(u["id"])
                    users.append(u)
                    statuses[u["id"]] = user_status(d["peer"])
            if d.get("pinned"):
                pinned_ids.append(cid)
            if d.get("muted"):
                notify[cid] = {"mutedUntil": 2147483647}
            draft = d.get("draft")
            if draft and draft.get("text"):
                drafts[cid] = {"text": {"text": draft["text"]},
                               "date": int(draft.get("date") or 0)}
            last = d.get("last_message")
            last_id = int(last["id"]) if last else 0
            if last:
                msg = build_message(account, last, polls, tt_chat_id=cid)
                if msg:
                    messages.append(msg)
                last_by_chat[cid] = last_id
            read_states[cid] = {
                "unreadCount": int(d.get("unread_count") or 0),
                "unreadMentionsCount": int(d.get("unread_mentions") or 0),
                "lastReadInboxMessageId": int(d.get("read_inbox_max_id") or 0),
                "lastReadOutboxMessageId": int(d.get("read_outbox_max_id") or 0),
                "lastCountedMessageId": last_id,
            }
            if d.get("unread_mark"):
                read_states[cid]["hasUnreadMark"] = True
            thread_infos.append({"chatId": cid, "isCommentsInfo": False,
                                 "threadId": MAIN_THREAD_ID,
                                 "lastMessageId": last_id})
        extra_users, _c, extra_statuses = build_users_chats(account, data)
        for u in extra_users:
            if u["id"] not in seen_users:
                seen_users.add(u["id"])
                users.append(u)
        statuses.update(extra_statuses)
        result = {
            "chatIds": chat_ids, "chats": chats, "users": users,
            "userStatusesById": statuses, "draftsById": drafts,
            "aiStylesById": {}, "threadReadStatesById": read_states,
            "threadInfos": thread_infos, "orderedPinnedIds": pinned_ids,
            "totalChatCount": int(data.get("total") or len(chat_ids)),
            "messages": messages, "notifyExceptionById": notify,
            "lastMessageByChatId": last_by_chat,
            "nextOffsetId": data.get("next_offset_id"),
            "nextOffsetPeerId": (phone_to_tt_id(data["next_offset_peer"],
                                                None, account)
                                 if data.get("next_offset_peer") is not None else None),
            "nextOffsetDate": data.get("next_offset_date"),
            "isLastPage": bool(data.get("is_fully_loaded")),
        }
        if data.get("is_fully_loaded"):
            result["isFullyLoaded"] = True
        result = {k: v for k, v in result.items() if v is not None}
        return result, polls

    _chats_cache = {}
    _chats_lock = threading.Lock()

    def fetch_chats(self, account, args, archived_override=None):
        p = args[0] if args else {}
        archived = archived_override if archived_override is not None \
            else bool(p.get("archived"))
        offset_peer = p.get("offsetPeer") or {}
        cache_key = (account, archived, int(p.get("limit") or 100),
                     p.get("offsetDate"), p.get("offsetId"),
                     str(offset_peer.get("id")))
        with Translator._chats_lock:
            hit = Translator._chats_cache.get(cache_key)
            if hit and time.time() - hit[0] < 8:
                return self.chat_list(account, hit[1], archived)
        data = self.backend.json("GET", "/api/tg/dialogs", {
            "account": account, "limit": int(p.get("limit") or 100),
            "offset_date": p.get("offsetDate"), "offset_id": p.get("offsetId"),
            "offset_peer": tt_to_phone_id(offset_peer.get("id")),
            "archived": 1 if archived else 0}, timeout=35)
        with Translator._chats_lock:
            Translator._chats_cache[cache_key] = (time.time(), data)
        return self.chat_list(account, data, archived)

    def fetch_messages(self, account, args):
        p = args[0] if args else {}
        chat = p.get("chat") or {}
        data = self.backend.json("GET", "/api/tg/history", {
            "account": account, "chat": tt_to_phone_id(chat.get("id")),
            "limit": int(p.get("limit") or 50),
            "offset_id": p.get("offsetId"), "add_offset": p.get("addOffset")},
            timeout=35)
        polls = []
        users, chats, _s = build_users_chats(account, data)
        messages = [build_message(account, m, polls, tt_chat_id=chat.get("id"))
                    for m in data.get("messages") or []]
        return {"messages": [m for m in messages if m], "users": users,
                "chats": chats, "count": int(data.get("count") or len(messages)),
                "topics": []}, polls

    # -- main dispatch ------------------------------------------------------
    def call(self, account, method, args, files=None):
        """Returns (result_or_None, polls_list, is_stub)."""
        args = args or []
        p = args[0] if args and isinstance(args[0], dict) else {}
        b = self.backend
        polls = []

        # Lifecycle / config levers (also handled client-side; belt & braces)
        if method in ("fetchAppConfig",):
            return None, polls, False          # keeps wave-2 from firing
        if method in ("destroy", "disconnect", "setLanguageCode",
                      "setOpenedChannelIds", "requestChannelDifference",
                      "broadcastLocalDbUpdateFull", "abortChatRequests",
                      "abortRequestGroup", "updateIsOnline", "registerDevice",
                      "fetchLanguage", "fetchLangPack"):
            return None, polls, False
        if method == "fetchConfig":
            return {"dcOptions": [], "chatSizeMax": 200000,
                    "megagroupSizeMax": 200000, "forwardedCountMax": 100,
                    "onlineUpdatePeriod": 120000, "offlineBlurTimeout": 5000,
                    "offlineIdleTimeout": 30000, "onlineCloudTimeout": 300000,
                    "notifyCloudDelay": 30000, "notifyDefaultDelay": 1500,
                    "pushChatPeriod": 60000, "pushChatLimit": 2,
                    "editTimeLimit": 172800, "revokeTimeLimit": 172800,
                    "revokePrivateTimeLimit": 172800,
                    "ratingEDecay": 2419200, "stickersRecentLimit": 200,
                    "stickersFavedLimit": 5, "channelsReadMediaPeriod": 604800,
                    "tmpSessions": 0, "pinnedDialogsCountMax": 5,
                    "pinnedInfolderCountMax": 100, "callReceiveTimeout": 20000,
                    "callRingTimeout": 90000, "callConnectTimeout": 30000,
                    "callPacketTimeout": 10000, "meUrlPrefix": "https://t.me/",
                    "autoArchiveSetting": "unknown",
                    "captionLengthMax": 1024, "messageLengthMax": 4096,
                    "webfileDcId": 4, "suggestedLangCode": "en",
                    "langPackVersion": 0, "baseLangPackVersion": 0,
                    "reactionsUniqMax": 11, "reactionsUserMaxDefault": 1,
                    "reactionsUserMaxPremium": 3}, polls, False
        if method == "fetchCurrentUser":
            me = self.me(account)
            return {"currentUser": build_user(account, me, is_self=True),
                    "currentUserFullInfo": {}}, polls, False
        if method == "fetchChats":
            result, polls = self.fetch_chats(account, args)
            return result, polls, False
        if method == "fetchSavedChats":
            result, polls = self.fetch_chats(account, args, archived_override=False)
            return result, polls, False
        if method == "fetchPinnedDialogs":
            result, polls = self.fetch_chats(
                account, [{"limit": 100, "archived": p.get("archived")}])
            result["chatIds"] = result["orderedPinnedIds"]
            return result, polls, False
        if method == "fetchMessages":
            result, polls = self.fetch_messages(account, args)
            return result, polls, False
        if method == "fetchMessage":
            chat = p.get("chat") or {}
            data = b.json("GET", "/api/tg/message", {
                "account": account, "chat": tt_to_phone_id(chat.get("id")),
                "message_id": p.get("messageId")})
            users, chats, _s = build_users_chats(account, data)
            return {"message": build_message(account, data.get("message"), polls,
                                             tt_chat_id=chat.get("id")),
                    "users": users, "chats": chats}, polls, False
        if method == "fetchMessagesById":
            chat = p.get("chat") or {}
            data = b.json("POST", "/api/tg/messages_by_id", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "ids": p.get("messageIds") or []})
            users, chats, _s = build_users_chats(account, data)
            return {"messages": [build_message(account, m, polls,
                                               tt_chat_id=chat.get("id"))
                                 for m in data.get("messages") or []],
                    "users": users, "chats": chats}, polls, False
        if method == "fetchChatFolders":
            data = b.json("GET", "/api/tg/folders", {"account": account})
            # Folder chat_ids are phone dialogIds; a channel -id needs its
            # peer_type to become tt -(10^12+id). Learn it from dialogs once
            # if any negative id is not in the registry yet.
            folder_ids = [x for f in data.get("folders") or []
                          for x in (f.get("chat_ids") or []) +
                          (f.get("pinned_ids") or []) +
                          (f.get("excluded_ids") or [])]
            if any(int(x) < 0 and (account, int(x)) not in _PEER_REGISTRY
                   for x in folder_ids):
                for archived in (0, 1):
                    try:
                        ddata = b.json("GET", "/api/tg/dialogs", {
                            "account": account, "limit": 200,
                            "archived": archived}, timeout=35)
                    except PhoneError:
                        break
                    for d in ddata.get("dialogs") or []:
                        register_peer(account, d["chat_id"],
                                      d.get("peer_type") or "user")
            def tt_ids(xs):
                return [phone_to_tt_id(x, None, account) for x in xs or []]
            folders = []
            for f in data.get("folders") or []:
                folders.append({
                    "id": int(f["id"]), "title": {"text": f.get("title") or ""},
                    "emoticon": f.get("emoticon"),
                    "pinnedChatIds": tt_ids(f.get("pinned_ids")),
                    "includedChatIds": tt_ids(f.get("chat_ids")),
                    "excludedChatIds": tt_ids(f.get("excluded_ids"))})
            return {"folders": folders,
                    "orderedIds": [0] + [f["id"] for f in folders],
                    "areTagsEnabled": False}, polls, False
        if method == "editChatFolder":
            folder = p.get("folderUpdate") or {}
            title = folder.get("title") or {}
            b.json("POST", "/api/tg/folder_edit", json_body={
                "account": account, "id": p.get("id"),
                "title": title.get("text") if isinstance(title, dict) else title,
                "emoticon": folder.get("emoticon"),
                "chat_ids": [tt_to_phone_id(x)
                             for x in folder.get("includedChatIds") or []],
                "pinned_ids": [tt_to_phone_id(x)
                               for x in folder.get("pinnedChatIds") or []]})
            return True, polls, False
        if method == "deleteChatFolder":
            b.json("POST", "/api/tg/folder_delete",
                   json_body={"account": account, "id": args[0] if args else None})
            return True, polls, False
        if method == "sortChatFolders":
            ids = (args[0] or {}).get("orderedIds") if args else []
            b.json("POST", "/api/tg/folders_order",
                   json_body={"account": account, "ids": ids or []})
            return True, polls, False
        if method == "toggleDialogFilterTags":
            return None, polls, False
        if method == "fetchFullChat":
            chat = args[0] if args else {}
            data = b.json("GET", "/api/tg/peer",
                          {"account": account, "id": tt_to_phone_id(chat.get("id"))})
            full = data.get("full") or {}
            info = {"about": full.get("about"),
                    "onlineCount": full.get("online_count"),
                    "linkedChatId": (phone_to_tt_id(full["linked_chat_id"],
                                                    "channel", account)
                                     if full.get("linked_chat_id") else None),
                    "canViewMembers": True}
            if full.get("pinned_message_id"):
                info["pinnedMessageId"] = int(full["pinned_message_id"])
            members = []
            try:
                mdata = b.json("GET", "/api/tg/members", {
                    "account": account, "chat": tt_to_phone_id(chat.get("id")), "limit": 50})
                for mem in mdata.get("members") or []:
                    u = mem.get("user") or {}
                    member = {"userId": str(u.get("id"))}
                    if mem.get("role") == "owner":
                        member["isOwner"] = True
                    elif mem.get("role") == "admin":
                        member["isAdmin"] = True
                    members.append(member)
            except PhoneError:
                pass
            info["members"] = members
            return {"fullInfo": {k: v for k, v in info.items() if v is not None},
                    "chats": [], "userStatusesById": {},
                    "membersCount": full.get("members_count")}, polls, False
        if method == "fetchFullUser":
            uid = p.get("id") or (args[0] or {}).get("id")
            data = b.json("GET", "/api/tg/peer", {"account": account, "id": tt_to_phone_id(uid)})
            full = data.get("full") or {}
            info = {"bio": full.get("about"), "isBlocked": bool(full.get("blocked")),
                    "commonChatsCount": full.get("common_chats_count") or 0}
            if full.get("pinned_message_id"):
                info["pinnedMessageId"] = int(full["pinned_message_id"])
            if full.get("personal_channel_id"):
                info["personalChannelId"] = phone_to_tt_id(
                    full["personal_channel_id"], "channel", account)
            user = build_user(account, data.get("user"))
            return {"fullInfo": info, "user": user,
                    "userStatus": user_status(data.get("user"))}, polls, False
        if method == "fetchUsers":
            users, statuses = [], {}
            for stub in p.get("users") or []:
                try:
                    data = b.json("GET", "/api/tg/peer",
                                  {"account": account, "id": tt_to_phone_id(stub.get("id"))})
                except PhoneError:
                    continue
                u = build_user(account, data.get("user"))
                if u:
                    users.append(u)
                    statuses[u["id"]] = user_status(data.get("user"))
            return {"users": users, "userStatusesById": statuses}, polls, False
        if method == "fetchChat":
            if p.get("type") == "self":
                me = self.me(account)
                return {"user": build_user(account, me, is_self=True),
                        "userStatus": user_status(me)}, polls, False
            if p.get("type") == "support":
                return None, polls, False
            user = p.get("user") or {}
            data = b.json("GET", "/api/tg/peer",
                          {"account": account, "id": tt_to_phone_id(user.get("id"))})
            return {"user": build_user(account, data.get("user")),
                    "userStatus": user_status(data.get("user"))}, polls, False
        if method == "getChatByUsername":
            username = args[0] if args else ""
            data = b.json("GET", "/api/tg/search",
                          {"account": account, "q": username})
            for u in data.get("users") or []:
                if (u.get("username") or "").lower() == str(username).lower():
                    return {"user": build_user(account, u),
                            "userStatus": user_status(u)}, polls, False
            for c in data.get("chats") or []:
                if (c.get("username") or "").lower() == str(username).lower():
                    return {"chat": build_chat(account, c)}, polls, False
            return None, polls, False
        if method == "searchChats":
            data = b.json("GET", "/api/tg/search",
                          {"account": account, "q": p.get("query") or ""})
            users, chats, statuses = build_users_chats(account, data)
            ids = [u["id"] for u in users] + [c["id"] for c in chats]
            return {"accountResultIds": ids, "globalResultIds": [],
                    "users": users, "chats": chats,
                    "userStatusesById": statuses}, polls, False
        if method in ("searchMessagesGlobal", "searchMessagesInChat"):
            peer = p.get("peer") or {}
            data = b.json("GET", "/api/tg/search_messages", {
                "account": account, "q": p.get("query") or "",
                "chat": tt_to_phone_id(peer.get("id")) if method == "searchMessagesInChat" else None,
                "offset_id": p.get("offsetId"),
                "limit": int(p.get("limit") or 30)}, timeout=35)
            users, chats, statuses = build_users_chats(account, data)
            return {"messages": [build_message(
                                     account, m, polls,
                                     tt_chat_id=peer.get("id")
                                     if method == "searchMessagesInChat" else None)
                                 for m in data.get("messages") or []],
                    "users": users, "chats": chats,
                    "userStatusesById": statuses,
                    "totalCount": int(data.get("total") or 0),
                    "nextOffsetId": data.get("next_offset_id")}, polls, False
        if method == "sendMessage":
            return self.send_message(account, p, files), polls, False
        if method == "editMessage":
            chat = p.get("chat") or {}
            message = p.get("message") or {}
            data = b.json("POST", "/api/tg/edit", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "message_id": message.get("id"), "text": p.get("text") or "",
                "entities": entities_to_phone(p.get("entities"))})
            return build_message(account, data.get("message"), polls,
                                 tt_chat_id=chat.get("id")), polls, False
        if method == "deleteMessages":
            chat = p.get("chat") or {}
            b.json("POST", "/api/tg/delete", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "ids": p.get("messageIds") or [],
                "revoke": bool(p.get("shouldDeleteForAll"))})
            return True, polls, False
        if method in ("forwardMessages", "forwardApiMessages"):
            from_chat = (p.get("fromChat") or {}).get("id")
            to_chat = (p.get("toChat") or {}).get("id")
            slice_ = p.get("forwardedLocalMessagesSlice") or {}
            ids = slice_.get("messageIds") or \
                [m.get("id") for m in p.get("messages") or []]
            data = b.json("POST", "/api/tg/forward", json_body={
                "account": account, "from_chat": tt_to_phone_id(from_chat) or 0,
                "to_chat": tt_to_phone_id(to_chat) or 0,
                "ids": [int(i) for i in ids if i],
                "hide_sender": bool(p.get("noAuthors"))}, timeout=60)
            return [build_message(account, m, polls, tt_chat_id=to_chat)
                    for m in data.get("messages") or []], polls, False
        if method == "markMessageListRead":
            chat = p.get("chat") or {}
            b.json("POST", "/api/tg/read", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "max_id": int(p.get("maxId") or 0)})
            return True, polls, False
        if method == "markMessagesRead":
            chat = p.get("chat") or {}
            ids = p.get("messageIds") or []
            b.json("POST", "/api/tg/read", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "max_id": max(ids) if ids else 0})
            return True, polls, False
        if method == "sendMessageAction":
            peer = p.get("peer") or {}
            action = p.get("action") or {}
            b.json("POST", "/api/tg/typing", json_body={
                "account": account, "chat": tt_to_phone_id(peer.get("id")) or 0,
                "action": action.get("type") or "typing"}, timeout=10)
            return True, polls, False
        if method == "saveDraft":
            chat = p.get("chat") or {}
            draft = p.get("draft") or {}
            text = (draft.get("text") or {}).get("text") or ""
            b.json("POST", "/api/tg/draft", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "text": text}, timeout=10)
            return True, polls, False
        if method == "toggleChatPinned":
            chat = p.get("chat") or {}
            b.json("POST", "/api/tg/dialog_flags", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "pinned": bool(p.get("shouldBePinned"))})
            return True, polls, False
        if method == "toggleChatArchived":
            chat = p.get("chat") or {}
            b.json("POST", "/api/tg/dialog_flags", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "archived": bool(p.get("shouldBeArchived"))})
            return True, polls, False
        if method == "toggleDialogUnread":
            chat = p.get("chat") or {}
            b.json("POST", "/api/tg/dialog_flags", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "unread_mark": bool(p.get("hasUnreadMark"))})
            if not p.get("hasUnreadMark"):
                b.json("POST", "/api/tg/read", json_body={
                    "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                    "max_id": 0})
            return True, polls, False
        if method == "updateChatNotifySettings":
            chat = p.get("chat") or p.get("peer") or {}
            settings = p.get("notifySettings") or p.get("settings") or {}
            muted = bool(settings.get("mutedUntil"))
            b.json("POST", "/api/tg/dialog_flags", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "muted": muted})
            return True, polls, False
        if method == "sendReaction":
            chat = p.get("chat") or {}
            reactions = p.get("reactions") or []
            emoticon = None
            if reactions and reactions[0].get("type") == "emoji":
                emoticon = reactions[0].get("emoticon")
            data = b.json("POST", "/api/tg/react", json_body={
                "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                "message_id": p.get("messageId"), "reaction": emoticon})
            return build_message(account, data.get("message"), polls,
                                 tt_chat_id=chat.get("id")), polls, False
        if method == "fetchAvailableReactions":
            return {"reactions": [
                {"reaction": {"type": "emoji", "emoticon": e}, "title": e}
                for e in DEFAULT_REACTIONS]}, polls, False
        if method == "fetchMessageReactions":
            chat = p.get("chat") or {}
            data = b.json("GET", "/api/tg/message", {
                "account": account, "chat": tt_to_phone_id(chat.get("id")),
                "message_id": p.get("messageId")})
            msg = build_message(account, data.get("message"), polls,
                                tt_chat_id=chat.get("id"))
            return (msg or {}).get("reactions"), polls, False
        if method == "answerCallbackButton":
            data = b.json("POST", "/api/tg/press_button", json_body={
                "account": account, "chat": tt_to_phone_id(p.get("chatId")) or 0,
                "message_id": p.get("messageId"), "data": p.get("data")},
                timeout=30)
            result = {}
            if data.get("text"):
                result["message"] = data["text"]
            if data.get("alert"):
                result["isAlert"] = True
            if data.get("url"):
                result["url"] = data["url"]
            return result, polls, False
        if method == "joinChannel":
            b.json("POST", "/api/tg/join", json_body={
                "account": account, "chat": tt_to_phone_id(p.get("channelId")) or 0},
                timeout=30)
            return {"type": "ok"}, polls, False
        if method in ("leaveChannel", "deleteChat", "deleteHistory"):
            chat = p.get("chat") or {}
            cid = chat.get("id") or p.get("channelId")
            b.json("POST", "/api/tg/leave", json_body={
                "account": account, "chat": tt_to_phone_id(cid) or 0}, timeout=30)
            return True, polls, False
        if method in ("blockUser", "unblockUser"):
            user = p.get("user") or p.get("peer") or {}
            uid = user.get("id") or p.get("userId")
            b.json("POST", "/api/tg/block", json_body={
                "account": account, "chat": tt_to_phone_id(uid) or 0,
                "blocked": method == "blockUser"})
            return True, polls, False
        if method == "pinMessage":
            chat = p.get("chat") or {}
            try:
                b.json("POST", "/api/tg/pin", json_body={
                    "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                    "message_id": p.get("messageId"),
                    "unpin": bool(p.get("isUnpin"))})
            except PhoneError:
                return None, polls, True
            return True, polls, False
        if method == "fetchPinnedMessages":
            chat = p.get("chat") or {}
            data = b.json("GET", "/api/tg/history", {
                "account": account, "chat": tt_to_phone_id(chat.get("id")), "limit": 100})
            msgs = [build_message(account, m, polls, tt_chat_id=chat.get("id"))
                    for m in data.get("messages") or [] if m.get("pinned")]
            return {"messages": msgs, "users": [], "chats": []}, polls, False
        if method == "fetchMembers":
            chat = p.get("chat") or {}
            data = b.json("GET", "/api/tg/members", {
                "account": account, "chat": tt_to_phone_id(chat.get("id")),
                "filter": p.get("memberFilter"), "offset": p.get("offset") or 0,
                "limit": 100})
            members, users, statuses = [], [], {}
            for mem in data.get("members") or []:
                u = build_user(account, mem.get("user"))
                if not u:
                    continue
                users.append(u)
                statuses[u["id"]] = user_status(mem.get("user"))
                member = {"userId": u["id"]}
                if mem.get("role") == "owner":
                    member["isOwner"] = True
                elif mem.get("role") == "admin":
                    member["isAdmin"] = True
                members.append(member)
            return {"members": members, "users": users,
                    "userStatusesById": statuses,
                    "count": int(data.get("total") or len(members))}, polls, False
        if method == "fetchProfilePhotos":
            return {"photos": [], "count": 0}, polls, False
        if method == "fetchContactList":
            data = b.json("GET", "/api/tg/dialogs",
                          {"account": account, "limit": 100, "archived": 0})
            users, statuses = [], {}
            for d in data.get("dialogs") or []:
                if d.get("peer_type") == "user" and d.get("peer"):
                    u = build_user(account, d["peer"])
                    if u:
                        users.append(u)
                        statuses[u["id"]] = user_status(d["peer"])
            return {"users": users, "userStatusesById": statuses}, polls, False
        if method == "fetchCommonChats":
            return {"ids": [], "isFullyLoaded": True, "chats": []}, polls, False
        if method == "fetchPeerSettings":
            return {"settings": {}}, polls, False
        if method == "fetchTopics":
            return {"topics": [], "messages": [], "count": 0}, polls, False
        if method == "fetchAuthorizations":
            return {"authorizations": {}, "ttlDays": 180}, polls, False
        if method == "getPasswordInfo":
            return {"hasPassword": False}, polls, False
        if method in ("fetchPeerColors", "fetchPeerProfileColors"):
            return None, polls, False
        if method in ("fetchStickerSets", "fetchFeaturedStickerSets"):
            return {"sets": [], "hash": "0"}, polls, False
        if method in ("fetchRecentStickers", "fetchFavoriteStickers"):
            data = b.json("GET", "/api/tg/stickers", {"account": account})
            return {"hash": "0", "stickers": [
                self.sticker_from_phone(account, s)
                for s in data.get("stickers") or []]}, polls, False
        if method in ("searchStickers", "searchStickerSets", "searchStickersByEmoji"):
            data = b.json("GET", "/api/tg/stickers",
                          {"account": account, "q": p.get("query") or ""})
            return {"sets": [], "stickers": [
                self.sticker_from_phone(account, s)
                for s in data.get("stickers") or []]}, polls, False
        if method in ("fetchSavedGifs", "searchGifs"):
            data = b.json("GET", "/api/tg/gifs",
                          {"account": account, "q": p.get("query") or ""})
            return {"hash": "0", "gifs": [
                {"mediaType": "video", "id": "gif:%s" % g.get("media_id"),
                 "mimeType": g.get("mime") or "video/mp4",
                 "duration": int(g.get("duration") or 0), "fileName": "gif.mp4",
                 "width": g.get("width"), "height": g.get("height"),
                 "isGif": True, "size": int(g.get("size") or 0)}
                for g in data.get("gifs") or []]}, polls, False
        if method == "sendVote":
            chat = p.get("chat") or {}
            try:
                b.json("POST", "/api/tg/vote", json_body={
                    "account": account, "chat": tt_to_phone_id(chat.get("id")) or 0,
                    "message_id": p.get("messageId"),
                    "options": p.get("options") or []})
            except PhoneError:
                return None, polls, True
            return True, polls, False
        if method == "requestChatUpdate":
            chat = p.get("chat") or {}
            data = b.json("GET", "/api/tg/peer",
                          {"account": account, "id": tt_to_phone_id(chat.get("id"))})
            return None, polls, False
        return None, polls, True

    def sticker_from_phone(self, account, s):
        return {"mediaType": "sticker", "id": "sticker:%s" % s.get("media_id"),
                "stickerSetInfo": {"isMissing": True},
                "emoji": s.get("emoji"), "isLottie": False, "isVideo": False,
                "width": s.get("width") or 512, "height": s.get("height") or 512}

    def send_message(self, account, p, files):
        chat = p.get("chat") or {}
        tt_cid = chat.get("id")
        cid = tt_to_phone_id(tt_cid) or 0
        reply_to = None
        reply = p.get("replyInfo") or {}
        if reply.get("replyToMsgId"):
            reply_to = int(reply["replyToMsgId"])
        text = p.get("text") or ""
        polls = []
        if files:
            data = self.backend.json("POST", "/api/tg/send_media", json_body={
                "account": account, "chat": cid, "caption": text,
                "reply_to": reply_to}, files=files, timeout=120)
            return build_message(account, data.get("message"), polls, tt_chat_id=tt_cid)
        sticker = p.get("sticker") or {}
        gif = p.get("gif") or {}
        if str(sticker.get("id", "")).startswith("sticker:"):
            data = self.backend.json("POST", "/api/tg/send_sticker", json_body={
                "account": account, "chat": cid,
                "media_id": str(sticker["id"])[len("sticker:"):]}, timeout=60)
            return build_message(account, data.get("message"), polls, tt_chat_id=tt_cid)
        if str(gif.get("id", "")).startswith("gif:"):
            data = self.backend.json("POST", "/api/tg/send_gif", json_body={
                "account": account, "chat": cid,
                "media_id": str(gif["id"])[len("gif:"):]}, timeout=60)
            return build_message(account, data.get("message"), polls, tt_chat_id=tt_cid)
        data = self.backend.json("POST", "/api/tg/send", json_body={
            "account": account, "chat": cid, "text": text,
            "reply_to": reply_to,
            "entities": entities_to_phone(p.get("entities"))}, timeout=60)
        return build_message(account, data.get("message"), polls, tt_chat_id=tt_cid)

    # -- updates translation -------------------------------------------------
    def translate_event(self, account, event):
        """Phone change event -> list of tt ApiUpdate objects."""
        etype = event.get("type")
        raw_cid = event.get("chat_id")
        ptype = event.get("peer_type") or \
            (event.get("message") or {}).get("peer_type")
        cid = (phone_to_tt_id(raw_cid, ptype, account)
               if raw_cid is not None else None)
        unknown_negative = (raw_cid is not None and int(raw_cid) < 0
                            and not ptype
                            and (account, int(raw_cid)) not in _PEER_REGISTRY)
        polls = []
        if etype in ("new_message", "edit") and event.get("message"):
            msg = build_message(account, event["message"], polls,
                                tt_chat_id=cid)
            updates = []
            if polls:
                updates.append({"@type": "updateEntities", "polls": polls})
            if etype == "new_message":
                updates.append({"@type": "newMessage", "chatId": cid,
                                "id": msg["id"], "message": msg})
                updates.append({"@type": "updateChatLastMessage", "id": cid,
                                "lastMessage": msg})
            else:
                updates.append({"@type": "updateMessage", "chatId": cid,
                                "id": msg["id"], "isFull": True, "message": msg})
            return updates
        if etype == "delete":
            return [{"@type": "deleteMessages", "chatId": cid,
                     "ids": [int(i) for i in event.get("message_ids") or []]}]
        if etype == "read":
            return [{"@type": "updateThreadReadState", "chatId": cid,
                     "threadId": MAIN_THREAD_ID,
                     "readState": {
                         "lastReadInboxMessageId": event.get("read_inbox_max_id"),
                         "lastReadOutboxMessageId": event.get("read_outbox_max_id"),
                         "unreadCount": event.get("unread_count")}}]
        if etype == "typing":
            action = event.get("action") or "typing"
            status = None if action == "cancel" else {
                "type": action if action in ("typing", "recordAudio", "uploadPhoto",
                                             "uploadFile", "chooseSticker")
                else "typing",
                "timestamp": int(time.time())}
            return [{"@type": "updateChatTypingStatus", "id": cid,
                     "peerId": str(event.get("user_id") or cid),
                     "typingStatus": status}]
        if etype == "presence":
            return [{"@type": "updateUserStatus",
                     "userId": str(event.get("user_id")),
                     "status": {"type": "userStatusOnline",
                                    "expires": int(time.time()) + 300}
                     if event.get("online") else
                     {"type": "userStatusOffline",
                      "wasOnline": int(event.get("last_seen") or time.time())}}]
        if etype == "dialog":
            # velo33: NEVER requestSync here. Phone emits dialog events for
            # routine loads (media/dialogs/messages); requestSync refetches
            # dialogs, which emits more dialog events -> constant
            # "updating" loop that made velo32 unusable. Real changes
            # arrive as new_message/read/delete/edit events.
            return []
        if unknown_negative and etype in ("delete", "read", "typing"):
            return []
        if etype == "reaction" and event.get("message"):
            msg = build_message(account, event["message"], polls,
                                tt_chat_id=cid)
            return [{"@type": "updateMessage", "chatId": cid, "id": msg["id"],
                     "message": {"reactions": msg.get("reactions")}}]
        return []


# --------------------------------------------------------------------------
# HTTP layer
# --------------------------------------------------------------------------

ENTRY_PAGE = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>VeloGram — connect phone</title>
<style>
 body{font-family:system-ui,sans-serif;background:#0e1621;color:#fff;display:flex;
  align-items:center;justify-content:center;min-height:100vh;margin:0}
 .card{background:#17212b;padding:32px;border-radius:16px;max-width:420px;width:92%}
 h1{font-size:22px;margin:0 0 8px} p{color:#8b9bab;line-height:1.5}
 input{width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid #2b3a4a;
  background:#0e1621;color:#fff;font-size:16px;margin:12px 0}
 button{width:100%;padding:12px;border:0;border-radius:10px;background:#2b5278;color:#fff;
  font-size:16px;cursor:pointer} button:disabled{opacity:.5}
 #msg{margin-top:14px;min-height:24px} .err{color:#ff7b72} .ok{color:#7ee787}
</style></head><body><div class="card">
<h1>VeloGram</h1>
<p>Enter your phone's API address. The phone stays locked and aside;
everything loads from here. The address is remembered on this laptop.</p>
<input id="addr" placeholder="192.168.1.10:9010" autocomplete="off">
<button id="go">Connect</button>
<div id="msg"></div>
</div><script>
const addr=document.getElementById('addr'),msg=document.getElementById('msg'),
go=document.getElementById('go');
async function status(){
  try{const r=await fetch('/api/status');const d=await r.json();
    if(d.phone&&!addr.value)addr.value=d.phone.replace(/^https?:\\/\\//,'');
    if(d.reachable){msg.className='ok';msg.textContent='Phone reachable — loading…';
      location.reload();return;}
    if(d.phone){msg.className='err';
      msg.textContent='Phone unreachable at '+d.phone+' — retrying automatically…';}
  }catch(e){}
  setTimeout(status,3000);
}
go.onclick=async()=>{
  go.disabled=true;msg.className='';msg.textContent='Checking…';
  try{const r=await fetch('/api/phone',{method:'POST',
    headers:{'Content-Type':'application/json'},
    body:JSON.stringify({url:addr.value})});
    const d=await r.json();
    if(r.ok){msg.className='ok';msg.textContent='Connected — loading…';location.reload();}
    else{msg.className='err';msg.textContent=d.error||'Cannot reach phone';go.disabled=false;}
  }catch(e){msg.className='err';msg.textContent='Local server error';go.disabled=false;}
};
addr.addEventListener('keydown',e=>{if(e.key==='Enter')go.click();});
status();
</script></body></html>
"""

# Bootstrap injected before the tt module script: seeds fake sessions
# (slot = account index + 1) so tt boots straight into the main UI.
BOOTSTRAP_JS = """
(function () {
  var velo = window.__VELO__;
  if (!velo || !velo.accounts) return;
  try {
    velo.accounts.forEach(function (a) {
      var slot = a.account + 1;
      var key = 'account' + slot;
      var existing = {};
      try { existing = JSON.parse(localStorage.getItem(key) || '{}'); } catch (e) {}
      var name = (a.name || '').split(' ');
      var session = Object.assign({}, existing, {
        dcId: 2,
        userId: String(a.user_id || ''),
        firstName: name[0] || '',
        lastName: name.slice(1).join(' '),
        phone: a.phone || '',
        isPremium: !!a.isPremium,
        veloAccount: a.account,
      });
      if (a.avatarUri) session.avatarUri = a.avatarUri;
      localStorage.setItem(key, JSON.stringify(session));
    });
  } catch (e) { console.warn('[velo] session seed failed', e); }
})();
"""

MEDIA_SEMAPHORE = threading.BoundedSemaphore(8)   # media lane cap
API_SEMAPHORE = threading.BoundedSemaphore(32)    # text/API lane cap
GZIP_CACHE = {}
GZIP_LOCK = threading.Lock()


class App:
    def __init__(self, mock=False, media_port=8091):
        self.mock = mock
        self.media_port = media_port
        self.backend = MockPhone() if mock else RealPhone(read_phone)
        self.translator = Translator(self.backend)
        self._accounts_cache = (0, None)
        self._accounts_lock = threading.Lock()

    def phone_base(self):
        return "mock" if self.mock else read_phone()

    def reachable(self):
        if self.mock:
            return True
        base = read_phone()
        if not base:
            return False
        try:
            self.backend.json("GET", "/api/health", timeout=3)
            return True
        except PhoneError:
            try:
                self.backend.json("GET", "/api/tg/accounts", timeout=3)
                return True
            except PhoneError:
                return False

    def accounts(self, force=False):
        with self._accounts_lock:
            ts, cached = self._accounts_cache
            if cached is not None and not force and time.time() - ts < 30:
                return cached
        data = self.backend.json("GET", "/api/tg/accounts", timeout=10)
        if isinstance(data, dict):
            data = data.get("accounts") or []
        with self._accounts_lock:
            self._accounts_cache = (time.time(), data)
        return data


APP = None  # set in main()


def parse_multipart(body, content_type):
    """Minimal multipart/form-data parser -> (fields, files)."""
    m = re.search(r"boundary=(.+)$", content_type or "")
    if not m:
        return {}, {}
    boundary = m.group(1).strip().strip('"').encode()
    fields, files = {}, {}
    for part in body.split(b"--" + boundary):
        if b"\r\n\r\n" not in part:
            continue
        head, data = part.split(b"\r\n\r\n", 1)
        data = data.rstrip(b"\r\n")
        if data.endswith(b"--"):
            data = data[:-2].rstrip(b"\r\n")
        name_m = re.search(rb'name="([^"]+)"', head)
        if not name_m:
            continue
        name = name_m.group(1).decode()
        file_m = re.search(rb'filename="([^"]*)"', head)
        type_m = re.search(rb"Content-Type:\s*([^\r\n]+)", head, re.I)
        if file_m and file_m.group(1):
            files[name] = (file_m.group(1).decode(), data,
                           type_m.group(1).decode() if type_m
                           else "application/octet-stream")
        else:
            fields[name] = data.decode("utf-8", "replace")
    return fields, files


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "VeloWeb/32"

    # -- helpers ------------------------------------------------------------
    def _send(self, code, body, ctype="application/json", extra=None):
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
        elif isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def _sse_start(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "keep-alive")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()

    def _sse(self, event, data):
        payload = "event: %s\ndata: %s\n\n" % (event, json.dumps(data))
        self.wfile.write(payload.encode())
        self.wfile.flush()

    def log_message(self, fmt, *args):
        path = args[0] if args else ""
        if "/updates" in str(path) or "/badges" in str(path):
            return
        sys.stderr.write("%s %s\n" % (self.address_string(), fmt % args))

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Range")
        self.send_header("Access-Control-Max-Age", "86400")
        self.send_header("Content-Length", "0")
        self.end_headers()

    # -- routes ---------------------------------------------------------------
    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path, qs = parsed.path, urllib.parse.parse_qs(parsed.query)
        q = {k: v[0] for k, v in qs.items()}
        try:
            if path == "/api/status":
                self._send(200, {"ok": True, "mock": APP.mock,
                                 "phone": APP.phone_base() or None,
                                 "reachable": APP.reachable(),
                                 "distReady": os.path.isfile(
                                     os.path.join(DIST, "index.html"))})
            elif path == "/api/phone":
                self._send(200, {"ok": True, "url": APP.phone_base() or None})
            elif path == "/updates":
                self.handle_updates(int(q.get("account") or 0))
            elif path == "/badges":
                if q.get("format") == "json":
                    self._send(200, {"badges": self.badges()})
                else:
                    self.handle_badges()
            elif path == "/media":
                self.handle_media(q)
            elif path == "/velo-bootstrap.js":
                self.handle_bootstrap_js()
            elif path in ("/", "/index.html"):
                self.handle_index(q)
            else:
                self.handle_static(path)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except PhoneError as e:
            self._send(e.status, {"ok": False, "error": str(e)})
        except Exception as e:  # never hang silently
            self._send(500, {"ok": False, "error": "local server: %s" % e})

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        try:
            if path == "/api/phone":
                data = json.loads(self._body() or b"{}")
                url = normalize_phone(data.get("url") or "")
                if not url:
                    self._send(400, {"ok": False, "error": "enter the phone address, e.g. 192.168.1.10:9010"})
                    return
                probe = RealPhone(lambda: url)
                try:
                    probe.json("GET", "/api/health", timeout=4)
                except PhoneError:
                    try:
                        probe.json("GET", "/api/tg/accounts", timeout=4)
                    except PhoneError as e:
                        self._send(502, {"ok": False,
                                         "error": "cannot reach %s — is the phone server on? (%s)" % (url, e)})
                        return
                write_phone(url)
                APP._accounts_cache = (0, None)
                self._send(200, {"ok": True, "url": url})
            elif path == "/call":
                self.handle_call()
            else:
                self._send(404, {"ok": False, "error": "not found"})
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as e:
            self._send(500, {"ok": False, "error": "local server: %s" % e})

    # -- index / bootstrap ----------------------------------------------------
    def handle_index(self, q):
        index = os.path.join(DIST, "index.html")
        if not APP.mock and not read_phone():
            self._send(200, ENTRY_PAGE, "text/html; charset=utf-8")
            return
        if not os.path.isfile(index):
            self._send(200, ENTRY_PAGE.replace(
                "Enter your phone's API address.",
                "The official UI bundle (dist/) is not built yet. "
                "Phone entry still works; API endpoints are live."),
                "text/html; charset=utf-8")
            return
        if not APP.reachable():
            self._send(200, ENTRY_PAGE, "text/html; charset=utf-8")
            return
        with open(index, "r", encoding="utf-8") as f:
            html = f.read()
        # External same-origin script: tt's CSP is script-src 'self', so an
        # inline bootstrap would be blocked (__VELO__ undefined, account
        # sidebar empty). A classic script before the module script runs
        # first (modules are deferred), so sessions are seeded in time.
        inject = '<script src="/velo-bootstrap.js"></script>'
        html = re.sub(r"(<script[^>]+type=[\"']module[\"'])",
                      lambda m: inject + m.group(1), html, count=1)
        if "velo-bootstrap.js" not in html:
            html = html.replace("</head>", inject + "</head>", 1)
        self._send(200, html, "text/html; charset=utf-8")

    def handle_bootstrap_js(self):
        try:
            accounts = APP.accounts()
        except PhoneError:
            accounts = []
        velo = {"phoneBase": APP.phone_base(), "mock": APP.mock,
                "mediaBase": "http://%s:%d" % (self.headers.get("Host", "localhost")
                                               .split(":")[0], APP.media_port),
                "accounts": accounts}
        js = "window.__VELO__=%s;%s" % (json.dumps(velo), BOOTSTRAP_JS)
        self._send(200, js, "text/javascript; charset=utf-8")

    def handle_static(self, path):
        rel = urllib.parse.unquote(path).lstrip("/")
        full = os.path.normpath(os.path.join(DIST, rel))
        if not full.startswith(DIST) or not os.path.isfile(full):
            # SPA fallback for tt client routes
            if "." not in os.path.basename(rel):
                self.handle_index({})
                return
            self._send(404, {"ok": False, "error": "not found"})
            return
        ctype = mimetypes.guess_type(full)[0] or "application/octet-stream"
        if full.endswith(".js"):
            ctype = "text/javascript"
        elif full.endswith(".css"):
            ctype = "text/css"
        elif full.endswith(".wasm"):
            ctype = "application/wasm"
        with open(full, "rb") as f:
            body = f.read()
        headers = {}
        # Hashed assets are immutable; html/version are not (handled above).
        if re.search(r"-[A-Za-z0-9_-]{8,}\.", os.path.basename(full)):
            headers["Cache-Control"] = "public, max-age=31536000, immutable"
        if len(body) > 4096 and ctype.startswith(("text/", "application/json")) \
                and "gzip" in (self.headers.get("Accept-Encoding") or ""):
            with GZIP_LOCK:
                gz = GZIP_CACHE.get(full)
                if gz is None:
                    gz = gzip.compress(body, 6)
                    GZIP_CACHE[full] = gz
            body = gz
            headers["Content-Encoding"] = "gzip"
        self._send(200, body, ctype, headers)

    # -- /call ------------------------------------------------------------------
    def handle_call(self):
        ctype = self.headers.get("Content-Type") or ""
        files = None
        if ctype.startswith("multipart/form-data"):
            fields, files = parse_multipart(self._body(), ctype)
            account = int(fields.get("account") or 0)
            method = fields.get("method") or ""
            args = json.loads(fields.get("args") or "[]")
        else:
            data = json.loads(self._body() or b"{}")
            account = int(data.get("account") or 0)
            method = data.get("method") or ""
            args = data.get("args") or []
        started = time.time()
        with API_SEMAPHORE:
            try:
                result, polls, stub = APP.translator.call(account, method, args, files)
            except PhoneError as e:
                self._send(200, {"error": {"message": str(e), "code": e.status}})
                return
        elapsed = int((time.time() - started) * 1000)
        if elapsed > 2000 or stub:
            sys.stderr.write("[call] account=%d %s %dms%s\n"
                             % (account, method, elapsed, " STUB" if stub else ""))
        payload = {"result": result}
        if polls:
            payload["_polls"] = polls
        if stub:
            payload["stub"] = True
        self._send(200, payload)

    # -- SSE updates --------------------------------------------------------------
    def handle_updates(self, account):
        self._sse_start()
        since = -1  # velo33: start at current seq, never replay backlog
        first = True
        failures = 0
        last_gap_sync = 0
        while True:
            try:
                data = APP.backend.json("GET", "/api/tg/changes", {
                    "account": account, "since": since, "wait": 20}, timeout=30)
                failures = 0
                since = int(data.get("seq") or since)
                if first:
                    self._sse("ready", {"account": account})
                    first = False
                for event in data.get("events") or []:
                    if event.get("gap"):
                        # One coalesced resync per minute at most.
                        if time.time() - last_gap_sync > 60:
                            last_gap_sync = time.time()
                            self._sse("update", {"@type": "requestSync"})
                        continue
                    for update in APP.translator.translate_event(account, event):
                        self._sse("update", update)
                self._sse("ping", {"t": int(time.time())})
            except PhoneError as e:
                failures += 1
                # Flap guard: one transient failure must not flip the UI
                # into "connecting/updating". Only sustained failure does.
                if failures >= 3:
                    self._sse("phone_unreachable", {"error": str(e)})
                time.sleep(min(3 * failures, 15))
            except (BrokenPipeError, ConnectionResetError):
                return

    def badges(self):
        try:
            accounts = APP.accounts()
        except PhoneError:
            return []
        return [{"account": a.get("account"), "unread": a.get("unread_total") or 0}
                for a in accounts]

    def handle_badges(self):
        self._sse_start()
        last = None
        while True:
            try:
                current = self.badges()
                if current != last:
                    self._sse("badges", {"badges": current})
                    last = current
                else:
                    self._sse("ping", {"t": int(time.time())})
                time.sleep(15)
            except (BrokenPipeError, ConnectionResetError):
                return

    # -- media ----------------------------------------------------------------------
    def handle_media(self, q):
        """GET /media?account&url=photo<id>?size=x | avatar<peer>?<id> | document<id>
        Streams from the phone chunk by chunk; Range passed through untouched."""
        account = int(q.get("account") or 0)
        url = q.get("url") or ""
        range_header = self.headers.get("Range")
        thumb = 1 if ("size=s" in url or "size=m" in url or "size=c" in url) else None
        with MEDIA_SEMAPHORE:
            if url.startswith("avatar"):
                peer = re.match(r"avatar(-?\d+)", url)
                if not peer:
                    self._send(400, {"ok": False, "error": "bad avatar url"})
                    return
                status, headers, stream = APP.backend.open_stream(
                    "/api/tg/avatar",
                    {"account": account, "id": tt_to_phone_id(peer.group(1))},
                    range_header)
            else:
                m = re.match(r"(?:photo|document|sticker|video|audio|voice)"
                             r"v(\d+)_(-?\d+)_(\d+)", url)
                if not m:
                    self._send(400, {"ok": False, "error": "bad media url: %s" % url})
                    return
                m_account, chat_id, message_id = int(m.group(1)), m.group(2), m.group(3)
                status, headers, stream = APP.backend.open_stream(
                    "/api/tg/media",
                    {"account": m_account, "chat": tt_to_phone_id(chat_id),
                     "message_id": message_id, "thumb": thumb},
                    range_header)
            try:
                self.send_response(status)
                for h in ("Content-Type", "Content-Length", "Content-Range",
                          "Accept-Ranges", "ETag", "Cache-Control"):
                    v = headers.get(h) or headers.get(h.lower())
                    if v is not None:
                        self.send_header(h, v)
                if "Content-Length" not in headers and \
                        "content-length" not in {k.lower() for k in headers}:
                    self.send_header("Connection", "close")
                    self.close_connection = True
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("Access-Control-Expose-Headers",
                                 "Content-Range, Content-Length, Accept-Ranges")
                self.end_headers()
                while True:
                    chunk = stream.read(64 * 1024)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
            finally:
                try:
                    stream.close()
                except Exception:
                    pass


class MediaHandler(Handler):
    """Second origin (port+1) serving only /media so downloads never share
    the browser connection pool with text/API calls."""
    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        q = {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}
        try:
            if parsed.path == "/media":
                self.handle_media(q)
            else:
                self._send(404, {"ok": False, "error": "media origin: /media only"})
        except (BrokenPipeError, ConnectionResetError):
            pass
        except PhoneError as e:
            self._send(e.status, {"ok": False, "error": str(e)})


def main():
    global APP
    ap = argparse.ArgumentParser(description="VeloGram local web UI (official telegram-tt)")
    ap.add_argument("--phone", help="phone API address, e.g. http://192.168.1.10:9010")
    ap.add_argument("--port", type=int, default=8090)
    ap.add_argument("--media-port", type=int, default=None,
                    help="media origin port (default: port+1)")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--mock", action="store_true",
                    help="serve heavy fake data implementing the phone contract")
    args = ap.parse_args()
    if args.phone:
        write_phone(normalize_phone(args.phone))
    media_port = args.media_port or (args.port + 1)
    APP = App(mock=args.mock, media_port=media_port)
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    server.daemon_threads = True
    media_server = ThreadingHTTPServer((args.host, media_port), MediaHandler)
    media_server.daemon_threads = True
    threading.Thread(target=media_server.serve_forever, daemon=True).start()
    print("VeloGram web UI on http://%s:%d  (media origin :%d)"
          % (args.host, args.port, media_port))
    print("Phone API: %s" % ("MOCK (fake data)" if args.mock
                             else read_phone() or "(not set yet — open the page)"))
    print("Dist: %s" % ("ready" if os.path.isfile(os.path.join(DIST, "index.html"))
                        else "NOT BUILT yet (dist/index.html missing)"))
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
