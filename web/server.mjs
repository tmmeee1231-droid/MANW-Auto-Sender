import express from "express";
import helmet from "helmet";
import multer from "multer";
import { WebSocketServer } from "ws";
import {
  randomBytes, scrypt as scryptCallback, timingSafeEqual, createHash
} from "node:crypto";
import { promisify } from "node:util";
import path from "node:path";
import http from "node:http";

const scrypt = promisify(scryptCallback);
const app = express();
const server = http.createServer(app);
const wss = new WebSocketServer({ noServer: true });
const PORT = Number(process.env.PORT || 8080);
const PERSISTENCE_API_URL = String(process.env.PERSISTENCE_API_URL || "").replace(/\/+$/, "");
const PERSISTENCE_API_KEY = process.env.PERSISTENCE_API_KEY || "";
const SUPABASE_ANON_KEY = process.env.SUPABASE_ANON_KEY || "";
if (!PERSISTENCE_API_URL || !PERSISTENCE_API_KEY || !SUPABASE_ANON_KEY) {
  throw new Error("Set PERSISTENCE_API_URL, PERSISTENCE_API_KEY and SUPABASE_ANON_KEY.");
}
const sessions = new Map();
const viewers = new Set();
const deviceSockets = new Set();
const commands = [];
let state;

async function persistenceRequest(route, options = {}) {
  const response = await fetch(PERSISTENCE_API_URL + route, {
    method: options.method || "GET",
    headers: {
      apikey: SUPABASE_ANON_KEY,
      "x-manw-api-key": PERSISTENCE_API_KEY,
      ...(options.headers || {})
    },
    body: options.body
  });
  if (!response.ok) {
    const detail = (await response.text()).slice(0, 500);
    throw new Error("Persistent storage request failed (" + response.status + "): " + detail);
  }
  return response;
}
async function getStoredObject(file) {
  const response = await persistenceRequest("/storage/" + encodeURIComponent(file));
  return { buffer: Buffer.from(await response.arrayBuffer()), contentType: response.headers.get("content-type") || "application/octet-stream" };
}
async function putStoredObject(file, buffer, contentType) {
  await persistenceRequest("/storage/" + encodeURIComponent(file), {
    method: "PUT", headers: { "Content-Type": contentType || "application/octet-stream" }, body: buffer
  });
}
async function deleteStoredObject(file) {
  await persistenceRequest("/storage/" + encodeURIComponent(file), { method: "DELETE" });
}
async function loadState() {
  const response = await persistenceRequest("/state");
  const payload = await response.json();
  return payload.state || null;
}
async function hashPassword(password, salt = randomBytes(16).toString("hex")) {
  const key = await scrypt(password, salt, 64);
  return { salt, hash: Buffer.from(key).toString("hex") };
}
let saveQueue = Promise.resolve();
async function saveState() {
  const snapshot = JSON.stringify(state);
  const write = async () => {
    await persistenceRequest("/state", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ state: JSON.parse(snapshot) })
    });
  };
  saveQueue = saveQueue.then(write, write);
  return saveQueue;
}
state = await loadState();
if (!state) {
  const initial = process.env.INITIAL_ADMIN_PASSWORD;
  if (!initial || initial.length < 16) {
    throw new Error("Set INITIAL_ADMIN_PASSWORD (at least 16 characters) before starting.");
  }
  state = {
    password: await hashPassword(initial),
    deviceTokenHash: null,
    paired: false,
    lastSeen: null,
    cameraActive: false,
    accessibilityEnabled: false,
    battery: null,
    media: [],
    createdAt: new Date().toISOString()
  };
  await saveState();
}
if (!state.media) state.media = [];
if (!Array.isArray(state.logs)) state.logs = [];
if (!state.background || typeof state.background !== "object") state.background = null;
if (!state.network || typeof state.network !== "object") state.network = null;
// One-time administrator password rotation, supplied only through Railway's secret environment variables.
const requestedAdminPassword = process.env.MANW_RESET_ADMIN_PASSWORD;
if (requestedAdminPassword && requestedAdminPassword.length >= 10 && state.passwordResetMarker !== "manw-black-gate-v1") {
  state.password = await hashPassword(requestedAdminPassword);
  state.passwordResetMarker = "manw-black-gate-v1";
  await saveState();
}

app.disable("x-powered-by");
app.use(helmet({ contentSecurityPolicy: false, crossOriginEmbedderPolicy: false }));
app.use(express.json({ limit: "1mb" }));
app.use(express.static(path.join(process.cwd(), "web", "public"), { index: "index.html" }));

