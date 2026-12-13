#!/usr/bin/env python3
"""
Instagram DM yerel arsak çekirdeği.
Kaynak bağımsız: bildirim dinleyici / resmi webhook / polling aynı JSON olayını üretir.
Yerel mesaj asla silinmez; uzaktan silinme sadece isaretlenir.
"""
import argparse, hashlib, json, re, sqlite3, sys, urllib.request
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent
DB_PATH = ROOT / "veri" / "instagram_arsiv.db"
CHATS_DIR = ROOT / "sohbetler"

SCHEMA = """
CREATE TABLE IF NOT EXISTS conversations(
  id INTEGER PRIMARY KEY,
  chat_key TEXT UNIQUE NOT NULL,
  display_name TEXT NOT NULL,
  folder TEXT UNIQUE NOT NULL,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS messages(
  id INTEGER PRIMARY KEY,
  conversation_id INTEGER NOT NULL REFERENCES conversations(id),
  platform_message_id TEXT,
  sender_name TEXT NOT NULL,
  sender_id TEXT,
  text TEXT NOT NULL DEFAULT '',
  ts TEXT NOT NULL,
  source TEXT NOT NULL DEFAULT 'unknown',
  dedup_hash TEXT UNIQUE NOT NULL,
  prev_hash TEXT NOT NULL DEFAULT '',
  row_hash TEXT NOT NULL,
  remote_missing INTEGER NOT NULL DEFAULT 0,
  deleted_remote_at TEXT,
  raw_json TEXT NOT NULL DEFAULT '{}',
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_msg_platform ON messages(platform_message_id);
CREATE INDEX IF NOT EXISTS idx_msg_ts ON messages(conversation_id, ts);
CREATE TABLE IF NOT EXISTS media(
  id INTEGER PRIMARY KEY,
  message_id INTEGER NOT NULL REFERENCES messages(id),
  kind TEXT NOT NULL DEFAULT 'image',
  url TEXT,
  local_path TEXT,
  sha256 TEXT,
  status TEXT NOT NULL DEFAULT 'recorded'
);
"""

def connect(db_path=DB_PATH):
    db_path.parent.mkdir(parents=True, exist_ok=True)
    con = sqlite3.connect(db_path)
    con.row_factory = sqlite3.Row
    con.executescript(SCHEMA)
    return con

def slug(name):
    s = re.sub(r"[^\w\- ]+", "", (name or "bilinmeyen").strip(), flags=re.UNICODE)
    s = re.sub(r"\s+", "-", s).strip("-").lower() or "bilinmeyen"
    return s[:48]

def now_iso():
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")

def parse_ts(ev):
    raw = ev.get("timestamp") or ev.get("ts") or now_iso()
    if isinstance(raw, (int, float)):  # epoch ms veya sn
        v = raw / 1000 if raw > 10_000_000_000 else raw
        return datetime.fromtimestamp(v).astimezone().isoformat(timespec="seconds")
    s = str(raw).replace("Z", "+00:00")
    try:
        dt = datetime.fromisoformat(s)
    except ValueError:
        return now_iso()
    if dt.tzinfo is None:
        dt = dt.astimezone()
    return dt.astimezone().isoformat(timespec="seconds")

def folder_for(chat_key, display_name):
    suffix = hashlib.sha256(chat_key.encode()).hexdigest()[:6]
    return f"{slug(display_name)}-{suffix}"

def get_or_create_conv(con, ev):
    display = (ev.get("chat_name") or ev.get("sender_name") or "Bilinmeyen sohbet").strip()
    chat_key = str(ev.get("chat_id") or display)
    row = con.execute("SELECT * FROM conversations WHERE chat_key=?", (chat_key,)).fetchone()
    if row:
        if row["display_name"] != display:  # isim degisebilir, klasor sabit kalir
            con.execute("UPDATE conversations SET display_name=?, updated_at=? WHERE id=?",
                        (display, now_iso(), row["id"]))
        return con.execute("SELECT * FROM conversations WHERE id=?", (row["id"],)).fetchone()
    folder = folder_for(chat_key, display)
    con.execute("INSERT INTO conversations(chat_key,display_name,folder,created_at,updated_at) VALUES(?,?,?,?,?)",
                (chat_key, display, folder, now_iso(), now_iso()))
    return con.execute("SELECT * FROM conversations WHERE chat_key=?", (chat_key,)).fetchone()

