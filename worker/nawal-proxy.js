/**
 * Cloudflare Worker: the "strong mode" reader for نوال عيني — version 12.
 *
 * Same contract as before, tuned for a phone that is waiting: the fastest models are tried first,
 * each attempt gets 12 seconds, the whole request gives up at 30 seconds, and every failure is
 * reported together so one glance shows which model said 404 and which said 503.
 *
 * Contract:
 *   POST /   headers: x-app-key: <shared secret>, content-type: application/json
 *   body:    { "image": "<base64 JPEG, no data: prefix>", "mode": "read" | "find", "target": "..." }
 *   ok:      { "text": "...", "model": "gemini-2.0-flash" }
 *   fail:    { "error": "upstream", "attempts": [ { "model": "...", "version": "v1beta",
 *                                                  "status": 404, "detail": "..." } ], "detail": "..." }
 *   timeout: { "error": "timeout", "attempts": [...], "detail": "..." }
 *   other:   unauthorized | too_large | bad_json | bad_image | method
 *   GET /    -> { "ok": true }
 *
 * Secrets, set with `wrangler secret put`: GEMINI_API_KEY, APP_KEY. Neither is in this file.
 */

const MODELS = [
  "gemini-3.5-flash-lite",
  "gemini-3.8-flash",
  "gemini-flash-latest",
];
const API_VERSIONS = ["v1beta", "v1"];
// Text to speech: one description at a time, never a book. Kept on v1beta because the TTS
// models answer 404 on v1.
const TTS_MODELS = ["gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts"];
const TTS_API_VERSION = "v1beta";
// Switched off on 2026-12-25 at the owner's request: the app stays on the on-device description.
// The whole speech path below is kept, unused, so it can be turned back on by flipping this flag.
const TTS_ENABLED = false;
const TTS_MAX_CHARS = 600;
const TTS_VOICE = "Kore";
const TTS_MS = 20_000;
const MAX_BYTES = 6 * 1024 * 1024;
const PER_MODEL_MS = 12_000;
const TOTAL_MS = 30_000;
const RETRY_DELAY_MS = 600;

// ---- release files (APK + version.json) served through this Worker ----
// Only this repository and this file-name shape are allowed; nothing else is proxied (no SSRF).
const REPO = "hasan-bl/nawal";
const VERSION_RE = /^[0-9]{1,3}(?:\.[0-9]{1,3}){1,3}$/;
const APK_NAME_RE = /^Nawal-([0-9]{1,3}(?:\.[0-9]{1,3}){1,3})\.apk$/;

// Known release metadata. A new release must be added here, or the repository's own
// version.json must name that exact version; otherwise its sha256 is unknown and the
// app would reject the download.
const KNOWN = {
  "1.1.87": { code: 104, size: 71634267, sha256: "b4a5e7f0ec804e12ce2aff0a5228796f153fd31c6cd2561928a181acd26e5e83" },
  "1.1.88": { code: 105, size: 71660779, sha256: "2a75a73d9962e8936e91f6917fae7490e8198c4be6170ca8f8451eeaa98e5521" },
  "1.1.89": { code: 106, size: 71680287, sha256: "16cfc82350c50c1a6fe6af0b5003e20c17b56e54fc0fab56dc1e71854ebb499f" },
  "1.1.90": { code: 107, size: 71682783, sha256: "0b71baa38d765b6f596d4847d3f64c4e7f48597e333e24ae2834bcfa8a40fed0" },
  "1.1.93": { code: 110, size: 71694507, sha256: "d0ad39c082abf1b72d073e0b25effd180d1574a232d0b52bb0ec9a32c3fee686" },
  "1.1.94": { code: 111, size: 71700919, sha256: "0dc57f0fbba6e2f07e64f47fd1795f6d1a418e628b26866d91e192c7ebb74b73" },
  "1.1.95": { code: 112, size: 71702767, sha256: "8c22f2f69e40861176109fcced5652e72819dc3133e2f6732d9c3bacf34315ba" },
  "1.1.96": { code: 113, size: 71703379, sha256: "188514182d554b1b9f6e66d64ea5c4960c2ce14bae4a6da150e825beffd54a95" },
  "1.1.97": { code: 114, size: 71705819, sha256: "0bf1fdb60df13dedff4dc3ea8394472ea024811967954c0c77fb524a69b27b1a" },
  "1.1.98": { code: 115, size: 71722979, sha256: "3e6ce1c936f84f97b52b9f35f283d56164ebdf2ee6dcd0ed141650eaa5d09fa7" },
};


// Daily retention: reports are kept 30 days, and old counter rows are cleared so the
// counters table cannot grow without bound. Recorded in "maintenance" before any work
// starts, so a run that fails halfway still shows that the cron reached the worker.
const REPORT_RETENTION_DAYS = 30;

async function runMaintenance(env) {
  if (!env.DB) return;
  const now = new Date();
  const day = damascusDay(now);
  const cutoff = new Date(now.getTime() - REPORT_RETENTION_DAYS * 86400000).toISOString();
  let rowId = null;
  try {
    const started = await env.DB.prepare(
      "INSERT INTO maintenance (ts, day, reports_deleted, counters_deleted, addresses_cleared) VALUES (?, ?, 0, 0, 0)",
    ).bind(now.toISOString(), day).run();
    rowId = (started.meta && started.meta.last_row_id) || null;
  } catch (error) {
    rowId = null;
  }
  let reports = 0;
  let counters = 0;
  try {
    const res = await env.DB.prepare("DELETE FROM reports WHERE created_at < ?").bind(cutoff).run();
    reports = (res.meta && res.meta.changes) || 0;
  } catch (error) {
    // a purge that fails is retried tomorrow; it must never take the worker down
  }
  for (const sql of ["DELETE FROM rate_minute WHERE bucket < ?", "DELETE FROM reg_daily WHERE day < ?"]) {
    try {
      const res = await env.DB.prepare(sql).bind(day).run();
      counters += (res.meta && res.meta.changes) || 0;
    } catch (error) {
      // table missing or locked: try again tomorrow
    }
  }
  try {
    const res = await env.DB.prepare("DELETE FROM usage_daily WHERE device_id LIKE 'ip:%'").run();
    counters += (res.meta && res.meta.changes) || 0;
  } catch (error) {
    // same
  }
  if (rowId) {
    try {
      await env.DB.prepare("UPDATE maintenance SET reports_deleted = ?, counters_deleted = ? WHERE id = ?")
        .bind(reports, counters, rowId)
        .run();
    } catch (error) {
      // the row stays at zeros; the work itself already happened
    }
  }
}

export default {
  async scheduled(event, env, ctx) {
    await runMaintenance(env);
  },

  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "GET" || request.method === "HEAD") {
      if (url.pathname === "/nawal/quota") {
        return serveQuota(request, env);
      }
      if (url.pathname === "/nawal/reports") {
        return serveReports(request, env);
      }
      if (url.pathname === "/nawal/version.json") {
        return serveVersionJson(request, env);
      }
      if (url.pathname.startsWith("/nawal/models/")) {
        return serveModel(request, env, url);
      }
      if (url.pathname === "/nawal/voice/version.json") {
        return serveVoiceVersion(env);
      }
      if (url.pathname === "/nawal/voice/latest.apk") {
        return serveVoiceApk(request, env);
      }
      if (url.pathname.startsWith("/nawal/")) {
        return serveApk(request, env, url);
      }
      return json({ ok: true }, 200);
    }
    if (url.pathname === "/nawal/report") {
      return serveReport(request, env);
    }
    if (url.pathname === "/nawal/describe") {
      return serveDescribe(request, env);
    }
    if (request.method !== "POST") {
      return json({ error: "method" }, 405);
    }
    if (url.pathname === "/islah/text") {
      // The sibling worker (islah) asks for Arabic text help, on the same Gemini keys.
      // Its own secret, its own counters, and the phone keeps first claim on the budget.
      return serveIslahText(request, env);
    }
    if (url.pathname === "/nawal/register") {
      return registerDevice(request, env);
    }
    if (url.pathname === "/nawal/redeem") {
      return redeemCode(request, env);
    }

    if (url.pathname === "/nawal/tts") {
      // Closed on purpose: answering here keeps the path from falling into the image route.
      if (!TTS_ENABLED) return json({ error: "disabled" }, 404);
      return serveTts(request, env);
    }

    const gate = await authorizeRequest(request, env);
    if (!gate.ok) return gate.response;

    const day = damascusDay(new Date());
    const quota = await takeQuota(env, gate.deviceId, gate.limit, day);
    if (!quota.ok) return quota.response;

    const length = Number(request.headers.get("content-length") || "0");
    if (length > MAX_BYTES) {
      return spoken("الصورة كبيرة. جرّب تصويراً أبعد قليلاً.");
    }

    let body;
    try {
      body = await request.json();
    } catch {
      return spoken("الجسم ليس JSON صالحاً");
    }
    const rawImage = typeof body.image === "string" ? body.image : "";
    const image = rawImage
      .replace(/^data:[^,]*,/, "")
      .replace(/\s+/g, "");
    const mode = ["find", "describe"].includes(body.mode) ? body.mode : "read";
    const target = typeof body.target === "string" ? body.target.slice(0, 60) : "";
    if (!image || image.length > MAX_BYTES * 1.4) {
      return spoken("الصورة غير مقبولة. جرّب صورة ثانية.");
    }

    const prompt = mode === "describe"
      ? `Describe ONLY what is visible in this photo, in Modern Standard Arabic, for a blind man ` +
        `listening on a phone. Two or three short sentences: what is here and where it is ` +
        `(على يمينك، على يسارك، أمامك، قريب، بعيد). ` +
        `Describe only what the picture itself shows. Never mention smell, taste, texture, sound, ` +
        `temperature or weight: you cannot know them from a photo, so saying them would be a lie. ` +
        `Never guess or add anything that is not visible. ` +
        `Say «احذر» only if a clear obstacle is visibly blocking the way, in one short clause. ` +
        `No preamble, no greetings, no questions, no closing line, no markdown. Do not say you are an AI.`
      : mode === "find"
      ? `Look at this photo and decide whether a ${target || "thing"} is in it. ` +
        `Answer in Modern Standard Arabic, one short sentence, spoken aloud to a blind man. ` +
        `If it is there, say roughly where: على يمينك، على يسارك، أمامك، قريب، بعيد. ` +
        `If it is not there, say that plainly in one sentence. No lists, no markdown.`
      : `Read all the printed Arabic text in this photo and return it exactly as written, ` +
        `line by line, with no commentary, no translation and no markdown. ` +
        `If a word is unclear, write [غير واضح] instead of guessing. ` +
        `If there is no readable text, return exactly: لا يوجد نص مقروء.`;

    const payload = JSON.stringify({
      contents: [{
        parts: [
          { text: prompt },
          { inline_data: { mime_type: "image/jpeg", data: image } },
        ],
      }],
      generationConfig: { temperature: 0, maxOutputTokens: 1024 },
    });

    const started = Date.now();
    const attempts = [];
    const remaining = () => TOTAL_MS - (Date.now() - started);

    const keys = apiKeys(env);
    if (!keys.length) return spoken("لا يوجد مفتاح مهيأ للخدمة.");
    const ids = [];
    for (const key of keys) ids.push(await keyId(key));
    const cooled = await activeCooldowns(env);

    // Model first (the best one wins when it is free), then API version, then key. A pair that
    // answers quota or rate limit sits out until its window resets; the next key carries on, so
    // one description still succeeds while any pair is available.
    for (const model of MODELS) {
      let usable = false;
      for (let k = 0; k < keys.length; k += 1) {
        if (!cooled.has(ids[k] + "|" + model)) { usable = true; break; }
      }
      if (!usable) {
        attempts.push({ model, version: "-", key: 0, status: 0, detail: "every key cooling down" });
        continue;
      }
      for (const version of API_VERSIONS) {
        if (remaining() < 1_500) break;
        for (let k = 0; k < keys.length; k += 1) {
          if (remaining() < 1_500) break;
          if (cooled.has(ids[k] + "|" + model)) continue;
          const budget = Math.min(PER_MODEL_MS, remaining());
          const attempt = await callGemini(env, version, keys[k], model, payload, budget);
          if (attempt.ok) {
            return finish(env, gate, day, attempt, model);
          }
          attempts.push({ model, version, key: k + 1, status: attempt.status, detail: attempt.detail });

          // A malformed request is our fault, not the key's: report it now.
          if (attempt.status === 400) {
            return spoken(`رفض من ${model} رمز ${attempt.status}: ${attempt.detail}`);
          }
          // A key refused outright sits out an hour; the next key may still work.
          if (attempt.status === 401 || attempt.status === 403) {
            cooled.add(ids[k] + "|" + model);
            await coolDown(env, ids[k], model, new Date(Date.now() + 3_600_000).toISOString(), "key rejected " + attempt.status);
            continue;
          }
          // Out of quota for this pair: cool it until its window resets, then try the next key.
          if (attempt.status === 429) {
            cooled.add(ids[k] + "|" + model);
            await coolDown(env, ids[k], model, coolUntil(attempt.detail), "quota " + attempt.status);
            await recordModelLimit(env, model, attempt.detail);
            continue;
          }
          // Busy rather than missing: one more try on the same pair, then the next key.
          if (attempt.status >= 500) {
            if (remaining() > 2_000) {
              await sleep(RETRY_DELAY_MS);
              const again = await callGemini(env, version, keys[k], model, payload, Math.min(PER_MODEL_MS, remaining()));
              if (again.ok) {
                return finish(env, gate, day, again, model);
              }
              attempts.push({ model, version, key: k + 1, status: again.status, detail: again.detail });
            }
            continue;
          }
          // 404: this version does not have the model; the next version may, then the next model.
          if (attempt.status === 404) break;
        }
      }
    }

    const lastDetail = attempts.length ? attempts[attempts.length - 1].detail : "no attempt";
    const expired = remaining() < 1_500;
    return spoken(`انتهى الوقت أو رفضت الخدمة: ${lastDetail}`);
  },
};