function parseCookies(header = "") {
  return Object.fromEntries(header.split(";").map(v => v.trim()).filter(Boolean).map(v => {
    const i = v.indexOf("="); return [v.slice(0, i), decodeURIComponent(v.slice(i + 1))];
  }));
}
function getSession(req) {
  const token = parseCookies(req.headers.cookie).manw_session;
  const session = token && sessions.get(token);
  if (!session || session.expires < Date.now()) return null;
  return session;
}
function requireAuth(req, res, next) {
  if (!getSession(req)) return res.status(401).json({ error: "سجّل الدخول أولاً" });
  next();
}
function requireDevice(req, res, next) {
  const token = req.headers["x-manw-device"] || req.query.device;
  if (!token || !state.deviceTokenHash) return res.status(401).json({ error: "الجهاز غير مقترن" });
  const actual = createHash("sha256").update(String(token)).digest();
  const expected = Buffer.from(state.deviceTokenHash, "hex");
  if (actual.length !== expected.length || !timingSafeEqual(actual, expected)) return res.status(401).json({ error: "رمز الجهاز غير صحيح" });
  next();
}
function cookie(res, value, maxAge) {
  res.setHeader("Set-Cookie", `manw_session=${encodeURIComponent(value)}; HttpOnly; Secure; SameSite=Strict; Path=/; Max-Age=${maxAge}`);
}
function broadcast(payload) {
  const data = JSON.stringify(payload);
  for (const ws of viewers) if (ws.readyState === 1) ws.send(data);
}
function addLog(message) {
  state.logs.unshift({ id: randomBytes(8).toString("hex"), message: String(message).slice(0, 240), createdAt: new Date().toISOString() });
  state.logs = state.logs.slice(0, 300);
  saveState().catch(() => {});
  broadcast({ type: "logs" });
}