def download_media(url, dest_dir):
    dest_dir.mkdir(parents=True, exist_ok=True)
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=30) as r:
        data = r.read()
    sha = hashlib.sha256(data).hexdigest()
    ext = Path(urllib.parse.urlparse(url).path).suffix or ".bin"
    p = dest_dir / f"{sha[:16]}{ext}"
    if not p.exists():
        p.write_bytes(data)
    return str(p), sha

def ingest(con, ev, download=False):
    chat_name = (ev.get("chat_name") or ev.get("sender_name") or "Bilinmeyen").strip()
    sender = (ev.get("sender_name") or chat_name).strip()
    text = ev.get("text") or ""
    ts = parse_ts(ev)
    platform_id = str(ev.get("platform_message_id") or ev.get("mid") or "") or None
    source = ev.get("source") or "unknown"
    conv = get_or_create_conv(con, ev)
    chat_key = conv["chat_key"]

    if platform_id:
        cur = con.execute("SELECT id FROM messages WHERE platform_message_id=?", (platform_id,)).fetchone()
        if cur:
            return "duplicate-platform", cur["id"]

    dedup = hashlib.sha256(f"{chat_key}|{sender}|{ts}|{text}".encode()).hexdigest()
    cur = con.execute("SELECT id FROM messages WHERE dedup_hash=?", (dedup,)).fetchone()
    if cur:
        return "duplicate", cur["id"]

    # resmi webhook: silme bildirimi
    if ev.get("is_deleted"):
        return "delete-event-no-text", None

    prev = con.execute("SELECT row_hash FROM messages WHERE conversation_id=? ORDER BY id DESC LIMIT 1",
                       (conv["id"],)).fetchone()
    prev_hash = prev["row_hash"] if prev else ""
    row_hash = hashlib.sha256(
        f"{prev_hash}|{chat_key}|{sender}|{ts}|{text}|{platform_id or ''}".encode()).hexdigest()

    con.execute(
        """INSERT INTO messages(conversation_id,platform_message_id,sender_name,sender_id,text,ts,source,
           dedup_hash,prev_hash,row_hash,raw_json,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
        (conv["id"], platform_id, sender, ev.get("sender_id"), text, ts, source,
         dedup, prev_hash, row_hash, json.dumps(ev, ensure_ascii=False), now_iso()))
    msg_id = con.execute("SELECT last_insert_rowid()").fetchone()[0]

    # medya kaydi (+ istenirse aninda indirme: URL sureli!)
    chat_dir = CHATS_DIR / conv["folder"]
    for m in ev.get("media") or []:
        kind, url = m.get("kind") or m.get("type") or "image", m.get("url")
        local_path, sha, status = None, None, "recorded"
        if download and url:
            try:
                local_path, sha = download_media(url, chat_dir / "medya")
                status = "downloaded"
            except Exception as e:
                status = f"download-failed: {e}"
        con.execute("INSERT INTO media(message_id,kind,url,local_path,sha256,status) VALUES(?,?,?,?,?,?)",
                    (msg_id, kind, url, local_path, sha, status))

    # duz metin kronolojisi
    chat_dir.mkdir(parents=True, exist_ok=True)
    day = ts[:10]
    media_note = ""
    if ev.get("media"):
        media_note = " [medya: " + ", ".join((m.get("kind") or "image") for m in ev["media"]) + "]"
    line = f"[{ts}] {sender}: {text}{media_note}\n"
    with open(chat_dir / f"{day}.txt", "a", encoding="utf-8") as f:
        f.write(line)
    con.execute("UPDATE conversations SET updated_at=? WHERE id=?", (now_iso(), conv["id"]))
    con.commit()
    return "added", msg_id

def mark_missing(con, chat_id, present_ids):
    """Senkron: uzakta olmayan yerel mesajlari silme; remote_missing isaretle."""
    present = set(str(x) for x in present_ids)
    conv = con.execute("SELECT * FROM conversations WHERE chat_key=?", (str(chat_id),)).fetchone()
    if not conv:
        return 0
    rows = con.execute(
        "SELECT id, platform_message_id FROM messages WHERE conversation_id=? AND platform_message_id IS NOT NULL AND remote_missing=0",
        (conv["id"],)).fetchall()
    n = 0
    for r in rows:
        if r["platform_message_id"] not in present:
            con.execute("UPDATE messages SET remote_missing=1, deleted_remote_at=? WHERE id=?",
                        (now_iso(), r["id"]))
            n += 1
    con.commit()
    return n

def search(con, q):
    rows = con.execute(
        """SELECT c.display_name, m.ts, m.sender_name, m.text, m.remote_missing
           FROM messages m JOIN conversations c ON c.id=m.conversation_id
           WHERE m.text LIKE ? ORDER BY m.ts""", (f"%{q}%",)).fetchall()
    for r in rows:
        flag = " [uzaktan silinmis olabilir]" if r["remote_missing"] else ""
        print(f"[{r['ts']}] {r['display_name']} / {r['sender_name']}: {r['text']}{flag}")
    print(f"-- {len(rows)} sonuc")

def stats(con):
    c = con.execute("SELECT COUNT(*) FROM conversations").fetchone()[0]
    m = con.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
    d = con.execute("SELECT COUNT(*) FROM messages WHERE remote_missing=1").fetchone()[0]
    print(f"sohbet: {c} | mesaj: {m} | uzaktan kaybolan: {d}")

def main():
    ap = argparse.ArgumentParser(description="Instagram DM yerel arsiv cekirdegi")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("ingest"); p.add_argument("file"); p.add_argument("--download-media", action="store_true")
    p = sub.add_parser("mark-missing"); p.add_argument("--chat-id", required=True); p.add_argument("file",
                        help="uzakta HALA VAR olan platform_message_id'ler, satir basina bir tane")
    p = sub.add_parser("search"); p.add_argument("q")
    sub.add_parser("stats")
    a = ap.parse_args()
    con = connect()
    if a.cmd == "ingest":
        for line in Path(a.file).read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line:
                continue
            ev = json.loads(line)
            # Meta webhook govdesi verilirse mesajlara ac
            events = []
            if isinstance(ev.get("entry"), list):
                for entry in ev["entry"]:
                    for m in entry.get("messaging", []):
                        msg = m.get("message", {})
                        events.append({
                            "source": "webhook",
                            "platform_message_id": msg.get("mid"),
                            "chat_id": str(m.get("sender", {}).get("id", "")),
                            "chat_name": str(m.get("sender", {}).get("id", "webhook")),
                            "sender_name": str(m.get("sender", {}).get("id", "webhook")),
                            "sender_id": str(m.get("sender", {}).get("id", "")),
                            "text": msg.get("text", ""),
                            "timestamp": m.get("timestamp"),
                            "is_deleted": msg.get("is_deleted", False),
                            "media": [{"kind": x.get("type", "image"),
                                       "url": (x.get("payload") or {}).get("url")}
                                      for x in msg.get("attachments", []) if (x.get("payload") or {}).get("url")],
                        })
            else:
                events = [ev]
            for e in events:
                status, mid = ingest(con, e, download=a.download_media)
                print(status, mid)
    elif a.cmd == "mark-missing":
        ids = [l.strip() for l in Path(a.file).read_text(encoding="utf-8").splitlines() if l.strip()]
        print("isaretlendi:", mark_missing(con, a.chat_id, ids))
    elif a.cmd == "search":
        search(con, a.q)
    elif a.cmd == "stats":
        stats(con)

if __name__ == "__main__":
    main()