/** Every configured Gemini key, in order and deduplicated. One secret may hold several, one per line. */
function apiKeys(env) {
  const sources = [env.GEMINI_API_KEY, env.GEMINI_API_KEYS];
  for (let i = 1; i <= 8; i += 1) sources.push(env["GEMINI_API_KEY_" + i]);
  const keys = [];
  for (const source of sources) {
    if (!source) continue;
    for (const part of String(source).split(/[\s,]+/)) {
      const key = part.trim();
      if (key && !keys.includes(key)) keys.push(key);
    }
  }
  return keys;
}

/** A short stable id for a key, so a cooldown row never holds the secret itself. */
async function keyId(key) {
  return (await sha256Hex(key)).slice(0, 12);
}

async function activeCooldowns(env) {
  const cooled = new Set();
  if (!env.DB) return cooled;
  try {
    const rows = await env.DB.prepare("SELECT key_id, model FROM key_cooldown WHERE until_ts > ?")
      .bind(new Date().toISOString())
      .all();
    for (const row of rows.results || []) cooled.add(row.key_id + "|" + row.model);
  } catch (error) {
    // a missing table must never stop a description
  }
  return cooled;
}

async function coolDown(env, id, model, until, reason) {
  if (!env.DB) return;
  try {
    await env.DB.prepare(
      "INSERT INTO key_cooldown (key_id, model, until_ts, reason) VALUES (?, ?, ?, ?) " +
        "ON CONFLICT(key_id, model) DO UPDATE SET until_ts = excluded.until_ts, reason = excluded.reason",
    ).bind(id, model, until, String(reason || "").slice(0, 120)).run();
  } catch (error) {
    // cooldown is best effort
  }
}

/** Google resets its daily quota at midnight Pacific, so that is the day a measurement belongs to. */
function pacificDay(date) {
  return new Intl.DateTimeFormat("en-CA", {
    timeZone: "America/Los_Angeles",
    year: "numeric", month: "2-digit", day: "2-digit",
  }).format(date);
}

/** One row per model per Pacific day: successes counted, and where the wall actually was. */
async function recordModelOk(env, model) {
  if (!env.DB) return;
  try {
    await env.DB.prepare(
      "INSERT INTO model_daily (day, model, ok) VALUES (?, ?, 1) " +
        "ON CONFLICT(day, model) DO UPDATE SET ok = ok + 1",
    ).bind(pacificDay(new Date()), model).run();
  } catch (error) {
    // measuring must never fail a description
  }
}

/** A daily 429 is the only honest boundary; a per-minute one says nothing about the day. */
async function recordModelLimit(env, model, detail) {
  if (!env.DB) return;
  const text = String(detail || "");
  if (!/PerDay|per day|daily/i.test(text)) return;
  try {
    const now = new Date().toISOString();
    const quoted = text.match(/"quotaValue"\s*:\s*"(\d+)"/);
    await env.DB.prepare(
      "INSERT INTO model_daily (day, model, ok, first_429_at, last_429_at, quota_value) VALUES (?, ?, 0, ?, ?, ?) " +
        "ON CONFLICT(day, model) DO UPDATE SET " +
        "first_429_at = COALESCE(first_429_at, excluded.first_429_at), " +
        "last_429_at = excluded.last_429_at, " +
        "quota_value = COALESCE(excluded.quota_value, quota_value)",
    ).bind(pacificDay(new Date()), model, now, now, quoted ? quoted[1] : null).run();
  } catch (error) {
    // measuring must never fail a description
  }
}

async function modelDayRows(env) {
  if (!env.DB) return [];
  try {
    const rows = await env.DB.prepare(
      "SELECT model, ok, first_429_at, last_429_at, quota_value FROM model_daily WHERE day = ? ORDER BY model",
    ).bind(pacificDay(new Date())).all();
    return rows.results || [];
  } catch (error) {
    return [];
  }
}

/** How long a pair should sit out after a 429: a daily quota waits for midnight Pacific. */
function coolUntil(detail) {
  const text = String(detail || "");
  const now = Date.now();
  if (/PerDay|per day|daily/i.test(text)) {
    const fmt = new Intl.DateTimeFormat("en-CA", {
      timeZone: "America/Los_Angeles",
      hour12: false,
      year: "numeric", month: "2-digit", day: "2-digit",
      hour: "2-digit", minute: "2-digit", second: "2-digit",
    });
    const parts = {};
    for (const part of fmt.formatToParts(new Date(now))) parts[part.type] = part.value;
    const elapsed = ((Number(parts.hour) % 24) * 3600 + Number(parts.minute) * 60 + Number(parts.second)) * 1000;
    return new Date(now + (86_400_000 - elapsed) + 60_000).toISOString();
  }
  const match = text.match(/"retryDelay"\s*:\s*"(\d+)s"/);
  const seconds = match ? Number(match[1]) : 60;
  return new Date(now + Math.max(5, seconds) * 1000).toISOString();
}

async function callGemini(env, version, key, model, payload, budgetMs) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), Math.max(1_000, budgetMs));
  try {
    const response = await fetch(
      `https://generativelanguage.googleapis.com/${version}/models/${model}:generateContent`,
      {
        method: "POST",
        headers: {
          "content-type": "application/json",
          "x-goog-api-key": key,
        },
        body: payload,
        signal: controller.signal,
      },
    );
    const raw = await response.text();
    if (!response.ok) {
      return { ok: false, status: response.status, detail: raw.slice(0, 300) };
    }
    let data;
    try {
      data = JSON.parse(raw);
    } catch {
      return { ok: false, status: 502, detail: raw.slice(0, 300) };
    }
    const text = (data?.candidates?.[0]?.content?.parts || [])
      .map((part) => part.text || "")
      .join("")
      .trim();
    if (!text) {
      return { ok: false, status: 502, detail: raw.slice(0, 300) };
    }
    return { ok: true, text, usage: data && data.usageMetadata ? data.usageMetadata : {} };
  } catch (error) {
    const aborted = error && error.name === "AbortError";
    return { ok: false, status: aborted ? 504 : 502, detail: String(error).slice(0, 300) };
  } finally {
    clearTimeout(timer);
  }
}


// ---------------------------------------------------------------- identity, quota, codes

const CONFIG = {
  // One free Gemini project answers about 540 requests a day (500 on 3.5-flash-lite, 20 each on
  // the two Flash models). The worker's own guard sits just under that so a device gets our Arabic
  // "quota finished" line instead of Google's 429. A device that needs more gets units_per_day set
  // on its own row, which is how the owner's phone is set to 250.
  dailyUnits: 80,
  legacyUnits: 30,
  codeUnits: 1000,
  codeDays: 30,
  globalRequests: 520,
  globalTokens: 4000000,
  devicePerMinute: 10,
  registrationsPerIpDay: 3,
  registrationsPerDay: 50,
  // Speech is counted apart from descriptions: a device may run out of one and keep the other.
  ttsPerDay: 300,
  ttsGlobalPerDay: 400,
  ttsPerMinute: 6,
  // The cloud description route ("على النت"): one small frame in, one short Arabic line out.
  // Counted on its own keys, so it can never eat the local-description or report counters.
  describePerDay: 500,
  describePerMinute: 15,
  describeMaxBytes: 1_500_000,
  describeMs: 15_000,
  describeModelMs: 8_000,
  // islah (the sibling worker): plain text in, plain text out, on the same Gemini keys.
  islahPerDay: 150,
  islahPerMinute: 20,
  islahPromptChars: 8000,
  islahSystemChars: 4000,
  islahMaxTokens: 2048,
  islahDefaultTokens: 800,
  islahMs: 20_000,
  islahModelMs: 9_000,
  // The phone keeps first claim on the shared daily budget: below this many requests left,
  // islah is refused and nothing is spent.
  islahGlobalFloor: 300,
  // Reports: step traces and error/crash reports are counted apart, so a busy day of steps can
  // never use up the budget that carries a crash. Trace keeps its 4000; an error report gets 200.
  tracePerDay: 4000,
  errorReportsPerDay: 200,
};