app.post("/api/login", async (req, res) => {
  const password = String(req.body?.password || "");
  if (password.length > 256) return res.status(400).json({ error: "بيانات غير صالحة" });
  const candidate = await scrypt(password, state.password.salt, 64);
  const expected = Buffer.from(state.password.hash, "hex");
  if (expected.length !== candidate.length || !timingSafeEqual(expected, Buffer.from(candidate))) {
    await new Promise(r => setTimeout(r, 500));
    return res.status(401).json({ error: "كلمة المرور غير صحيحة" });
  }
  const token = randomBytes(32).toString("base64url");
  sessions.set(token, { expires: Date.now() + 12 * 60 * 60 * 1000 });
  cookie(res, token, 12 * 60 * 60);
  res.json({ ok: true });
});
app.post("/api/logout", requireAuth, (req, res) => {
  const token = parseCookies(req.headers.cookie).manw_session;
  sessions.delete(token); cookie(res, "", 0); res.json({ ok: true });
});
app.get("/api/session", (req, res) => res.json({ authenticated: !!getSession(req) }));
app.post("/api/password", requireAuth, async (req, res) => {
  const current = String(req.body?.currentPassword || "");
  const next = String(req.body?.newPassword || "");
  const candidate = await scrypt(current, state.password.salt, 64);
  if (!timingSafeEqual(Buffer.from(candidate), Buffer.from(state.password.hash, "hex"))) return res.status(403).json({ error: "كلمة المرور الحالية غير صحيحة" });
  if (next.length < 10 || next.length > 128) return res.status(400).json({ error: "استخدم كلمة مرور من 10 إلى 128 حرفًا" });
  state.password = await hashPassword(next); await saveState();
  sessions.clear(); cookie(res, "", 0);
  res.json({ ok: true, message: "تم تغيير كلمة المرور. سجّل الدخول من جديد." });
});
app.get("/api/status", requireAuth, (req, res) => res.json({
  paired: !!state.paired,
  lastSeen: state.lastSeen,
  cameraActive: !!state.cameraActive,
  accessibilityEnabled: !!state.accessibilityEnabled,
  battery: state.battery,
  network: state.network || null,
  mediaCount: state.media.length,
  serverTime: new Date().toISOString()
}));
app.get("/api/location", requireAuth, (_req, res) => res.json({ location: state.lastLocation || null }));
app.post("/api/device/location", requireDevice, async (req, res) => {
  const latitude = Number(req.body?.latitude), longitude = Number(req.body?.longitude);
  const accuracy = Number(req.body?.accuracy), timestamp = Number(req.body?.timestamp);
  if (!Number.isFinite(latitude) || latitude < -90 || latitude > 90 ||
      !Number.isFinite(longitude) || longitude < -180 || longitude > 180 ||
      !Number.isFinite(accuracy) || accuracy < 0 || !Number.isFinite(timestamp)) {
    return res.status(400).json({ error: "بيانات الموقع غير صالحة" });
  }
  state.lastLocation = { latitude, longitude, accuracy: Math.min(accuracy, 100000), timestamp, receivedAt: new Date().toISOString() };
  await saveState(); broadcast({ type: "location" }); res.json({ ok: true });
});
app.get("/api/media", requireAuth, (req, res) => res.json({ items: state.media.slice(0, 100) }));
function safeMediaItem(id) {
  const item = state.media.find(x => x.id === id);
  if (!item || typeof item.file !== "string" || path.basename(item.file) !== item.file) return null;
  return item;
}
async function removeGalleryImage(item) {
  if (!item || typeof item.type !== "string" || !item.type.startsWith("image/")) return false;
  await deleteStoredObject(item.file);
  state.media = state.media.filter(x => x.id !== item.id);
  return true;
}
app.get("/api/media/:id/download", requireAuth, async (req, res) => {
  const item = safeMediaItem(req.params.id);
  if (!item) return res.sendStatus(404);
  try {
    const stored = await getStoredObject(item.file);
    res.setHeader("Content-Type", stored.contentType);
    res.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encodeURIComponent(item.name || "MANW-image"));
    res.send(stored.buffer);
  } catch (error) { res.sendStatus(404); }
});
app.delete("/api/media/:id", requireAuth, async (req, res) => {
  const item = safeMediaItem(req.params.id);
  if (!item || !String(item.type || "").startsWith("image/")) return res.status(404).json({ error: "الصورة غير موجودة" });
  try {
    await removeGalleryImage(item);
    await saveState();
    addLog("تم حذف صورة من معرض الموقع");
    broadcast({ type: "media" });
    res.json({ ok: true, deletedCount: 1 });
  } catch (error) {
    console.error("Gallery image deletion failed:", error);
    res.status(500).json({ error: "تعذر حذف الصورة من مساحة تخزين الموقع" });
  }
});
app.post("/api/media/delete-selected", requireAuth, async (req, res) => {
  const ids = Array.isArray(req.body?.ids) ? [...new Set(req.body.ids.map(String))].slice(0, 100) : [];
  if (!ids.length || ids.some(id => id.length > 128)) return res.status(400).json({ error: "حدد صورة واحدة على الأقل" });
  let deletedCount = 0;
  const failedIds = [];
  for (const id of ids) {
    const item = safeMediaItem(id);
    if (!item || !String(item.type || "").startsWith("image/")) { failedIds.push(id); continue; }
    try {
      if (await removeGalleryImage(item)) deletedCount++;
    } catch (error) {
      console.error("Selected gallery image deletion failed:", error);
      failedIds.push(id);
    }
  }
  await saveState();
  if (deletedCount) {
    addLog("تم حذف " + deletedCount + " صورة محددة من معرض الموقع");
    broadcast({ type: "media" });
  }
  res.json({ ok: failedIds.length === 0, deletedCount, failedCount: failedIds.length });
});
app.post("/api/media/cleanup", requireAuth, async (req, res) => {
  const days = Number(req.body?.days);
  if (!Number.isInteger(days) || days < 1 || days > 3650) {
    return res.status(400).json({ error: "عدد الأيام يجب أن يكون رقمًا صحيحًا من 1 إلى 3650" });
  }
  const cutoff = Date.now() - days * 24 * 60 * 60 * 1000;
  const retained = [];
  let deletedCount = 0;
  let failedCount = 0;
  for (const item of state.media) {
    const createdAt = Date.parse(item.createdAt);
    const isOldImage = typeof item.type === "string" && item.type.startsWith("image/") &&
      Number.isFinite(createdAt) && createdAt < cutoff;
    if (!isOldImage || typeof item.file !== "string" || path.basename(item.file) !== item.file) {
      retained.push(item);
      continue;
    }
    try {
      await deleteStoredObject(item.file);
      deletedCount++;
    } catch (error) {
      failedCount++;
      retained.push(item);
    }
  }
  state.media = retained;
  await saveState();
  if (deletedCount) {
    addLog("تم حذف " + deletedCount + " صورة قديمة من معرض الموقع");
    broadcast({ type: "media" });
  }
  res.json({ ok: failedCount === 0, deletedCount, failedCount });
});
app.get("/api/logs", requireAuth, (req, res) => res.json({ items: state.logs.slice(0, 100) }));
app.delete("/api/logs", requireAuth, async (req, res) => { state.logs = []; commands.length = 0; await saveState(); broadcast({ type: "logs" }); res.json({ ok: true }); });
app.get("/api/media/:id", requireAuth, async (req, res) => {
  const item = safeMediaItem(req.params.id);
  if (!item) return res.sendStatus(404);
  try {
    const stored = await getStoredObject(item.file);
    res.setHeader("Content-Type", stored.contentType);
    res.setHeader("Cache-Control", "private, no-store");
    res.send(stored.buffer);
  } catch (error) { res.sendStatus(404); }
});
const upload = multer({ storage: multer.memoryStorage(), limits: { fileSize: 40 * 1024 * 1024, files: 1 } });
const backgroundUpload = multer({
  storage: multer.memoryStorage(),
  limits: { fileSize: 8 * 1024 * 1024, files: 1 },
  fileFilter: (_req, file, cb) => cb(null, ["image/jpeg", "image/png", "image/webp", "image/gif"].includes(file.mimetype))
});
app.get("/api/settings/background", requireAuth, (_req, res) => {
  const file = state.background?.file;
  res.json({ exists: !!file, updatedAt: state.background?.updatedAt || null });
});
app.get("/api/settings/background/image", requireAuth, async (req, res) => {
  const file = state.background?.file;
  if (!file || path.basename(file) !== file) return res.sendStatus(404);
  try {
    const stored = await getStoredObject(file);
    res.setHeader("Content-Type", stored.contentType);
    res.setHeader("Cache-Control", "private, no-store");
    res.send(stored.buffer);
  } catch (error) { res.sendStatus(404); }
});
app.post("/api/settings/background", requireAuth, backgroundUpload.single("file"), async (req, res) => {
  if (!req.file) return res.status(400).json({ error: "اختار صورة JPG أو PNG أو WEBP أو GIF" });
  const previous = state.background;
  const ext = ({ "image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp", "image/gif": ".gif" })[req.file.mimetype];
  const file = randomBytes(16).toString("hex") + ext;
  try {
    await putStoredObject(file, req.file.buffer, req.file.mimetype);
    state.background = { file, updatedAt: new Date().toISOString() };
    await saveState();
    if (previous?.file && path.basename(previous.file) === previous.file) await deleteStoredObject(previous.file);
    res.json({ ok: true, updatedAt: state.background.updatedAt });
  } catch (error) {
    state.background = previous || null;
    await deleteStoredObject(file).catch(() => {});
    res.status(500).json({ error: "تعذر حفظ الخلفية على التخزين الدائم" });
  }
});
app.delete("/api/settings/background", requireAuth, async (_req, res) => {
  const previous = state.background;
  state.background = null;
  try {
    await saveState();
    if (previous?.file && path.basename(previous.file) === previous.file) await deleteStoredObject(previous.file);
    res.json({ ok: true });
  } catch (error) {
    state.background = previous || null;
    res.status(500).json({ error: "تعذر إعادة الخلفية الافتراضية" });
  }
});

