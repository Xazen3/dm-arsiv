#!/usr/bin/env node
// Instagram DM yerel arsiv cekirdegi (Node >=22, yerlesik sqlite).
// Kaynaklar: notification | webhook | poll  -> ortak JSON olay formati.
// Yerel mesaj asla silinmez; uzaktan silinme remote_missing olarak isaretlenir.
import { DatabaseSync } from "node:sqlite";
import { createHash } from "node:crypto";
import { mkdirSync, readFileSync, appendFileSync, existsSync, writeFileSync, readdirSync, statSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import http from "node:http";

const ROOT = dirname(fileURLToPath(import.meta.url));
const DB_PATH = join(ROOT, "veri", "instagram_arsiv.db");
const CHATS_DIR = join(ROOT, "sohbetler");
mkdirSync(join(ROOT, "veri"), { recursive: true });
mkdirSync(CHATS_DIR, { recursive: true });

const db = new DatabaseSync(DB_PATH);
db.exec(`
CREATE TABLE IF NOT EXISTS conversations(
  id INTEGER PRIMARY KEY, chat_key TEXT UNIQUE NOT NULL, display_name TEXT NOT NULL,
  folder TEXT UNIQUE NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS messages(
  id INTEGER PRIMARY KEY, conversation_id INTEGER NOT NULL,
  platform_message_id TEXT, sender_name TEXT NOT NULL, sender_id TEXT,
  text TEXT NOT NULL DEFAULT '', ts TEXT NOT NULL, source TEXT NOT NULL DEFAULT 'unknown',
  dedup_hash TEXT UNIQUE NOT NULL, prev_hash TEXT NOT NULL DEFAULT '', row_hash TEXT NOT NULL,
  remote_missing INTEGER NOT NULL DEFAULT 0, deleted_remote_at TEXT,
  raw_json TEXT NOT NULL DEFAULT '{}', created_at TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS idx_msg_platform ON messages(platform_message_id);
CREATE TABLE IF NOT EXISTS media(
  id INTEGER PRIMARY KEY, message_id INTEGER NOT NULL, kind TEXT NOT NULL DEFAULT 'image',
  url TEXT, local_path TEXT, sha256 TEXT, status TEXT NOT NULL DEFAULT 'recorded');
`);
// media sema gocu: mime/boyut/kaybolan-suphesi/kaynak (eski DB'lerde sutun yoksa ekle)
{
  const cols = db.prepare("PRAGMA table_info(media)").all().map(r => r.name);
  for (const [name, def] of [["mime", "TEXT"], ["byte_size", "INTEGER"],
                             ["ephemeral", "INTEGER NOT NULL DEFAULT 0"], ["origin", "TEXT"]])
    if (!cols.includes(name)) db.exec(`ALTER TABLE media ADD COLUMN ${name} ${def}`);
}

const sha = s => createHash("sha256").update(s).digest("hex");
const nowISO = () => new Date().toISOString();
const slug = s => (String(s || "bilinmeyen").trim().replace(/[^\w\- ]+/gu, "")
  .replace(/\s+/g, "-").replace(/^-|-$/g, "").toLowerCase().slice(0, 48)) || "bilinmeyen";

// --- Telefon köprüsü (bridge): uygulama <-> motor komut kanalı ---
// Komutlar: veri/bridge/commands.jsonl (CLI yazar, serve teslim eder)
// Sonuçlar: veri/bridge/results.jsonl (serve yazar, CLI okur)
// Durumlar: veri/bridge/status/<cihaz>.json (serve yazar)
const BRIDGE_DIR = join(ROOT, "veri", "bridge");
const BRIDGE_CMDS = join(BRIDGE_DIR, "commands.jsonl");
const BRIDGE_RESULTS = join(BRIDGE_DIR, "results.jsonl");
mkdirSync(join(BRIDGE_DIR, "status"), { recursive: true });

function readJsonl(file) {
  if (!existsSync(file)) return [];
  return readFileSync(file, "utf8").split(/\n/).map(s => s.trim()).filter(Boolean)
    .map(s => { try { return JSON.parse(s); } catch { return null; } }).filter(Boolean);
}
const sanitizeDevice = s => String(s || "telefon").replace(/[^\w.\-]/g, "_").slice(0, 64) || "telefon";
function bridgeQueueCommand(cmdName, target = "all") {
  const cmd = { id: `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`, cmd: cmdName, target, created_at: nowISO() };
  appendFileSync(BRIDGE_CMDS, JSON.stringify(cmd) + "\n", "utf8");
  return cmd;
}
function bridgeAuthOk(req, u) {
  const expected = process.env.BRIDGE_TOKEN || "";
  if (!expected) return true;
  return req.headers["x-bridge-token"] === expected || u.searchParams.get("token") === expected;
}
const MAX_BODY_BYTES = 25 * 1024 * 1024; // base64 medya icin rahat ust sinir
async function readBody(req) {
  let body = "", n = 0;
  for await (const ch of req) {
    n += ch.length;
    if (n > MAX_BODY_BYTES) return null;
    body += ch;
  }
  return body;
}

function parseTs(ev) {
  const raw = ev.timestamp ?? ev.ts ?? Date.now();
  if (typeof raw === "number") return new Date(raw > 1e10 ? raw : raw * 1000).toISOString();
  const d = new Date(raw);
  return isNaN(d) ? nowISO() : d.toISOString();
}

function getConv(ev) {
  const display = String(ev.chat_name || ev.sender_name || "Bilinmeyen sohbet").trim();
  const chatKey = String(ev.chat_id || display);
  let row = db.prepare("SELECT * FROM conversations WHERE chat_key=?").get(chatKey);
  if (row) {
    if (row.display_name !== display)
      db.prepare("UPDATE conversations SET display_name=?,updated_at=? WHERE id=?").run(display, nowISO(), row.id);
    return db.prepare("SELECT * FROM conversations WHERE id=?").get(row.id);
  }
  const folder = `${slug(display)}-${sha(chatKey).slice(0, 6)}`;
  db.prepare("INSERT INTO conversations(chat_key,display_name,folder,created_at,updated_at) VALUES(?,?,?,?,?)")
    .run(chatKey, display, folder, nowISO(), nowISO());
  return db.prepare("SELECT * FROM conversations WHERE chat_key=?").get(chatKey);
}

// Inline medya (telefondan base64): sihirli baytlarla tur tahmin et, guvenme mime'a.
function sniffMime(buf) {
  if (!buf || buf.length < 4) return null;
  if (buf[0] === 0xff && buf[1] === 0xd8) return "image/jpeg";
  if (buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4e && buf[3] === 0x47) return "image/png";
  if (buf.toString("ascii", 0, 4) === "GIF8") return "image/gif";
  if (buf.toString("ascii", 0, 4) === "RIFF" && buf.toString("ascii", 8, 12) === "WEBP") return "image/webp";
  if (buf.toString("ascii", 4, 8) === "ftyp") return "video/mp4";
  return null;
}
const EXT_FOR_MIME = { "image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp",
  "image/gif": ".gif", "video/mp4": ".mp4", "video/webm": ".webm" };
function extForMime(mime, kind) {
  return EXT_FOR_MIME[mime] || (kind === "video" ? ".mp4" : ".jpg");
}
const MAX_INLINE_MEDIA_BYTES = 12 * 1024 * 1024; // cozulus sonrasi sinir

// data_base64 -> sohbet/medya/<sha16>.<ext>; donus [yol, sha256, mime, boyut] ya da hata firlatir.
function saveInlineMedia(b64, declaredMime, kind, dir) {
  const buf = Buffer.from(String(b64), "base64");
  if (!buf.length) throw new Error("bos medya");
  if (buf.length > MAX_INLINE_MEDIA_BYTES) throw new Error("medya cok buyuk: " + buf.length);
  const mime = sniffMime(buf) || declaredMime || (kind === "video" ? "video/mp4" : "image/jpeg");
  const h = sha(buf);
  mkdirSync(dir, { recursive: true });
  const p = join(dir, h.slice(0, 16) + extForMime(mime, kind));
  if (!existsSync(p)) writeFileSync(p, buf);
  return [p, h, mime, buf.length];
}

async function downloadMedia(url, dir) {
  mkdirSync(dir, { recursive: true });
  const r = await fetch(url, { headers: { "User-Agent": "Mozilla/5.0" } });
  if (!r.ok) throw new Error("HTTP " + r.status);
  const buf = Buffer.from(await r.arrayBuffer());
  const h = sha(buf);
  const ext = (new URL(url).pathname.match(/\.\w{2,5}$/) || [".bin"])[0];
  const p = join(dir, h.slice(0, 16) + ext);
  if (!existsSync(p)) appendFileSync(p, buf);
  return [p, h];
}

async function ingest(ev, { download = false } = {}) {
  const sender = String(ev.sender_name || ev.chat_name || "Bilinmeyen").trim();
  const text = ev.text || "";
  const ts = parseTs(ev);
  const platformId = ev.platform_message_id || ev.mid || null;
  const conv = getConv(ev);

  if (platformId) {
    const x = db.prepare("SELECT id FROM messages WHERE platform_message_id=?").get(String(platformId));
    if (x) return ["duplicate-platform", x.id];
  }
  if (ev.is_deleted) return ["delete-event", markDeleted(conv, platformId)];

  const mediaList = Array.isArray(ev.media) ? ev.media : [];
  // Metinsiz foto mesajlari ayni saniyede strlesmesin: medya parmak izi dedup'a girer.
  const mediaFp = mediaList.map(m => m.sha256 || m.url || m.kind || m.type || "media").join(",");
  const dedup = sha(`${conv.chat_key}|${sender}|${ts}|${text}|${mediaFp}`);
  const dup = db.prepare("SELECT id FROM messages WHERE dedup_hash=?").get(dedup);
  if (dup) return ["duplicate", dup.id];

  const prev = db.prepare("SELECT row_hash FROM messages WHERE conversation_id=? ORDER BY id DESC LIMIT 1").get(conv.id);
  const prevHash = prev?.row_hash || "";
  const rowHash = sha(`${prevHash}|${conv.chat_key}|${sender}|${ts}|${text}|${platformId || ""}|${mediaFp}`);
  const info = db.prepare(`INSERT INTO messages(conversation_id,platform_message_id,sender_name,sender_id,text,ts,source,
    dedup_hash,prev_hash,row_hash,raw_json,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)`)
    .run(conv.id, platformId && String(platformId), sender, ev.sender_id || null, text, ts,
      ev.source || "unknown", dedup, prevHash, rowHash, JSON.stringify(ev), nowISO());
  const msgId = Number(info.lastInsertRowid);
  const chatDir = join(CHATS_DIR, conv.folder);

  const mediaNotes = [];
  for (const m of mediaList) {
    const kind = m.kind || m.type || "image";
    const ephemeral = (ev.ephemeral_suspected || m.ephemeral) ? 1 : 0;
    let localPath = null, h = null, status = "recorded", mime = m.mime || null, size = m.size ?? null;
    if (typeof m.data_base64 === "string" && m.data_base64) {
      // Telefondan gelen byte: once telefonda saklandi, burada arsive yazilir.
      try {
        [localPath, h, mime, size] = saveInlineMedia(m.data_base64, mime, kind, join(chatDir, "medya"));
        status = "inline-saved";
        mediaNotes.push(`📷${kind}:${h.slice(0, 8)}${EXT_FOR_MIME[mime] || ""}`);
      } catch (e) { status = "inline-failed: " + e.message; mediaNotes.push(`⚠️${kind}(kayit hatasi)`); }
    } else if (download && m.url) {
      try {
        [localPath, h] = await downloadMedia(m.url, join(chatDir, "medya")); status = "downloaded";
        try { size = statSync(localPath).size; } catch {}
        mediaNotes.push(`📷${kind}:${h.slice(0, 8)}`);
      } catch (e) { status = "download-failed: " + e.message; mediaNotes.push(`⚠️${kind}(inemedi)`); }
    } else if (m.url) {
      status = "recorded-url"; mediaNotes.push(`${kind}(sadece-url)`);
    } else {
      // Bayt bildirimde yok (tek bakislikta tipik): dosya yok ama iz var.
      status = "missing-bytes"; mediaNotes.push(`⚠️${kind}(bayt-yok)`);
    }
    if (ephemeral) mediaNotes.push("tek-gonderimlik-suphesi");
    db.prepare("INSERT INTO media(message_id,kind,url,local_path,sha256,status,mime,byte_size,ephemeral,origin) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .run(msgId, kind, m.url || null, localPath, h || m.sha256 || null, status, mime, size, ephemeral, m.origin || ev.source || null);
  }

  mkdirSync(chatDir, { recursive: true });
  const mediaNote = mediaNotes.length ? ` [medya: ${mediaNotes.join(", ")}]` : "";
  appendFileSync(join(chatDir, ts.slice(0, 10) + ".txt"), `[${ts}] ${sender}: ${text}${mediaNote}\n`, "utf8");
  db.prepare("UPDATE conversations SET updated_at=? WHERE id=?").run(nowISO(), conv.id);
  return ["added", msgId];
}

function markDeleted(conv, platformId) {
  if (!platformId) return 0;
  const r = db.prepare("UPDATE messages SET remote_missing=1,deleted_remote_at=? WHERE conversation_id=? AND platform_message_id=?")
    .run(nowISO(), conv.id, String(platformId));
  return Number(r.changes);
}

function markMissing(chatId, presentIds) {
  const conv = db.prepare("SELECT * FROM conversations WHERE chat_key=?").get(String(chatId));
  if (!conv) return 0;
  const present = new Set(presentIds.map(String));
  const rows = db.prepare("SELECT id,platform_message_id FROM messages WHERE conversation_id=? AND platform_message_id IS NOT NULL AND remote_missing=0")
    .all(conv.id);
  let n = 0;
  for (const r of rows) if (!present.has(String(r.platform_message_id))) {
    db.prepare("UPDATE messages SET remote_missing=1,deleted_remote_at=? WHERE id=?").run(nowISO(), r.id); n++;
  }
  return n;
}

// Meta webhook govdesini ortak olaylara cevir
function webhookEvents(body) {
  const out = [];
  for (const entry of body.entry || []) for (const m of entry.messaging || []) {
    const msg = m.message || {};
    const sid = String(m.sender?.id || "webhook");
    out.push({
      source: "webhook", platform_message_id: msg.mid, chat_id: sid, chat_name: sid,
      sender_name: sid, sender_id: sid, text: msg.text || "", timestamp: m.timestamp,
      is_deleted: !!msg.is_deleted,
      media: (msg.attachments || []).filter(a => a.payload?.url)
        .map(a => ({ kind: a.type || "image", url: a.payload.url })),
    });
  }
  return out;
}

async function ingestAny(obj, opts) {
  const events = Array.isArray(obj?.entry) ? webhookEvents(obj) : [obj];
  const results = [];
  for (const e of events) results.push(await ingest(e, opts));
  return results;
}

const [cmd, arg, arg2] = process.argv.slice(2);
if (cmd === "ingest") {
  const lines = readFileSync(arg, "utf8").split(/\n/).map(s => s.trim()).filter(Boolean);
  for (const line of lines) console.log(await ingestAny(JSON.parse(line), { download: process.argv.includes("--download-media") }));
} else if (cmd === "mark-missing") {
  const idsIndex = process.argv.indexOf("--chat-id");
  const file = process.argv[process.argv.length - 1];
  const ids = readFileSync(file, "utf8").split(/\n/).map(s => s.trim()).filter(Boolean);
  console.log("isaretlendi:", markMissing(process.argv[idsIndex + 1], ids));
} else if (cmd === "search") {
  const rows = db.prepare(`SELECT c.display_name,m.ts,m.sender_name,m.text,m.remote_missing FROM messages m
    JOIN conversations c ON c.id=m.conversation_id WHERE m.text LIKE ? ORDER BY m.ts`).all(`%${arg}%`);
  for (const r of rows) console.log(`[${r.ts}] ${r.display_name}/${r.sender_name}: ${r.text}${r.remote_missing ? " [uzaktan silinmis olabilir]" : ""}`);
  console.log("--", rows.length, "sonuc");
} else if (cmd === "stats") {
  const c = db.prepare("SELECT COUNT(*) n FROM conversations").get().n;
  const m = db.prepare("SELECT COUNT(*) n FROM messages").get().n;
  const d = db.prepare("SELECT COUNT(*) n FROM messages WHERE remote_missing=1").get().n;
  const md = db.prepare("SELECT COUNT(*) n FROM media").get().n;
  const ep = db.prepare("SELECT COUNT(*) n FROM media WHERE ephemeral=1").get().n;
  console.log(`sohbet: ${c} | mesaj: ${m} | uzaktan kaybolan: ${d} | medya: ${md} (tek-gonderimlik suphesi: ${ep})`);
} else if (cmd === "serve") {
  const port = Number(arg) || 8787;
  const token = process.env.VERIFY_TOKEN || "degistir-bunu";
  const deliveredCmds = new Set();
  const deliveredFile = join(BRIDGE_DIR, "delivered.json");
  try { for (const id of JSON.parse(readFileSync(deliveredFile, "utf8"))) deliveredCmds.add(id); } catch {}
  const saveDelivered = () => { try { writeFileSync(deliveredFile, JSON.stringify([...deliveredCmds].slice(-500))); } catch {} };
  http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://x");
    if (req.method === "GET" && u.pathname === "/webhook") {
      const ok = u.searchParams.get("hub.mode") === "subscribe" && u.searchParams.get("hub.verify_token") === token;
      res.writeHead(ok ? 200 : 403, { "Content-Type": "text/plain" });
      return res.end(ok ? (u.searchParams.get("hub.challenge") || "") : "forbidden");
    }
    if (req.method === "POST" && u.pathname === "/webhook") {
      const body = await readBody(req);
      if (body === null) { res.writeHead(413); return res.end("body too large"); }
      try { console.log(await ingestAny(JSON.parse(body), {})); } catch (e) { console.error(e); }
      res.writeHead(200); return res.end("OK");
    }
    if (req.method === "POST" && u.pathname === "/ingest") { // bildirim dinleyiciden tek olay
      // BRIDGE_TOKEN set ise ingest de token ister; set degilse geri uyumlu acik (LAN-ozel varsayim).
      if (!bridgeAuthOk(req, u)) { res.writeHead(401); return res.end("unauthorized"); }
      const body = await readBody(req);
      if (body === null) { res.writeHead(413); return res.end("body too large"); }
      try { console.log(await ingestAny(JSON.parse(body), {})); } catch (e) { console.error(e); }
      res.writeHead(200); return res.end("OK");
    }
    // --- Köprü uçları ---
    if (req.method === "POST" && u.pathname === "/bridge/status") { // telefon kalp atışı + komut teslimi
      if (!bridgeAuthOk(req, u)) { res.writeHead(401); return res.end("unauthorized"); }
      const body = await readBody(req);
      if (body === null) { res.writeHead(413); return res.end("body too large"); }
      try {
        const st = JSON.parse(body || "{}");
        const device = sanitizeDevice(st.device);
        writeFileSync(join(BRIDGE_DIR, "status", device + ".json"), JSON.stringify({ ...st, server_seen_at: nowISO() }, null, 2));
        const pending = readJsonl(BRIDGE_CMDS)
          .filter(c => !deliveredCmds.has(c.id) && (!c.target || c.target === "all" || c.target === device));
        for (const c of pending) deliveredCmds.add(c.id);
        if (pending.length) saveDelivered(); // motor restart'ta ayni komutu iki kez teslim etme
        res.writeHead(200, { "Content-Type": "application/json" });
        return res.end(JSON.stringify({ commands: pending }));
      } catch (e) { res.writeHead(400); return res.end(String(e)); }
    }
    if (req.method === "POST" && u.pathname === "/bridge/result") { // komut sonucu
      if (!bridgeAuthOk(req, u)) { res.writeHead(401); return res.end("unauthorized"); }
      const body = await readBody(req);
      if (body === null) { res.writeHead(413); return res.end("body too large"); }
      try {
        appendFileSync(BRIDGE_RESULTS, JSON.stringify({ ...JSON.parse(body || "{}"), server_seen_at: nowISO() }) + "\n", "utf8");
        res.writeHead(200, { "Content-Type": "application/json" });
        return res.end(JSON.stringify({ ok: true }));
      } catch (e) { res.writeHead(400); return res.end(String(e)); }
    }
    if (req.method === "POST" && u.pathname === "/bridge/command") { // HTTP ile komut birak (CLI dosyasiz yol)
      if (!bridgeAuthOk(req, u)) { res.writeHead(401); return res.end("unauthorized"); }
      const body = await readBody(req);
      if (body === null) { res.writeHead(413); return res.end("body too large"); }
      try {
        const b = JSON.parse(body || "{}");
        const allowed = ["ping", "get_status", "scan_notifications", "scan_media", "self_test"];
        if (!allowed.includes(b.cmd)) { res.writeHead(400); return res.end("bilinmeyen komut: " + b.cmd); }
        const cmd = bridgeQueueCommand(b.cmd, b.target || "all");
        res.writeHead(200, { "Content-Type": "application/json" });
        return res.end(JSON.stringify({ ok: true, id: cmd.id }));
      } catch (e) { res.writeHead(400); return res.end(String(e)); }
    }
    if (req.method === "GET" && u.pathname === "/bridge/status") { // tarayici/curl ile durum gor
      if (!bridgeAuthOk(req, u)) { res.writeHead(401); return res.end("unauthorized"); }
      const dir = join(BRIDGE_DIR, "status");
      const devices = existsSync(dir) ? readdirSync(dir).filter(f => f.endsWith(".json"))
        .map(f => { try { return JSON.parse(readFileSync(join(dir, f), "utf8")); } catch { return null; } }).filter(Boolean) : [];
      const results = readJsonl(BRIDGE_RESULTS).slice(-20);
      res.writeHead(200, { "Content-Type": "application/json" });
      return res.end(JSON.stringify({ devices, results }, null, 2));
    }
    res.writeHead(404); res.end("not found");
  }).listen(port, () => console.log(`arsiv dinliyor: http://localhost:${port}/webhook (POST/GET) + /ingest`));
} else if (cmd === "bridge-send") {
  const name = arg || "ping";
  const target = arg2 || "all";
  const cmdObj = bridgeQueueCommand(name, target);
  console.log("komut kuyruga atildi:", JSON.stringify(cmdObj));
  console.log("serve calisiyorsa telefon en gec ~15 sn icinde alir; sonuc icin: node arsiv.mjs bridge-status");
} else if (cmd === "bridge-status") {
  const dir = join(BRIDGE_DIR, "status");
  const files = existsSync(dir) ? readdirSync(dir).filter(f => f.endsWith(".json")) : [];
  if (!files.length) console.log("(henuz cihaz durumu yok — telefonun serve adresine ulasabildiginden emin ol)");
  for (const f of files) {
    try { console.log("---", f, "---"); console.log(readFileSync(join(dir, f), "utf8")); } catch {}
  }
  const results = readJsonl(BRIDGE_RESULTS).slice(-10);
  console.log("--- son komut sonuclari ---");
  for (const r of results) console.log(JSON.stringify(r));
} else {
  console.log("kullanim: node arsiv.mjs ingest <dosya.jsonl> [--download-media] | mark-missing --chat-id <id> <ids.txt> | search <kelime> | stats | serve [port] | bridge-send <ping|get_status|scan_notifications|scan_media|self_test> [cihaz] | bridge-status");
}