function cfg(env, key) {
  const name = String(key).replace(/([A-Z])/g, "_$1").toUpperCase();
  const n = Number(env ? env[name] : undefined);
  return Number.isFinite(n) && n > 0 ? n : CONFIG[key];
}

async function sha256Hex(text) {
  const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function randomHex(bytes) {
  const arr = new Uint8Array(bytes);
  crypto.getRandomValues(arr);
  return [...arr].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function damascusParts(date) {
  const fmt = new Intl.DateTimeFormat("en-CA", {
    timeZone: "Asia/Damascus",
    year: "numeric", month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", second: "2-digit",
    hour12: false,
  });
  const out = {};
  for (const part of fmt.formatToParts(date)) out[part.type] = part.value;
  return out;
}

function damascusDay(date) {
  const p = damascusParts(date);
  return `${p.year}-${p.month}-${p.day}`;
}

function minuteBucket(date) {
  const p = damascusParts(date);
  return `${p.year}-${p.month}-${p.day}T${p.hour}:${p.minute}`;
}

function secondsToMidnight(date) {
  const p = damascusParts(date);
  const h = Number(p.hour) % 24;
  const elapsed = h * 3600 + Number(p.minute) * 60 + Number(p.second);
  return Math.max(60, 86400 - elapsed);
}

function arabicWait(seconds) {
  const total = Math.max(60, Math.floor(seconds));
  const hours = Math.floor(total / 3600);
  const minutes = Math.round((total % 3600) / 60);
  if (hours && minutes) return `${hours} ساعة و${minutes} دقيقة`;
  if (hours) return `${hours} ساعة`;
  return `${minutes} دقيقة`;
}

function tooMany(text, retryAfter) {
  const headers = { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" };
  if (retryAfter) headers["retry-after"] = String(Math.max(1, Math.floor(retryAfter)));
  return new Response(
    JSON.stringify({ error: "quota", text, retryAfterSeconds: retryAfter ? Math.floor(retryAfter) : null }),
    { status: 429, headers },
  );
}

function unauthorizedDevice(text) {
  return json({ error: "unauthorized", text: text || "الجهاز غير مسجّل. أعد تشغيل التطبيق أو حدّثه." }, 401);
}

async function safeJson(request) {
  try {
    return (await request.json()) || {};
  } catch (error) {
    return {};
  }
}

function bearerToken(request) {
  const auth = request.headers.get("authorization") || "";
  return auth.replace(/^Bearer\s+/i, "").trim();
}

async function deviceFromToken(env, token) {
  if (!token || !env.DB) return null;
  const hash = await sha256Hex(token);
  const row = await env.DB.prepare(
    "SELECT id, units_per_day, units_until, revoked_at FROM devices WHERE token_hash = ?",
  ).bind(hash).first();
  if (!row || row.revoked_at) return null;
  let limit = Number(row.units_per_day) || cfg(env, "dailyUnits");
  if (row.units_until && Date.parse(row.units_until) < Date.now()) limit = cfg(env, "dailyUnits");
  return { deviceId: row.id, limit };
}

async function authorizeRequest(request, env) {
  if (!env.DB) return { ok: false, response: unauthorizedDevice("الخدمة غير مهيأة بعد. جرّب بعد قليل.") };
  const token = bearerToken(request);
  if (token) {
    const device = await deviceFromToken(env, token);
    if (!device) return { ok: false, response: unauthorizedDevice() };
    return { ok: true, deviceId: device.deviceId, limit: device.limit };
  }
  const given = cleanSecret(request.headers.get("x-app-key") || "");
  const accepted = [cleanSecret(env.APP_KEY || ""), ...(env.APP_KEY_ALIASES || "").split(",").map(cleanSecret)].filter(Boolean);
  if (accepted.length && accepted.some((k) => sameSecret(given, k))) {
    const ip = request.headers.get("cf-connecting-ip") || "unknown";
    return { ok: true, deviceId: "ip:" + ip, limit: cfg(env, "legacyUnits") };
  }
  return { ok: false, response: unauthorizedDevice("كلمة السر غير صحيحة. اضغط «تغيير كلمة السر» واكتبها من جديد.") };
}

async function takeQuota(env, deviceId, limit, day) {
  const now = new Date();

  const bucket = minuteBucket(now);
  await env.DB.prepare(
    "INSERT INTO rate_minute (bucket, device_id, count) VALUES (?, ?, 0) ON CONFLICT(bucket, device_id) DO NOTHING",
  ).bind(bucket, deviceId).run();
  const rate = await env.DB.prepare(
    "UPDATE rate_minute SET count = count + 1 WHERE bucket = ? AND device_id = ? RETURNING count",
  ).bind(bucket, deviceId).first();
  if (rate && Number(rate.count) > cfg(env, "devicePerMinute")) {
    return { ok: false, response: tooMany("طلبات كثيرة بسرعة. استنى دقيقة وجرّب.", 60) };
  }

  const global = await env.DB.prepare(
    "INSERT INTO global_daily (day, requests, tokens_in, tokens_out) VALUES (?, 1, 0, 0) " +
    "ON CONFLICT(day) DO UPDATE SET requests = requests + 1 " +
    "WHERE requests < ? AND (tokens_in + tokens_out) < ?",
  ).bind(day, cfg(env, "globalRequests"), cfg(env, "globalTokens")).run();
  if (!global.meta || global.meta.changes === 0) {
    const wait = secondsToMidnight(now);
    return { ok: false, response: tooMany(`وصلت الخدمة حدّها اليومي. بترجع بعد ${arabicWait(wait)}.`, wait) };
  }

  const used = await env.DB.prepare(
    "INSERT INTO usage_daily (day, device_id, used, tokens_in, tokens_out) VALUES (?, ?, 1, 0, 0) " +
    "ON CONFLICT(day, device_id) DO UPDATE SET used = used + 1 WHERE used < ?",
  ).bind(day, deviceId, limit).run();
  if (!used.meta || used.meta.changes === 0) {
    const wait = secondsToMidnight(now);
    return { ok: false, response: tooMany(`خلصت حصتك اليومية (${limit} طلب). بتتجدد بعد ${arabicWait(wait)}.`, wait) };
  }

  return { ok: true, limit };
}

async function finish(env, gate, day, attempt, model) {
  await recordModelOk(env, model);
  try {
    const usage = (attempt && attempt.usage) || {};
    const tin = Number(usage.promptTokenCount || 0);
    const tout = Number(usage.candidatesTokenCount || 0);
    if (tin || tout) {
      await env.DB.batch([
        env.DB.prepare("UPDATE usage_daily SET tokens_in = tokens_in + ?, tokens_out = tokens_out + ? WHERE day = ? AND device_id = ?").bind(tin, tout, day, gate.deviceId),
        env.DB.prepare("UPDATE global_daily SET tokens_in = tokens_in + ?, tokens_out = tokens_out + ? WHERE day = ?").bind(tin, tout, day),
      ]);
    }
  } catch (error) {
    // accounting must never fail the answer the user is waiting for
  }
  return json({ text: attempt.text, model }, 200);
}

/**
 * Error reports from the phone: one small row, so a blind user never has to read a log aloud.
 * Authenticated with the same device token, rate limited per device per day, and bounded in size.
 */
async function serveReport(request, env) {
  if (!env.DB) return json({ error: "unavailable" }, 503);
  const device = await deviceFromToken(env, bearerToken(request));
  if (!device) return unauthorizedDevice();
  let body;
  try {
    body = await request.json();
  } catch (error) {
    return json({ error: "body" }, 400);
  }
  const clip = (value, max) => String(value == null ? "" : value).slice(0, max);
  const day = damascusDay(new Date());
  const path = clip(body.path, 16);
  const kind = clip(body.kind, 32);
  // The app posts a trace row per step as path "trace" with kind "step"; older builds used
  // kind "trace". Trace rows and error reports are counted on separate keys with separate limits,
  // so a burst of steps can never swallow the budget that carries a crash. A dropped report now
  // says so in the response and in a header instead of looking like a success.
  const isTrace = path === "trace" || kind === "trace" || kind === "step";
  const limit = isTrace ? cfg(env, "tracePerDay") : cfg(env, "errorReportsPerDay");
  const counterKey = (isTrace ? "trace:" : "error:") + device.deviceId;
  const allowed = await bumpCounter(env, day, counterKey, limit);
  const used = await counterValue(env, day, counterKey);
  const remaining = Math.max(0, allowed ? limit - used : 0);
  if (!allowed) {
    return json(
      {
        ok: false,
        dropped: "quota",
        text: isTrace ? "توقف إرسال الخطوات لهذا اليوم." : "توقف إرسال تقارير الخطأ لهذا اليوم.",
        remaining: 0,
        limit,
      },
      200,
      {
        "x-report-dropped": "quota",
        "x-report-kind": isTrace ? "trace" : "error",
        "x-report-remaining": "0",
        "x-report-limit": String(limit),
      },
    );
  }
  await env.DB.prepare(
    "INSERT INTO reports (day, device_id, app_version, model, path, kind, message, raw_excerpt, created_at) " +
      "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
  ).bind(
    day,
    device.deviceId,
    clip(body.appVersion, 24),
    clip(body.model, 32),
    path,
    kind,
    clip(body.message, 4000),
    // A crash is the one report that has to arrive whole: 160 characters cut a stack in the
    // middle and the cause is lost. Traces stay short.
    clip(body.rawExcerpt, kind === "crash" ? 8000 : 160),
    new Date().toISOString(),
  ).run();
  return json(
    { ok: true, remaining },
    200,
    {
      "x-report-kind": isTrace ? "trace" : "error",
      "x-report-remaining": String(remaining),
      "x-report-limit": String(limit),
    },
  );
}

/** Newest reports, for the developer only: authenticated with APP_KEY, never with a device token. */
async function serveReports(request, env) {
  if (!env.DB) return json({ error: "unavailable" }, 503);
  const key = cleanSecret(bearerToken(request));
  const accepted = [cleanSecret(env.APP_KEY || ""), ...(env.APP_KEY_ALIASES || "").split(",").map(cleanSecret)].filter(Boolean);
  if (!key || !accepted.includes(key)) return json({ error: "unauthorized" }, 401);
  const limit = Math.min(100, Math.max(1, Number(new URL(request.url).searchParams.get("limit") || 30)));
  const rows = await env.DB.prepare(
    "SELECT day, device_id, app_version, model, path, kind, message, raw_excerpt, created_at " +
      "FROM reports ORDER BY created_at DESC LIMIT ?",
  ).bind(limit).all();
  return json({ count: rows.results.length, reports: rows.results }, 200);
}

// ---------------------------------------------------------------- cloud description ("على النت")

// One frame in, one short line out. The length is pinned because the phone speaks it aloud:
// a sentence that runs on is worse than a shorter one that lands.
const DESCRIBE_PROMPT =
  "صف ما في هذه الصورة بالعربية الفصحى في جملة واحدة قصيرة، طولها بين ثلاثين وستين حرفاً، " +
  "لشخص كفيف يسمعها على هاتفه. اذكر ما هو موجود وأين هو: على يمينك، على يسارك، أمامك، قريب، بعيد. " +
  "صف ما في الصورة فقط. لا تذكر صوتاً ولا رائحة ولا ملمساً ولا حرارة ولا وزناً، ولا تخمّن. " +
  "بلا مقدمة ولا تحية ولا سؤال ولا خاتمة ولا نقاط.";

function describeBad(text) {
  return json({ error: "image", text }, 400, { "cache-control": "no-store" });
}

function describeTooMany(text, retryAfter, remaining, limit) {
  const headers = {
    "content-type": "application/json; charset=utf-8",
    "cache-control": "no-store",
    "x-quota-remaining": String(Math.max(0, remaining)),
    "x-quota-limit": String(limit),
  };
  if (retryAfter) headers["retry-after"] = String(Math.max(1, Math.floor(retryAfter)));
  return new Response(
    JSON.stringify({ error: "quota", text, retryAfterSeconds: retryAfter ? Math.floor(retryAfter) : null, remaining: Math.max(0, remaining) }),
    { status: 429, headers },
  );
}

/**
 * The line the phone speaks. The device's own descriptions are one clean sentence, so a cloud one
 * must look the same: past 80 characters it is cut at the first sentence end (never mid-word), and
 * trailing or doubled punctuation is cleaned off.
 */
function tidySentence(text) {
  let s = String(text || "").replace(/\s+/g, " ").replace(/\s+([،,.!?؟:;؛])/g, "$1").replace(/([،,.!?؟:;؛])\1+/g, "$1").trim();
  if (s.length > 80) {
    const stop = s.search(/[.!?؟\n]/);
    let cut = stop > 10 ? s.slice(0, stop + 1) : s.slice(0, 80);
    if (stop <= 10) {
      const space = cut.lastIndexOf(" ");
      if (space > 20) cut = cut.slice(0, space);
      // A cut can strand a preposition ("... طويل جدا على"): drop it, the word before it stands.
      cut = cut.replace(/\s(على|في|من|إلى|الى|مع|عن|أو|او|ثم|و|ب|ل|ك)$/, "");
    }
    s = cut;
  }
  // A final full stop or question mark belongs there; a stranded comma or dash does not.
  const cleaned = s.replace(/[\s،;؛:\-–—]+$/g, "").trim();
  return cleaned || String(text || "").slice(0, 80).trim();
}

function bytesToBase64(bytes) {
  let binary = "";
  for (let i = 0; i < bytes.length; i += 1) binary += String.fromCharCode(bytes[i]);
  return btoa(binary);
}

function base64ToBytes(text) {
  const binary = atob(text);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

/** The frame, from either JSON {image: base64} or multipart with an "image" file part. */
async function readDescribeImage(request, env) {
  const max = cfg(env, "describeMaxBytes");
  const tooBig = () => describeBad(`الصورة كبيرة. أقصى حجم ${Math.round(max / 1024)} كيلوبايت.`);
  const type = String(request.headers.get("content-type") || "").toLowerCase();
  let bytes = null;

  if (type.indexOf("multipart/form-data") === 0) {
    let form = null;
    try {
      form = await request.formData();
    } catch (error) {
      form = null;
    }
    const part = form ? form.get("image") || form.get("file") : null;
    if (!part || typeof part === "string") return { ok: false, response: describeBad("لم تصل صورة.") };
    if (Number(part.size || 0) > max) return { ok: false, response: tooBig() };
    bytes = new Uint8Array(await part.arrayBuffer());
  } else {
    let body = null;
    try {
      body = await request.json();
    } catch (error) {
      body = null;
    }
    const raw = body && typeof body.image === "string" ? body.image.replace(/^data:[^,]*,/, "").replace(/\s+/g, "") : "";
    if (!raw) return { ok: false, response: describeBad("لم تصل صورة.") };
    if (raw.length > Math.ceil(max * 1.4)) return { ok: false, response: tooBig() };
    try {
      bytes = base64ToBytes(raw);
    } catch (error) {
      return { ok: false, response: describeBad("الصورة غير صالحة.") };
    }
  }

  if (!bytes || bytes.length > max) return { ok: false, response: tooBig() };
  if (bytes.length < 512) return { ok: false, response: describeBad("الصورة غير صالحة.") };
  const jpeg = bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff;
  const png = bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47;
  if (!jpeg && !png) return { ok: false, response: describeBad("الصورة يجب أن تكون JPEG أو PNG.") };
  return { ok: true, image: bytesToBase64(bytes), mime: jpeg ? "image/jpeg" : "image/png" };
}

async function counterValue(env, day, key) {
  const row = await env.DB.prepare("SELECT count FROM reg_daily WHERE day = ? AND key = ?").bind(day, key).first();
  return row ? Number(row.count) || 0 : 0;
}

/**
 * POST /nawal/describe — one frame in, one short Arabic line out.
 * A device token is the only way in: this route never accepts the shared x-app-key, because the
 * phone must be identifiable for the 500-a-day counter to mean anything.
 */
async function serveDescribe(request, env) {
  if (!env.DB) return json({ error: "unavailable", text: "الخدمة غير مهيأة بعد. جرّب بعد قليل." }, 503);
  const device = await deviceFromToken(env, bearerToken(request));
  if (!device) return unauthorizedDevice("الجهاز غير مسجّل. أعد تشغيل التطبيق أو حدّثه.");

  const frame = await readDescribeImage(request, env);
  if (!frame.ok) return frame.response;

  const now = new Date();
  const day = damascusDay(now);
  const limit = cfg(env, "describePerDay");

  // Per minute, on its own key.
  const rateKey = "cloud:" + device.deviceId;
  const bucket = minuteBucket(now);
  await env.DB.prepare(
    "INSERT INTO rate_minute (bucket, device_id, count) VALUES (?, ?, 0) ON CONFLICT(bucket, device_id) DO NOTHING",
  ).bind(bucket, rateKey).run();
  const rate = await env.DB.prepare(
    "UPDATE rate_minute SET count = count + 1 WHERE bucket = ? AND device_id = ? RETURNING count",
  ).bind(bucket, rateKey).first();
  const usedBefore = await counterValue(env, day, rateKey);
  if (rate && Number(rate.count) > cfg(env, "describePerMinute")) {
    return describeTooMany("طلبات كثيرة بسرعة. استنى دقيقة وجرّب.", 60, limit - usedBefore, limit);
  }

  // The project's own daily budget is physical and shared with every other Gemini route: it is
  // checked here so the cloud route can never spend what the local one needs.
  const global = await env.DB.prepare(
    "INSERT INTO global_daily (day, requests, tokens_in, tokens_out) VALUES (?, 1, 0, 0) " +
      "ON CONFLICT(day) DO UPDATE SET requests = requests + 1 " +
      "WHERE requests < ? AND (tokens_in + tokens_out) < ?",
  ).bind(day, cfg(env, "globalRequests"), cfg(env, "globalTokens")).run();
  if (!global.meta || global.meta.changes === 0) {
    const wait = secondsToMidnight(now);
    return describeTooMany(`وصلت الخدمة حدّها اليومي. بترجع بعد ${arabicWait(wait)}.`, wait, 0, limit);
  }

  // Per device, on a key of its own, apart from every other counter in the database.
  const allowed = await bumpCounter(env, day, rateKey, limit);
  const used = allowed ? usedBefore + 1 : limit;
  const remaining = Math.max(0, limit - used);
  if (!allowed) {
    const wait = secondsToMidnight(now);
    return describeTooMany(`خلصت حصتك اليومية من الوصف على النت (${limit} صورة). بتتجدد بعد ${arabicWait(wait)}.`, wait, 0, limit);
  }

  const started = Date.now();
  const payload = JSON.stringify({
    contents: [{
      parts: [
        { text: DESCRIBE_PROMPT },
        { inline_data: { mime_type: frame.mime, data: frame.image } },
      ],
    }],
    generationConfig: { temperature: 0, maxOutputTokens: 96 },
  });

  const keys = apiKeys(env);
  if (!keys.length) return json({ error: "unconfigured", text: "الخدمة غير مهيأة بعد. جرّب بعد قليل." }, 503, { "cache-control": "no-store" });
  const ids = [];
  for (const key of keys) ids.push(await keyId(key));
  const cooled = await activeCooldowns(env);
  const left = () => cfg(env, "describeMs") - (Date.now() - started);
  let last = "no attempt";

  for (const model of MODELS) {
    let usable = false;
    for (let k = 0; k < keys.length; k += 1) {
      if (!cooled.has(ids[k] + "|" + model)) {
        usable = true;
        break;
      }
    }
    if (!usable) continue;
    for (const version of API_VERSIONS) {
      if (left() < 1_200) break;
      for (let k = 0; k < keys.length; k += 1) {
        if (left() < 1_200) break;
        if (cooled.has(ids[k] + "|" + model)) continue;
        const budget = Math.min(cfg(env, "describeModelMs"), left());
        const attempt = await callGemini(env, version, keys[k], model, payload, budget);
        if (attempt.ok) {
          await recordModelOk(env, model);
          try {
            const usage = attempt.usage || {};
            const tin = Number(usage.promptTokenCount || 0);
            const tout = Number(usage.candidatesTokenCount || 0);
            if (tin || tout) {
              await env.DB.prepare(
                "UPDATE global_daily SET tokens_in = tokens_in + ?, tokens_out = tokens_out + ? WHERE day = ?",
              ).bind(tin, tout, day).run();
            }
          } catch (error) {
            // accounting must never fail the answer the user is waiting for
          }
          return json(
            { text: tidySentence(attempt.text), model, remaining },
            200,
            {
              "cache-control": "no-store",
              "x-quota-remaining": String(remaining),
              "x-quota-limit": String(limit),
              "x-describe-ms": String(Date.now() - started),
            },
          );
        }
        last = attempt.detail || String(attempt.status);
        if (attempt.status === 400) break;
        if (attempt.status === 401 || attempt.status === 403) {
          cooled.add(ids[k] + "|" + model);
          await coolDown(env, ids[k], model, new Date(Date.now() + 3_600_000).toISOString(), "key rejected " + attempt.status);
          continue;
        }
        if (attempt.status === 429) {
          cooled.add(ids[k] + "|" + model);
          await coolDown(env, ids[k], model, coolUntil(attempt.detail), "quota " + attempt.status);
          await recordModelLimit(env, model, attempt.detail);
          continue;
        }
        if (attempt.status === 404) break;
      }
    }
  }

  return json(
    { error: "upstream", text: "تعذّر الوصف الآن. جرّب بعد قليل، أو استخدم الوصف على الجهاز.", detail: last, remaining },
    502,
    { "cache-control": "no-store", "x-quota-remaining": String(remaining), "x-quota-limit": String(limit) },
  );
}

async function serveQuota(request, env) {
  if (!env.DB) return json({ error: "unavailable", text: "الخدمة غير مهيأة بعد." }, 503);
  const device = await deviceFromToken(env, bearerToken(request));
  if (!device) return unauthorizedDevice();
  const day = damascusDay(new Date());
  const row = await env.DB.prepare("SELECT used FROM usage_daily WHERE day = ? AND device_id = ?")
    .bind(day, device.deviceId).first();
  const used = row ? Number(row.used) : 0;
  const resets = secondsToMidnight(new Date());
  const left = Math.max(0, device.limit - used);
  const measured = await modelDayRows(env);
  return json({
    limit: device.limit,
    used,
    remaining: left,
    resetsInSeconds: resets,
    // What Google actually allowed today, model by model: successes counted here, and the
    // value it named when it first said no. Empty until a wall is hit.
    measured: measured.map((row) => ({
      model: row.model,
      ok: Number(row.ok) || 0,
      first429At: row.first_429_at || null,
      quotaValue: row.quota_value || null,
    })),
    text: `بقي لك ${left} من ${device.limit} عندنا. هذا سقفك في التطبيق، لا حدّ الخدمة. بتتجدد بعد ${arabicWait(resets)}.`,
  }, 200);
}

async function bumpCounter(env, day, key, limit) {
  const res = await env.DB.prepare(
    "INSERT INTO reg_daily (day, key, count) VALUES (?, ?, 1) ON CONFLICT(day, key) DO UPDATE SET count = count + 1 WHERE count < ?",
  ).bind(day, key, limit).run();
  return res.meta && res.meta.changes > 0;
}

async function codeRow(env, code) {
  const normalised = String(code || "").trim().toUpperCase();
  if (!normalised) return null;
  const hash = await sha256Hex("nawal:" + normalised);
  const row = await env.DB.prepare(
    "SELECT code_hash, units_per_day, days, used_by_device, expires_at FROM codes WHERE code_hash = ?",
  ).bind(hash).first();
  if (!row || row.used_by_device) return null;
  if (row.expires_at && Date.parse(row.expires_at) < Date.now()) return null;
  return row;
}

async function registerDevice(request, env) {
  if (!env.DB) return json({ error: "unavailable", text: "الخدمة غير مهيأة بعد." }, 503);
  const body = await safeJson(request);
  const now = new Date();
  const day = damascusDay(now);
  const ip = request.headers.get("cf-connecting-ip") || "unknown";

  const ipOk = await bumpCounter(env, day, "ip:" + ip, cfg(env, "registrationsPerIpDay"));
  if (!ipOk) {
    return tooMany("جرّبت تسجيل أجهزة كثيرة من نفس الشبكة اليوم. جرّب بكرا.", secondsToMidnight(now));
  }

  const totalRow = await env.DB.prepare("SELECT count FROM reg_daily WHERE day = ? AND key = 'all'").bind(day).first();
  const total = totalRow ? Number(totalRow.count) : 0;
  const code = typeof body.code === "string" ? body.code : "";
  let grant = null;
  if (total >= cfg(env, "registrationsPerDay")) {
    if (!code) {
      return json({ error: "code_required", text: "التسجيل صار يحتاج كود تفعيل. ابعث الكود مع الطلب." }, 403);
    }
    grant = await codeRow(env, code);
    if (!grant) return json({ error: "bad_code", text: "الكود غير صالح أو مستخدم من قبل." }, 400);
  }
  await bumpCounter(env, day, "all", 1000000000);

  const deviceId = randomHex(16);
  const token = randomHex(32);
  const tokenHash = await sha256Hex(token);
  const units = grant ? Number(grant.units_per_day) : cfg(env, "dailyUnits");
  const days = grant ? Number(grant.days) : 0;
  const until = grant ? new Date(Date.now() + days * 86400000).toISOString() : null;

  await env.DB.prepare(
    "INSERT INTO devices (id, token_hash, created_at, units_per_day, units_until) VALUES (?, ?, ?, ?, ?)",
  ).bind(deviceId, tokenHash, now.toISOString(), units, until).run();

  if (grant) {
    await env.DB.prepare("UPDATE codes SET used_by_device = ?, used_at = ? WHERE code_hash = ?")
      .bind(deviceId, now.toISOString(), grant.code_hash).run();
  }

  return json({
    deviceId,
    token,
    unitsPerDay: units,
    validUntil: until,
    text: grant
      ? `تم التسجيل بكود تفعيل. حصتك ${units} طلب يومياً لمدة ${days} يوم.`
      : `تم التسجيل. حصتك ${units} طلب يومياً.`,
  }, 200);
}

async function redeemCode(request, env) {
  if (!env.DB) return json({ error: "unavailable", text: "الخدمة غير مهيأة بعد." }, 503);
  const device = await deviceFromToken(env, bearerToken(request));
  if (!device) return unauthorizedDevice();
  const body = await safeJson(request);
  const grant = await codeRow(env, body.code);
  if (!grant) return json({ error: "bad_code", text: "الكود غير صالح أو مستخدم من قبل." }, 400);

  const now = new Date();
  const res = await env.DB.prepare(
    "UPDATE codes SET used_by_device = ?, used_at = ? WHERE code_hash = ? AND used_by_device IS NULL",
  ).bind(device.deviceId, now.toISOString(), grant.code_hash).run();
  if (!res.meta || res.meta.changes === 0) {
    return json({ error: "bad_code", text: "الكود غير صالح أو مستخدم من قبل." }, 400);
  }

  const units = Number(grant.units_per_day);
  const days = Number(grant.days);
  const until = new Date(Date.now() + days * 86400000).toISOString();
  await env.DB.prepare("UPDATE devices SET units_per_day = ?, units_until = ? WHERE id = ?")
    .bind(units, until, device.deviceId).run();

  return json({
    ok: true,
    unitsPerDay: units,
    validUntil: until,
    text: `تم التفعيل. حصتك ${units} طلب يومياً لمدة ${days} يوم.`,
  }, 200);
}


// ---------------------------------------------------------------- speech

/**
 * Arabic text in, a WAV file out, on the same keys and the same cooldowns as a description.
 * Its own daily counters live under "tts:<device>" and "tts:global" in reg_daily, so speech
 * never eats the description quota and the other way round.
 */
async function serveTts(request, env) {
  if (!TTS_ENABLED) return json({ error: "disabled" }, 404);
  if (!env.DB) return json({ error: "unavailable" }, 503);
  const gate = await authorizeRequest(request, env);
  if (!gate.ok) return gate.response;

  const day = damascusDay(new Date());
  const now = new Date();

  const bucket = minuteBucket(now);
  const ttsDevice = "tts:" + gate.deviceId;
  await env.DB.prepare(
    "INSERT INTO rate_minute (bucket, device_id, count) VALUES (?, ?, 0) ON CONFLICT(bucket, device_id) DO NOTHING",
  ).bind(bucket, ttsDevice).run();
  const rate = await env.DB.prepare(
    "UPDATE rate_minute SET count = count + 1 WHERE bucket = ? AND device_id = ? RETURNING count",
  ).bind(bucket, ttsDevice).first();
  if (rate && Number(rate.count) > cfg(env, "ttsPerMinute")) {
    return tooMany("طلبات صوت كثيرة بسرعة. استنى دقيقة وجرّب.", 60);
  }

  let body;
  try {
    body = await request.json();
  } catch {
    return spoken("الجسم ليس JSON صالحاً");
  }
  const text = String(body.text || "").replace(/\s+/g, " ").trim();
  if (!text) return spoken("لا يوجد نص لأقرأه.");
  if (text.length > TTS_MAX_CHARS) {
    return spoken(`النص طويل على الصوت (${text.length} حرفاً، الحد ${TTS_MAX_CHARS}).`);
  }
  const voice = /^[A-Za-z]{3,20}$/.test(String(body.voice || "")) ? String(body.voice) : TTS_VOICE;

  const deviceOk = await bumpCounter(env, day, ttsDevice, cfg(env, "ttsPerDay"));
  if (!deviceOk) {
    const wait = secondsToMidnight(now);
    return tooMany(`خلصت حصة الصوت اليومية (${cfg(env, "ttsPerDay")} مقطع). بتتجدد بعد ${arabicWait(wait)}.`, wait);
  }
  const globalOk = await bumpCounter(env, day, "tts:global", cfg(env, "ttsGlobalPerDay"));
  if (!globalOk) {
    const wait = secondsToMidnight(now);
    return tooMany(`وصل الصوت حدّه اليومي. بترجع بعد ${arabicWait(wait)}.`, wait);
  }

  const keys = apiKeys(env);
  if (!keys.length) return spoken("لا يوجد مفتاح مهيأ للخدمة.");
  const ids = [];
  for (const key of keys) ids.push(await keyId(key));
  const cooled = await activeCooldowns(env);

  const started = Date.now();
  const attempts = [];
  for (const model of TTS_MODELS) {
    for (let k = 0; k < keys.length; k += 1) {
      if (Date.now() - started > TTS_MS) break;
      if (cooled.has(ids[k] + "|" + model)) continue;
      const budget = Math.max(3_000, TTS_MS - (Date.now() - started));
      const attempt = await callTts(env, keys[k], model, text, voice, budget);
      if (attempt.ok) {
        await recordModelOk(env, model);
        const ms = Date.now() - started;
        return new Response(attempt.audio, {
          status: 200,
          headers: {
            "content-type": "audio/wav",
            "content-length": String(attempt.audio.byteLength),
            "cache-control": "no-store",
            "x-tts-model": model,
            "x-tts-voice": voice,
            "x-tts-ms": String(ms),
            "x-tts-chars": String(text.length),
            "x-tts-usage": String(attempt.usage || "").slice(0, 200),
          },
        });
      }
      attempts.push({ model, key: k + 1, status: attempt.status, detail: attempt.detail });
      if (attempt.status === 400) {
        return spoken(`رفض الصوت رمز ${attempt.status}: ${attempt.detail}`);
      }
      if (attempt.status === 401 || attempt.status === 403) {
        cooled.add(ids[k] + "|" + model);
        await coolDown(env, ids[k], model, new Date(Date.now() + 3_600_000).toISOString(), "key rejected " + attempt.status);
        continue;
      }
      if (attempt.status === 429) {
        cooled.add(ids[k] + "|" + model);
        await coolDown(env, ids[k], model, coolUntil(attempt.detail), "quota " + attempt.status);
        await recordModelLimit(env, model, attempt.detail);
        continue;
      }
      if (attempt.status >= 500 && Date.now() - started < TTS_MS - 2_000) {
        await sleep(RETRY_DELAY_MS);
        const again = await callTts(env, keys[k], model, text, voice, Math.max(3_000, TTS_MS - (Date.now() - started)));
        if (again.ok) {
          await recordModelOk(env, model);
          const ms = Date.now() - started;
          return new Response(again.audio, {
            status: 200,
            headers: {
              "content-type": "audio/wav",
              "content-length": String(again.audio.byteLength),
              "cache-control": "no-store",
              "x-tts-model": model,
              "x-tts-voice": voice,
              "x-tts-ms": String(ms),
              "x-tts-chars": String(text.length),
              "x-tts-usage": String(again.usage || "").slice(0, 200),
            },
          });
        }
        attempts.push({ model, key: k + 1, status: again.status, detail: again.detail });
      }
    }
  }

  const lastDetail = attempts.length ? attempts[attempts.length - 1].detail : "no attempt";
  return spoken(`تعذّر توليد الصوت الآن: ${lastDetail}`);
}

/**
 * One speech request. The speech endpoint answers on v1beta and returns a complete WAV in
 * steps[].content[].data; older shapes returned inlineData on generateContent, so both are tried
 * and whichever answers is the one that counts.
 */
async function callTts(env, key, model, text, voice, budgetMs) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), Math.max(1_000, budgetMs));
  const base = `https://generativelanguage.googleapis.com/${TTS_API_VERSION}`;
  const payloads = [
    {
      url: `${base}/interactions`,
      body: JSON.stringify({
        model,
        input: [{ type: "user_input", content: [{ type: "text", text }] }],
        response_format: { type: "audio", mime_type: "audio/wav", sample_rate: 24000 },
        generation_config: { speech_config: [{ voice }] },
      }),
    },
    {
      url: `${base}/models/${model}:generateContent`,
      body: JSON.stringify({
        contents: [{ parts: [{ text }] }],
        generationConfig: {
          responseModalities: ["AUDIO"],
          speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: voice } } },
        },
      }),
    },
  ];
  try {
    let last = { ok: false, status: 0, detail: "no attempt" };
    for (const payload of payloads) {
      const response = await fetch(payload.url, {
        method: "POST",
        headers: { "content-type": "application/json", "x-goog-api-key": key },
        body: payload.body,
        signal: controller.signal,
      });
      const raw = await response.text();
      if (!response.ok) {
        last = { ok: false, status: response.status, detail: raw.slice(0, 240) };
        if (response.status !== 404) return last;
        continue;
      }
      const found = extractAudio(raw);
      if (!found) {
        last = { ok: false, status: 502, detail: raw.slice(0, 240) };
        continue;
      }
      return { ok: true, audio: found.audio, usage: found.usage };
    }
    return last;
  } catch (error) {
    const aborted = error && error.name === "AbortError";
    return { ok: false, status: aborted ? 504 : 502, detail: String(error).slice(0, 200) };
  } finally {
    clearTimeout(timer);
  }
}