app.post("/api/device/pair-code", requireAuth, (_req, res) => {
  const code = randomBytes(4).toString("hex").toUpperCase();
  pairCodes.set(code, Date.now() + 5 * 60 * 1000);
  res.json({ code, expiresInSeconds: 300 });
});
const pairCodes = new Map();
app.post("/api/device/pair", async (req, res) => {
  const code = String(req.body?.code || "").toUpperCase();
  const expires = pairCodes.get(code);
  if (!expires || expires < Date.now()) return res.status(403).json({ error: "رمز الاقتران غير صالح أو انتهت صلاحيته" });
  pairCodes.delete(code);
  const token = randomBytes(32).toString("base64url");
  state.deviceTokenHash = createHash("sha256").update(token).digest("hex");
  state.paired = true; await saveState();
  res.json({ deviceToken: token });
});
app.post("/api/device/heartbeat", requireDevice, async (req, res) => {
  state.lastSeen = new Date().toISOString();
  if (Number.isFinite(req.body?.battery)) state.battery = Math.max(0, Math.min(100, req.body.battery));
  if (typeof req.body?.cameraActive === "boolean") state.cameraActive = req.body.cameraActive;
  if (typeof req.body?.accessibilityEnabled === "boolean") state.accessibilityEnabled = req.body.accessibilityEnabled;
  const n = req.body?.network;
  if (n && typeof n === "object") {
    state.network = {
      type: typeof n.type === "string" ? n.type.slice(0, 32) : "غير متاح",
      downstreamKbps: Number.isFinite(n.downstreamKbps) ? Math.max(0, Math.min(10000000, n.downstreamKbps)) : 0,
      upstreamKbps: Number.isFinite(n.upstreamKbps) ? Math.max(0, Math.min(10000000, n.upstreamKbps)) : 0,
      signalDbm: Number.isFinite(n.signalDbm) ? Math.max(-160, Math.min(0, n.signalDbm)) : null,
      latencyMs: Number.isFinite(n.latencyMs) ? Math.max(0, Math.min(120000, n.latencyMs)) : 0,
      updatedAt: new Date().toISOString()
    };
  }
  await saveState(); broadcast({ type: "status" }); res.json({ ok: true });
});
app.get("/api/device/commands", requireDevice, (_req, res) => {
  res.json({ commands: commands.splice(0, 10) });
});
app.post("/api/device/media", requireDevice, upload.single("file"), async (req, res) => {
  if (!req.file) return res.status(400).json({ error: "الملف مفقود" });
  const file = randomBytes(16).toString("hex") + path.extname(req.file.originalname).slice(0, 8);
  await putStoredObject(file, req.file.buffer, req.file.mimetype);
  const item = { id: randomBytes(12).toString("hex"), file, name: path.basename(req.file.originalname), type: req.file.mimetype, size: req.file.size, createdAt: new Date().toISOString() };
  state.media.unshift(item); state.media = state.media.slice(0, 500);
  addLog("تم رفع وسيط جديد: " + item.name);
  await saveState(); broadcast({ type: "media", item }); res.json({ ok: true, item });
});
app.post("/api/device/media/:id/text", requireDevice, async (req, res) => {
  const item = state.media.find(x => x.id === req.params.id);
  if (!item) return res.sendStatus(404);
  const extractedText = typeof req.body?.text === "string" ? req.body.text.slice(0, 8000) : "";
  if (!extractedText.trim()) return res.status(400).json({ error: "النص المستخرج فارغ" });
  item.extractedText = extractedText;
  item.textUpdatedAt = new Date().toISOString();
  await saveState();
  broadcast({ type: "media_text", id: item.id, text: item.extractedText });
  res.json({ ok: true });
});
app.post("/api/control", requireAuth, (req, res) => {
  const allowed = new Set(["camera_start", "camera_front_start", "camera_stop", "capture", "capture_front", "capture_back", "focus_center", "focus_point", "zoom", "audio_start", "audio_stop", "record_start", "record_stop", "whatsapp_open", "screen_start", "screen_stop", "accessibility_settings", "location_request", "location_stop", "session_stop"]);
  const command = String(req.body?.command || "");
  if (!allowed.has(command)) return res.status(400).json({ error: "أمر غير مدعوم" });
  if (!state.paired) return res.status(409).json({ error: "اربط الهاتف أولاً من التطبيق" });
  const payload = {};
  if (command === "zoom") {
    const value = Number(req.body?.value);
    if (!Number.isFinite(value)) return res.status(400).json({ error: "قيمة التقريب غير صالحة" });
    payload.value = Math.max(0, Math.min(1, value));
  }
  if (command === "focus_point") {
    const x = Number(req.body?.x), y = Number(req.body?.y);
    if (!Number.isFinite(x) || !Number.isFinite(y)) return res.status(400).json({ error: "نقطة التركيز غير صالحة" });
    payload.x = Math.max(0, Math.min(1, x));
    payload.y = Math.max(0, Math.min(1, y));
  }
  if (command === "whatsapp_open") {
    const phone = String(req.body?.phone || "").replace(/[^0-9]/g, "");
    const message = String(req.body?.message || "").slice(0, 1000);
    if (phone.length < 8 || phone.length > 15) return res.status(400).json({ error: "اكتب رقم واتساب دوليًا صحيحًا من 8 إلى 15 رقمًا" });
    payload.phone = phone;
    payload.message = message;
  }
  const queuedCommand = command === "zoom" ? "zoom:" + payload.value : command === "focus_point" ? "focus_point:" + payload.x + ":" + payload.y : command;
  const realtimeCommands = new Set(["capture", "camera_stop", "focus_center", "focus_point", "zoom", "audio_stop", "session_stop"]);
  let delivered = false;
  if (realtimeCommands.has(command)) {
    const message = JSON.stringify({ type: "remote_command", command: queuedCommand });
    for (const device of deviceSockets) {
      if (device.readyState === 1) {
        try { device.send(message); delivered = true; } catch {}
      }
    }
  }
  if (!delivered) {
    commands.push({ id: randomBytes(8).toString("hex"), command: queuedCommand, ...payload, createdAt: new Date().toISOString() });
  }
  addLog("إرسال أمر إلى الهاتف: " + command);
  broadcast({ type: "command", command });
  res.json({ ok: true, queued: !delivered, delivered });
});
app.get("/api/events", requireAuth, (req, res) => {
  res.setHeader("Content-Type", "text/event-stream");
  res.setHeader("Cache-Control", "no-cache");
  res.setHeader("Connection", "keep-alive");
  res.write("event: ready\ndata: {}\n\n");
  const timer = setInterval(() => res.write(": keepalive\n\n"), 20000);
  req.on("close", () => clearInterval(timer));
});

