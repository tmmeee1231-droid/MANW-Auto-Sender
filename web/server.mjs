import express from "express";
import helmet from "helmet";
import multer from "multer";
import {
  randomBytes, scrypt as scryptCallback, timingSafeEqual, createHash
} from "node:crypto";
import { promisify } from "node:util";
import path from "node:path";
import http from "node:http";

const scrypt = promisify(scryptCallback);
const app = express();
const server = http.createServer(app);
const portCandidates = [process.env.PORT, process.env.SERVER_PORT, process.env.ENZONIC_PORT, "3000"]
  .map(value => Number.parseInt(String(value || ""), 10))
  .filter(value => Number.isInteger(value) && value > 0 && value < 65536);
const PORT = portCandidates[0];
const PERSISTENCE_API_URL = String(process.env.PERSISTENCE_API_URL || "").replace(/\/+$/, "");
const PERSISTENCE_API_KEY = process.env.PERSISTENCE_API_KEY || "";
const SUPABASE_ANON_KEY = process.env.SUPABASE_ANON_KEY || "";
const sessions = new Map();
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
async function initializeState() {
  if (!PERSISTENCE_API_URL || !PERSISTENCE_API_KEY || !SUPABASE_ANON_KEY) {
    throw new Error("Set PERSISTENCE_API_URL, PERSISTENCE_API_KEY and SUPABASE_ANON_KEY.");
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
  const requestedAdminPassword = process.env.MANW_RESET_ADMIN_PASSWORD;
  if (requestedAdminPassword && requestedAdminPassword.length >= 10 && state.passwordResetMarker !== "manw-black-gate-v1") {
    state.password = await hashPassword(requestedAdminPassword);
    state.passwordResetMarker = "manw-black-gate-v1";
    await saveState();
  }
}
const bootPromise = initializeState();
bootPromise.catch(error => console.error("MANW initialization failed:", error));

app.disable("x-powered-by");
app.use(helmet({ contentSecurityPolicy: false, crossOriginEmbedderPolicy: false }));
app.use(express.json({ limit: "1mb" }));
// Keep platform startup probes and the static dashboard responsive while
// persistent storage initializes. Only API calls depend on the state being ready.

app.use(async (req, res, next) => {
  if (!req.path.startsWith("/api/")) return next();
  try {
    await bootPromise;
    next();
  } catch (error) {
    console.error("MANW API blocked because initialization failed:", error);
    res.status(503).json({ ok: false, error: "Service initialization failed. Check runtime logs." });
  }
});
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
function broadcast(_payload) {
  // Live remote-control channels are intentionally disabled in this hosted build.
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
  battery: state.battery,
  network: state.network || null,
  mediaCount: state.media.length,
  serverTime: new Date().toISOString()
}));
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
app.delete("/api/logs", requireAuth, async (req, res) => { state.logs = []; await saveState(); broadcast({ type: "logs" }); res.json({ ok: true }); });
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
app.post("/api/media/upload", requireAuth, upload.single("file"), async (req, res) => {
  if (!req.file) return res.status(400).json({ error: "اختار ملف صورة أو فيديو" });
  if (!/^(image|video)\//.test(req.file.mimetype)) return res.status(400).json({ error: "نوع الملف غير مدعوم" });
  const ext = path.extname(req.file.originalname).slice(0, 8).replace(/[^A-Za-z0-9.]/g, "");
  const file = randomBytes(16).toString("hex") + ext;
  await putStoredObject(file, req.file.buffer, req.file.mimetype);
  const item = { id: randomBytes(12).toString("hex"), file, name: path.basename(req.file.originalname).slice(0, 180), type: req.file.mimetype, size: req.file.size, createdAt: new Date().toISOString() };
  state.media.unshift(item); state.media = state.media.slice(0, 500);
  addLog("تم رفع ملف يدويًا إلى المعرض: " + item.name);
  await saveState();
  res.json({ ok: true, item });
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
  await saveState();
  res.json({ ok: true, message: "Heartbeat accepted; remote control is disabled." });
});
app.get("/api/device/commands", requireDevice, (_req, res) => {
  res.json({ commands: [] });
});
app.post("/api/control", requireAuth, (_req, res) => {
  res.status(410).json({ error: "التحكم المباشر معطل في النسخة المستضافة الآمنة." });
});
app.get("/api/events", requireAuth, (req, res) => {
  res.setHeader("Content-Type", "text/event-stream");
  res.setHeader("Cache-Control", "no-cache");
  res.setHeader("Connection", "keep-alive");
  res.write("event: ready\ndata: {}\n\n");
  const timer = setInterval(() => res.write(": keepalive\n\n"), 20000);
  req.on("close", () => clearInterval(timer));
});

app.get("/healthz", (_req, res) => res.status(200).json({ ok: true, service: "manw-control-center" }));
server.on("error", error => {
  console.error("MANW HTTP server error:", error?.stack || error);
  process.exitCode = 1;
});
server.listen(PORT, "0.0.0.0", () => {
  console.log(`MANW Control listening on 0.0.0.0:${PORT}`);
  console.log("MANW startup revision: robust-port-selection");
  console.log("MANW port variables present:", JSON.stringify({
    PORT: Boolean(process.env.PORT),
    SERVER_PORT: Boolean(process.env.SERVER_PORT),
    ENZONIC_PORT: Boolean(process.env.ENZONIC_PORT)
  }));
});