/** Pulls the first audio payload out of either response shape and hands back bytes, not base64. */
function extractAudio(raw) {
  let data;
  try {
    data = JSON.parse(raw);
  } catch {
    return null;
  }
  const blobs = [];
  const steps = Array.isArray(data.steps) ? data.steps : [];
  for (const step of steps) {
    const content = Array.isArray(step && step.content) ? step.content : [];
    for (const item of content) {
      if (item && typeof item.data === "string" && item.data.length > 64) blobs.push(item.data);
    }
  }
  const candidates = Array.isArray(data.candidates) ? data.candidates : [];
  for (const candidate of candidates) {
    const parts = (candidate && candidate.content && candidate.content.parts) || [];
    for (const part of parts) {
      const inline = part && (part.inlineData || part.inline_data);
      if (inline && typeof inline.data === "string") blobs.push(inline.data);
    }
  }
  if (!blobs.length) return null;
  const binary = atob(blobs[0]);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
  return { audio: bytes, usage: data.usageMetadata || data.usage || null };
}

function fileError(message, status) {
  return new Response(message + "\n", {
    status,
    headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" },
  });
}

/**
 * The newest version, read straight from the repo. One source of truth: version.json in
 * hasan-bl/nawal. No edge cache, no release-API tag parsing, and no fallback to KNOWN:
 * an update check must never invent an older release. On any doubt this returns null and
 * the caller answers 502, which the app shows as "could not check".
 */