server.on("upgrade", (req, socket, head) => {
  const url = new URL(req.url, "http://localhost");
  const cookies = parseCookies(req.headers.cookie);
  const session = sessions.get(cookies.manw_session);
  if (url.pathname === "/ws/view" && session && session.expires > Date.now()) {
    wss.handleUpgrade(req, socket, head, ws => {
      viewers.add(ws);
      ws.on("message", raw => {
        try {
          const msg = JSON.parse(raw.toString());
          if (msg.type !== "remote_input") return;
          const p = msg.payload || {};
          const action = String(p.action || "");
          if (!["tap", "swipe", "text", "back", "home"].includes(action)) return;
          if (action === "text" && (typeof p.value !== "string" || p.value.length > 1000)) return;
          const clean = { action };
          for (const key of ["x","y","x1","y1","x2","y2","duration"]) {
            if (Number.isFinite(p[key])) clean[key] = Math.max(0, Math.min(key === "duration" ? 1200 : 1, p[key]));
          }
          if (action === "text") clean.value = p.value;
          const payload = JSON.stringify({ type: "remote_input", payload: clean });
          for (const device of deviceSockets) if (device.readyState === 1) device.send(payload);
        } catch {}
      });
      ws.on("close", () => viewers.delete(ws));
    });
    return;
  }
  if (url.pathname === "/ws/device") {
    const token = url.searchParams.get("device") || "";
    const actual = createHash("sha256").update(token).digest();
    const expected = state.deviceTokenHash ? Buffer.from(state.deviceTokenHash, "hex") : Buffer.alloc(0);
    if (expected.length && actual.length === expected.length && timingSafeEqual(actual, expected)) {
      wss.handleUpgrade(req, socket, head, ws => {
        deviceSockets.add(ws);
        ws.on("message", data => {
          try {
            const msg = JSON.parse(data.toString());
            if ((msg.type === "frame" || msg.type === "screen_frame") && typeof msg.jpeg === "string" && msg.jpeg.length < 2_000_000) broadcast({ type: "frame", source: msg.type, jpeg: msg.jpeg });
            if (msg.type === "audio_frame" && typeof msg.pcm === "string" && msg.pcm.length > 0 && msg.pcm.length < 20_000) {
              broadcast({ type: "audio_frame", pcm: msg.pcm, sampleRate: 16000 });
            }
            if (msg.type === "audio_status") broadcast({ type: "audio_status", active: !!msg.active });
            if (msg.type === "remote_input_result") broadcast({ type: "remote_input_result", accepted: !!msg.accepted, action: String(msg.action || ""), reason: String(msg.reason || "") });
            if (msg.type === "status") { state.lastSeen = new Date().toISOString(); state.cameraActive = !!msg.cameraActive; if (typeof msg.accessibilityEnabled === "boolean") state.accessibilityEnabled = msg.accessibilityEnabled; if (Number.isFinite(msg.battery)) state.battery = msg.battery; saveState().catch(() => {}); }
          } catch {}
        });
        ws.on("close", () => deviceSockets.delete(ws));
      });
      return;
    }
  }
  socket.write("HTTP/1.1 401 Unauthorized\r\n\r\n"); socket.destroy();
});

app.get("/healthz", (_req, res) => res.status(200).json({ ok: true, service: "manw-control-center" }));
server.listen(PORT, "0.0.0.0", () => console.log(`MANW Control listening on ${PORT}`));