async function repoLatest(env) {
  let res;
  try {
    res = await fetch(`https://raw.githubusercontent.com/${REPO}/main/version.json`, {
      headers: {
        "cache-control": "no-cache",
        "pragma": "no-cache",
        "user-agent": "nawal-proxy",
      },
      cf: { cacheTtl: 0, cacheEverything: false },
    });
  } catch (error) {
    return null;
  }
  if (!res.ok) return null;
  let src;
  try {
    src = await res.json();
  } catch (error) {
    return null;
  }
  const version = String(src.versionName || src.version || "").trim();
  const code = Number(src.versionCode);
  const size = Number(src.size);
  const sha256 = String(src.sha256 || "").trim().toLowerCase();
  if (!VERSION_RE.test(version)) return null;
  if (!Number.isFinite(code) || code <= 0) return null;
  if (!Number.isFinite(size) || size <= 0) return null;
  if (!/^[0-9a-f]{64}$/.test(sha256)) return null;
  return { version, code, size, sha256 };
}

function compareVersions(a, b) {
  const pa = a.split(".").map(Number);
  const pb = b.split(".").map(Number);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] || 0) - (pb[i] || 0);
    if (d) return d;
  }
  return 0;
}

/** Describes one named version (KNOWN first, then the repo). Never used to pick "latest". */
async function releaseMetadata(version) {
  const known = KNOWN[version];
  if (known) return { code: known.code, size: known.size, sha256: known.sha256 };
  try {
    const r = await fetch(`https://raw.githubusercontent.com/${REPO}/main/version.json`, {
      headers: { "cache-control": "no-cache", "user-agent": "nawal-proxy" },
      redirect: "follow",
    });
    if (r.ok) {
      const src = await r.json();
      const name = String(src.versionName || src.version || "").trim();
      if (name === version) {
        return {
          code: src.versionCode === undefined ? null : src.versionCode,
          size: src.size === undefined ? null : src.size,
          sha256: src.sha256 === undefined ? null : src.sha256,
        };
      }
    }
  } catch (error) {
    // fall through
  }
  return null;
}

/**
 * The translator files, served from our own host. The app used to fetch these straight from
 * huggingface.co, which answers with a 302 to a second host (us.aws.cdn.hf.co) that a Syrian
 * mobile line can lose. The worker is reachable from the phone, so it fetches the file and
 * streams it back at a stable path, passing Range through and pinning a long cache.
 * Sizes and hashes below are the ones the app verifies on device.
 */
// The separate voice app ("صوت نوال"): its own APK, its own release, served from the same host so
// his phone downloads it over the route we know works for him rather than straight from GitHub.
const VOICE_ASSET_RE = /(voice|sawt|نطق|صوت)/i;
// Pinned so the route never depends on api.github.com, which rate-limits shared egress. A newer
// release is picked up from voice/version.json in the repo when the build team commits it.
const VOICE_RELEASE = {
  tag: "voice-v1.0.4",
  asset: "NawalVoice-1.0.4.apk",
  version: "1.0.4",
  versionCode: 5,
  size: 9622763,
  sha256: "a39ecd58eeef1620fb7733b49124c903c7273aae4d5a4c4dc097057c76c82456",
};
const VOICE_EXPECTED_SIZE = 9613743;

const MODEL_FILES = {
  "encoder.onnx": {
    url: "https://huggingface.co/Xenova/opus-mt-en-ar/resolve/main/onnx/encoder_model_quantized.onnx",
    size: 51773854,
    sha256: "53c354d87ced44b39085fe8a46a25f09ea4578d442dbce9663f3977228f8a04e",
  },
  "decoder.onnx": {
    url: "https://huggingface.co/Xenova/opus-mt-en-ar/resolve/main/onnx/decoder_model_quantized.onnx",
    size: 58707418,
    sha256: "94e6bdf90866151787d014b7b77be0adb0f036418ee04d235ec01238aa8426b9",
  },
  "tokenizer.json": {
    url: "https://huggingface.co/Xenova/opus-mt-en-ar/resolve/main/tokenizer.json",
    size: 6748848,
    sha256: "109bb62e1c598287f5960616c869e15be54785a3c2906903dafe044241d50b61",
  },
  "SmolVLM2-500M.litertlm": {
    url: "https://huggingface.co/litert-community/SmolVLM2-500M/resolve/main/SmolVLM2-500M.litertlm?download=true",
    size: 363085824,
    sha256: "7b432bbc0a5c54ba15ecb2f039a7711c1cfb1fe38badec01397a076b5043f74e",
  },
  "LFM2.5-VL-450M_int4_fixB_v0200.litertlm": {
    url: "https://huggingface.co/litert-community/LFM2.5-VL-450M/resolve/main/LFM2.5-VL-450M_int4_fixB_v0200.litertlm?download=true",
    size: 416989184,
    sha256: "a9367581f4add81dfc3e95e46ad407a0f0050119f37ffb0321de62142cd92451",
  },
};

async function serveModel(request, env, url) {
  const name = url.pathname.slice("/nawal/models/".length);
  const spec = Object.prototype.hasOwnProperty.call(MODEL_FILES, name) ? MODEL_FILES[name] : null;
  if (!spec) return fileError("الملف المطلوب غير موجود.", 404);

  const headers = {};
  const range = request.headers.get("range");
  if (range) headers["range"] = range;

  let upstream;
  try {
    upstream = await fetch(spec.url, { method: request.method, headers, redirect: "follow" });
  } catch (error) {
    return fileError("تعذّر الوصول إلى الملف من المصدر. جرّب بعد قليل.", 502);
  }
  if (upstream.status !== 200 && upstream.status !== 206) {
    return fileError("تعذّر جلب الملف الآن. جرّب بعد قليل.", 502);
  }

  const out = new Headers();
  for (const h of ["content-length", "content-range", "accept-ranges", "etag", "last-modified"]) {
    const value = upstream.headers.get(h);
    if (value) out.set(h, value);
  }
  if (upstream.status === 200 && !out.has("content-length")) out.set("content-length", String(spec.size));
  if (!out.has("accept-ranges")) out.set("accept-ranges", "bytes");
  out.set("content-type", "application/octet-stream");
  out.set("content-disposition", "attachment; filename=\"" + name + "\"");
  out.set("cache-control", "public, max-age=2592000");

  return new Response(request.method === "HEAD" ? null : upstream.body, {
    status: upstream.status,
    headers: out,
  });
}


/** The newest release asset that belongs to the voice app, cached for five minutes. */
async function voiceAsset(env) {
  if (env && env.VOICE_ASSET_URL) {
    return {
      url: String(env.VOICE_ASSET_URL),
      name: String(env.VOICE_APK_NAME || "NawalVoice.apk"),
      size: Number(env.VOICE_APK_SIZE || VOICE_RELEASE.size),
      tag: String(env.VOICE_VERSION || VOICE_RELEASE.version),
      version: String(env.VOICE_VERSION || VOICE_RELEASE.version),
      versionCode: Number(env.VOICE_VERSION_CODE || VOICE_RELEASE.versionCode),
      digest: String(env.VOICE_SHA256 || VOICE_RELEASE.sha256),
      source: "env",
    };
  }

  // A committed voice/version.json wins, so a new release needs no worker change.
  const declared = await declaredVoiceRelease();
  // All or nothing: a half-filled file would pair one release's size with another's sha256, and
  // the app would then reject a download that is actually fine. Nothing usable means the pinned
  // release, never a guess.
  const spec = voiceSpec(declared);
  const chosen = spec || VOICE_RELEASE;
  return {
    url: `https://github.com/${REPO}/releases/download/${chosen.tag}/${chosen.asset}`,
    name: chosen.asset,
    size: chosen.size,
    tag: chosen.tag,
    version: chosen.version,
    versionCode: chosen.versionCode,
    digest: chosen.sha256,
    source: spec ? "file" : "pinned",
  };
}

/**
 * The committed voice/version.json. raw.githubusercontent.com can keep answering 404 for a file
 * that was committed seconds ago (the miss gets cached), so a 404 is retried once and then asked
 * for through the contents API, which sees the commit at once. null means nothing usable: the
 * caller keeps the pinned release rather than serving a version it could not verify.
 */
async function declaredVoiceRelease() {
  const raw = `https://raw.githubusercontent.com/${REPO}/main/voice/version.json`;
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const res = await fetch(raw, { headers: { "cache-control": "no-cache", "user-agent": "nawal-proxy" } });
      if (res.ok) return await res.json();
      if (res.status !== 404) return null;
    } catch (error) {
      // Network trouble on this attempt: wait and try once more.
    }
    if (attempt === 0) await sleep(600);
  }
  try {
    const res = await fetch(`https://api.github.com/repos/${REPO}/contents/voice/version.json`, {
      headers: { accept: "application/vnd.github+json", "user-agent": "nawal-proxy" },
    });
    if (!res.ok) return null;
    const body = await res.json();
    if (!body || body.encoding !== "base64" || typeof body.content !== "string") return null;
    const binary = atob(body.content.replace(/\s+/g, ""));
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    return JSON.parse(new TextDecoder().decode(bytes));
  } catch (error) {
    return null;
  }
}

/** A committed voice/version.json is trusted only when it describes a complete release. */
function voiceSpec(declared) {
  if (!declared || typeof declared !== "object") return null;
  const tag = String(declared.tag || declared.release || "").trim();
  const asset = String(declared.asset || "").trim();
  const version = String(declared.versionName || "").trim();
  const size = Number(declared.size || 0);
  const sha256 = String(declared.sha256 || "").replace(/^sha256:/i, "").toLowerCase();
  const versionCode = Number(declared.versionCode || 0);
  if (!/^voice[-_]/i.test(tag)) return null;
  if (!asset || !VERSION_RE.test(version)) return null;
  if (!(size > 0) || !(versionCode > 0)) return null;
  if (!/^[0-9a-f]{64}$/.test(sha256)) return null;
  return { tag, asset, version, size, sha256, versionCode };
}

/** "voice-1.2.0" or "v1.2.0" or "SawtNawal-1.2.0.apk" all give "1.2.0". */
function voiceVersionOf(asset) {
  const tag = String((asset && asset.tag) || "").replace(/^voice[-_ ]?/i, "").replace(/^v/i, "");
  if (VERSION_RE.test(tag)) return tag;
  const fromName = String((asset && asset.name) || "").match(/([0-9]{1,3}(?:\.[0-9]{1,3}){1,3})/);
  if (fromName) return fromName[1];
  return tag || "";
}

async function serveVoiceVersion(env) {
  const asset = await voiceAsset(env);
  if (!asset) return json({ error: "unavailable" }, 404);
  const sha256 = String(asset.digest || "").replace(/^sha256:/i, "").toLowerCase();
  return json({
    version: asset.version,
    versionCode: Number.isFinite(Number(asset.versionCode)) ? Number(asset.versionCode) : null,
    size: Number(asset.size || 0),
    sha256: /^[0-9a-f]{64}$/.test(sha256) ? sha256 : null,
    url: "https://nawal-proxy.hasanbelal2000.workers.dev/nawal/voice/latest.apk",
    apk: asset.name,
  }, 200, { "cache-control": "public, max-age=60", "x-voice-source": String(asset.source || "") });
}

async function serveVoiceApk(request, env) {
  const asset = await voiceAsset(env);
  if (!asset) return fileError("تطبيق الصوت غير متاح بعد.", 404);
  const headers = {};
  const range = request.headers.get("range");
  if (range) headers["range"] = range;
  let upstream;
  try {
    upstream = await fetch(asset.url, { method: request.method, headers, redirect: "follow" });
  } catch (error) {
    return fileError("تعذّر الوصول إلى الملف من المصدر. جرّب بعد قليل.", 502);
  }
  if (upstream.status === 404) return fileError("ملف تطبيق الصوت غير موجود.", 404);
  if (upstream.status !== 200 && upstream.status !== 206) {
    return fileError("تعذّر جلب ملف الصوت الآن. جرّب بعد قليل.", 502);
  }
  const out = new Headers();
  for (const h of ["content-length", "content-range", "accept-ranges", "etag", "last-modified", "content-type"]) {
    const value = upstream.headers.get(h);
    if (value) out.set(h, value);
  }
  if (!out.has("content-type")) out.set("content-type", "application/vnd.android.package-archive");
  if (!out.has("accept-ranges")) out.set("accept-ranges", "bytes");
  out.set("content-disposition", `attachment; filename="${asset.name}"`);
  out.set("cache-control", "public, max-age=60");
  out.set("x-voice-version", String(asset.version || ""));
  out.set("x-voice-source", String(asset.source || ""));
  return new Response(request.method === "HEAD" ? null : upstream.body, {
    status: upstream.status,
    headers: out,
  });
}

async function serveApk(request, env, url) {
  const name = url.pathname.slice("/nawal/".length);
  let version = "";
  if (name === "latest.apk") {
    const latest = await repoLatest(env);
    if (!latest) return fileError("تعذّر معرفة أحدث إصدار الآن. جرّب بعد قليل.", 502);
    version = latest.version;
  } else {
    const match = name.match(APK_NAME_RE);
    if (!match) return fileError("الملف المطلوب غير موجود.", 404);
    version = match[1];
  }

  const target = `https://github.com/${REPO}/releases/download/v${version}/Nawal-${version}.apk`;
  const headers = {};
  const range = request.headers.get("range");
  if (range) headers["range"] = range;

  let upstream;
  try {
    upstream = await fetch(target, { method: request.method, headers, redirect: "follow" });
  } catch (error) {
    return fileError("تعذّر الوصول إلى الملف من المصدر. جرّب بعد قليل.", 502);
  }
  if (upstream.status === 404) return fileError("هذا الإصدار غير موجود.", 404);
  if (upstream.status !== 200 && upstream.status !== 206) {
    return fileError("تعذّر جلب الملف الآن. جرّب بعد قليل.", 502);
  }

  const out = new Headers();
  for (const h of ["content-length", "content-range", "accept-ranges", "etag", "last-modified", "content-type"]) {
    const value = upstream.headers.get(h);
    if (value) out.set(h, value);
  }
  if (!out.has("content-type")) out.set("content-type", "application/vnd.android.package-archive");
  if (!out.has("accept-ranges")) out.set("accept-ranges", "bytes");
  out.set("content-disposition", `attachment; filename="Nawal-${version}.apk"`);
  // Short caches only: a version-named file can be replaced on purpose (a bad build, a re-cut of
  // the same version), and a year-long immutable entry would keep serving the old bytes to the
  // people who already installed it, with no way to tell them apart.
  out.set("cache-control", name === "latest.apk" ? "public, max-age=60" : "public, max-age=300");

  return new Response(request.method === "HEAD" ? null : upstream.body, {
    status: upstream.status,
    headers: out,
  });
}

async function serveVersionJson(request, env) {
  const origin = new URL(request.url).origin;
  const latest = await repoLatest(env);
  if (!latest) return fileError("تعذّر معرفة أحدث إصدار الآن. جرّب بعد قليل.", 502);

  const payload = {
    versionCode: latest.code,
    versionName: latest.version,
    url: `${origin}/nawal/Nawal-${latest.version}.apk`,
    size: latest.size,
    sha256: latest.sha256,
  };
  return new Response(JSON.stringify(payload), {
    status: 200,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
    },
  });
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function json(value, status, headers) {
  return new Response(JSON.stringify(value), {
    status,
    headers: Object.assign({ "content-type": "application/json; charset=utf-8" }, headers || {}),
  });
}

function spoken(text) {
  return json({ text: `تشخيص: ${text}` }, 200);
}

function cleanSecret(value) {
  return String(value)
    .replace(/[\u200b-\u200f\ufeff\u00a0]/g, "")
    .replace(/[\s"']+/g, "");
}

function sameSecret(given, expected) {
  if (given.length !== expected.length) return false;
  let diff = 0;
  for (let i = 0; i < expected.length; i++) {
    diff |= given.charCodeAt(i) ^ expected.charCodeAt(i);
  }
  return diff === 0;
}

function islahRate(detail, retryAfter) {
  const headers = { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" };
  if (retryAfter) headers["retry-after"] = String(Math.max(1, Math.floor(retryAfter)));
  return new Response(
    JSON.stringify({ error: "rate", detail, retryAfterSeconds: retryAfter ? Math.floor(retryAfter) : null }),
    { status: 429, headers },
  );
}

function islahQuota(detail, retryAfter) {
  const headers = { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" };
  if (retryAfter) headers["retry-after"] = String(Math.max(1, Math.floor(retryAfter)));
  return new Response(
    JSON.stringify({ error: "quota", detail, retryAfterSeconds: retryAfter ? Math.floor(retryAfter) : null }),
    { status: 429, headers },
  );
}

async function logIslah(env, started, promptChars, systemChars, tokensIn, tokensOut, model, status) {
  try {
    await env.DB.prepare(
      "INSERT INTO islah_log (ts, prompt_chars, system_chars, tokens_in, tokens_out, model, status, ms) " +
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
    )
      .bind(new Date().toISOString(), promptChars, systemChars, tokensIn, tokensOut, String(model || ""), String(status || ""), Date.now() - started)
      .run();
  } catch (error) {
    // a missing log table must never fail an answer
  }
}

async function serveIslahText(request, env) {
  const noStore = { "cache-control": "no-store" };
  if (request.method !== "POST") return json({ error: "method" }, 405, noStore);
  if (!env.DB) return json({ error: "unavailable", detail: "no database" }, 503, noStore);

  const accepted = [cleanSecret(env.ISLAH_KEY || "")].filter(Boolean);
  if (!accepted.length) return json({ error: "unconfigured", detail: "ISLAH_KEY is not set" }, 503, noStore);
  const given = cleanSecret(request.headers.get("x-islah-key") || "");
  if (!accepted.some((key) => sameSecret(given, key))) {
    return json({ error: "unauthorized" }, 401, noStore);
  }

  const declared = Number(request.headers.get("content-length") || "0");
  if (declared > 64 * 1024) return json({ error: "too_large", detail: "body over 64 KB" }, 413, noStore);

  let body = null;
  try {
    body = await request.json();
  } catch (error) {
    return json({ error: "bad_json" }, 400, noStore);
  }
  if (!body || typeof body !== "object") return json({ error: "bad_json" }, 400, noStore);

  const prompt = typeof body.prompt === "string" ? body.prompt.trim() : "";
  const system = typeof body.system === "string" ? body.system.trim() : "";
  if (!prompt) return json({ error: "bad_json", detail: "prompt is empty" }, 400, noStore);
  const promptMax = cfg(env, "islahPromptChars");
  const systemMax = cfg(env, "islahSystemChars");
  if (prompt.length > promptMax) {
    return json({ error: "too_large", detail: "prompt over " + promptMax + " characters" }, 413, noStore);
  }
  if (system.length > systemMax) {
    return json({ error: "too_large", detail: "system over " + systemMax + " characters" }, 413, noStore);
  }
  const wanted = Number(body.maxTokens);
  const maxTokens = Number.isFinite(wanted) && wanted > 0
    ? Math.min(Math.floor(wanted), cfg(env, "islahMaxTokens"))
    : cfg(env, "islahDefaultTokens");
  const wantedTemp = Number(body.temperature);
  const temperature = Number.isFinite(wantedTemp) && wantedTemp >= 0 && wantedTemp <= 2 ? wantedTemp : 0;

  // An optional model name, from the same three the worker already knows. Absent means the
  // fixed order below, exactly as before; a name outside the list is refused rather than
  // quietly replaced, so the caller never thinks it chose a model it did not get.
  let requested = "";
  if (body.model !== undefined && body.model !== null && String(body.model).trim() !== "") {
    requested = String(body.model).trim();
    if (!MODELS.includes(requested)) {
      return json({ error: "bad_model", detail: "model must be one of: " + MODELS.join(", ") }, 400, noStore);
    }
  }

  const now = new Date();
  const day = damascusDay(now);
  const started = Date.now();

  // Per minute, on a key of its own.
  const bucket = minuteBucket(now);
  await env.DB.prepare(
    "INSERT INTO rate_minute (bucket, device_id, count) VALUES (?, ?, 0) ON CONFLICT(bucket, device_id) DO NOTHING",
  ).bind(bucket, "islah:min").run();
  const rate = await env.DB.prepare(
    "UPDATE rate_minute SET count = count + 1 WHERE bucket = ? AND device_id = ? RETURNING count",
  ).bind(bucket, "islah:min").first();
  if (rate && Number(rate.count) > cfg(env, "islahPerMinute")) {
    return islahRate("طلبات كثيرة بسرعة. الحد " + cfg(env, "islahPerMinute") + " في الدقيقة.", 60);
  }

  // The phone's share is read first, and nothing is spent while it is short.
  const spent = await env.DB.prepare(
    "SELECT requests, tokens_in, tokens_out FROM global_daily WHERE day = ?",
  ).bind(day).first();
  const usedRequests = spent ? Number(spent.requests) || 0 : 0;
  const usedTokens = spent ? (Number(spent.tokens_in) || 0) + (Number(spent.tokens_out) || 0) : 0;
  const requestsLeft = cfg(env, "globalRequests") - usedRequests;
  const tokensLeft = cfg(env, "globalTokens") - usedTokens;
  if (requestsLeft < cfg(env, "islahGlobalFloor") || tokensLeft <= 0) {
    return islahQuota(
      "الحصة المشتركة أوشكت على الانتهاء (بقي " + Math.max(0, requestsLeft) + " طلباً). نوال أولاً.",
      secondsToMidnight(now),
    );
  }

  // islah's own daily counter, apart from every other counter in the database.
  const allowed = await bumpCounter(env, day, "islah:day", cfg(env, "islahPerDay"));
  if (!allowed) {
    return islahQuota("خلصت حصة islah اليومية (" + cfg(env, "islahPerDay") + " طلباً).", secondsToMidnight(now));
  }

  const global = await env.DB.prepare(
    "INSERT INTO global_daily (day, requests, tokens_in, tokens_out) VALUES (?, 1, 0, 0) " +
      "ON CONFLICT(day) DO UPDATE SET requests = requests + 1 " +
      "WHERE requests < ? AND (tokens_in + tokens_out) < ?",
  ).bind(day, cfg(env, "globalRequests"), cfg(env, "globalTokens")).run();
  if (!global.meta || global.meta.changes === 0) {
    return islahQuota("وصلت الخدمة حدّها اليومي.", secondsToMidnight(now));
  }

  const parts = [{ text: prompt }];
  const payload = JSON.stringify({
    contents: [{ role: "user", parts }],
    ...(system ? { systemInstruction: { parts: [{ text: system }] } } : {}),
    generationConfig: { temperature, maxOutputTokens: maxTokens },
  });

  const keys = apiKeys(env);
  if (!keys.length) {
    await logIslah(env, started, prompt.length, system.length, 0, 0, "", "unconfigured");
    return json({ error: "unavailable", detail: "no Gemini key configured" }, 503, noStore);
  }
  const ids = [];
  for (const key of keys) ids.push(await keyId(key));
  const cooled = await activeCooldowns(env);
  const totalMs = cfg(env, "islahMs");
  const modelMs = cfg(env, "islahModelMs");
  const left = () => totalMs - (Date.now() - started);
  const attempts = [];
  let last = "no attempt";
  // The model the caller asked for goes first; the fixed order follows as the fallback, so a
  // 404 or a 429 on it still ends with an answer from one of the other two.
  const order = requested ? [requested, ...MODELS.filter((name) => name !== requested)] : MODELS;

  for (const model of order) {
    let usable = false;
    for (let k = 0; k < keys.length; k += 1) {
      if (!cooled.has(ids[k] + "|" + model)) {
        usable = true;
        break;
      }
    }
    if (!usable) {
      attempts.push({ model, version: "-", status: 0, detail: "every key cooling down" });
      continue;
    }
    for (const version of API_VERSIONS) {
      if (left() < 1_200) break;
      for (let k = 0; k < keys.length; k += 1) {
        if (left() < 1_200) break;
        if (cooled.has(ids[k] + "|" + model)) continue;
        const budget = Math.min(modelMs, left());
        const attempt = await callGemini(env, version, keys[k], model, payload, budget);
        if (attempt.ok) {
          await recordModelOk(env, model);
          const usage = attempt.usage || {};
          const tin = Number(usage.promptTokenCount || 0);
          const tout = Number(usage.candidatesTokenCount || 0);
          try {
            if (tin || tout) {
              await env.DB.prepare(
                "UPDATE global_daily SET tokens_in = tokens_in + ?, tokens_out = tokens_out + ? WHERE day = ?",
              ).bind(tin, tout, day).run();
            }
          } catch (error) {
            // accounting must never fail the answer the caller is waiting for
          }
          await logIslah(env, started, prompt.length, system.length, tin, tout, model, "ok");
          return json({ text: attempt.text, model, usage }, 200, noStore);
        }
        attempts.push({ model, version, key: k + 1, status: attempt.status, detail: attempt.detail });
        last = model + " " + attempt.status + ": " + attempt.detail;
        if (attempt.status === 400) break;
        if (attempt.status === 401 || attempt.status === 403) {
          cooled.add(ids[k] + "|" + model);
          await coolDown(env, ids[k], model, new Date(Date.now() + 3_600_000).toISOString(), "key rejected " + attempt.status);
          continue;
        }
        if (attempt.status === 429) {
          cooled.add(ids[k] + "|" + model);
          await coolDown(env, ids[k], model, coolUntil(attempt.detail), "quota " + attempt.status);
          await recordModelLimit(env, model, attempt.detail);
          continue;
        }
      }
    }
  }

  const timedOut = left() < 1_500;
  await logIslah(env, started, prompt.length, system.length, 0, 0, "", timedOut ? "timeout" : "upstream");
  return json(
    { error: timedOut ? "timeout" : "upstream", detail: last, attempts: attempts.slice(-6) },
    timedOut ? 504 : 502,
    noStore,
  );
}
