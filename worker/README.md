# nawal-proxy — the Cloudflare Worker behind نوال (strong mode + app downloads)

Everything below is what a future agent needs to run this without the agent that built it.

## Where it lives

- Cloudflare account: `hasanbelal2000@gmail.com`, account id `c5c3f8845a33e959e1bcd8105b5dc0a5`
  (the Cloudflare password is in the vault as «حساب Cloudflare — نوال»).
- Worker name: `nawal-proxy`
- Public URL: https://nawal-proxy.hasanbelal2000.workers.dev
- Secrets on the worker (set in the dashboard, never in this file):
  - `GEMINI_API_KEY` — the Gemini API key (vault: «مفتاح Gemini — الوضع القوي لنوال»)
  - `APP_KEY` — legacy shared key for old installs (vault: «كلمة سر سيرفر نوال (APP_KEY)»)
  - `APP_KEY_ALIASES` — optional comma-separated extra accepted shared keys (currently unset)
- D1 binding: name `DB` → database `nawal-quota`, id `af6aee2d-be2f-4cbb-8487-eeb16498bb09`

## Deploying

The dashboard's **Deploy** button re-publishes the code the dashboard has stored, which is usually
older than what you uploaded — it will silently roll the worker back. So:

1. Change secrets / D1 settings in the dashboard first (those steps deploy the stored code).
2. Upload this file **last**, over the account API with the D1 binding in the metadata:

```
PUT https://api.cloudflare.com/client/v4/accounts/<account>/workers/scripts/nawal-proxy
Content-Type: multipart/form-data
  metadata = {"main_module":"worker.js","compatibility_date":"2026-01-01",
              "bindings":[{"type":"d1","name":"DB","id":"af6aee2d-be2f-4cbb-8487-eeb16498bb09"}]}
  worker.js = <this file>   (part content-type: application/javascript+module)
```

The multipart part for `worker.js` **must** be sent as `application/javascript+module`, otherwise
Cloudflare parses it as a classic worker and rejects `export default`.
From a browser session signed into the dashboard this works with `fetch()` and a `FormData`
(no API token needed); from outside, use an API token with Workers Scripts:Edit.

After any dashboard Deploy, re-check that the D1 binding is still attached and re-upload this file.

## Routes

| Route | What it does |
|---|---|
| `POST /` | The vision endpoint. `Authorization: Bearer <device token>` (new) or `x-app-key: <shared key>` (legacy). Body `{image, mode: read\|find\|describe, target}`. |
| `POST /nawal/register` | `{}` → `{deviceId, token, unitsPerDay, validUntil, text}`. `{"code":"XXXXXXXX"}` also works and grants the code's quota. |
| `POST /nawal/redeem` | Bearer token + `{"code":"XXXXXXXX"}` → raises that device's quota. |
| `GET /nawal/quota` | Bearer token → `{limit, used, remaining, resetsInSeconds, text}`. |
| `GET /nawal/version.json` | Reads the repo's version.json, rewrites `url` to this worker, keeps versionCode/versionName/size/sha256. |
| `GET /nawal/latest.apk` | Streams the newest release APK from GitHub (Range supported). |
| `GET /nawal/Nawal-<version>.apk` | Streams that exact release (Range supported). |
| `GET /` | `{"ok":true}` health check. |

Quota failures return **429** `{error:"quota", text:"<Arabic sentence>", retryAfterSeconds:N}`.
Auth failures return **401** with an Arabic `text` the app speaks aloud.

## Quota rules (all in `CONFIG` near the top of the code)

| Constant | Value | Meaning |
|---|---|---|
| dailyUnits | 150 | free allowance per registered device per Damascus day |
| legacyUnits | 30 | allowance for installs still using `x-app-key`, keyed by client IP |
| codeUnits / codeDays | 1000 / 30 | allowance and duration granted by an activation code |
| globalRequests | 5000 | whole-Worker requests per day |
| globalTokens | 4000000 | whole-Worker Gemini tokens (in + out) per day |
| devicePerMinute | 30 | per-device rate limit |
| registrationsPerIpDay | 3 | new devices per IP per day |
| registrationsPerDay | 50 | beyond this a registration must carry an activation code |

Changing any of these means editing the file and re-uploading (30 seconds). The day boundary is
Damascus midnight, computed with `Intl.DateTimeFormat` (`Asia/Damascus`), not a fixed offset.
Token usage comes from Gemini's `usageMetadata` (`promptTokenCount`, `candidatesTokenCount`).

## D1 schema

See `schema.sql` in this folder. Tables:

- `devices(id, token_hash, created_at, created_ip, revoked_at, units_per_day, units_until)`
  — only the SHA-256 of the token is stored. Revoke a device with `UPDATE devices SET revoked_at = <iso> WHERE id = ?`.
- `usage_daily(day, device_id, used, tokens_in, tokens_out)` — per device per Damascus day.
  Legacy installs appear with `device_id = 'ip:<client ip>'`.
- `global_daily(day, requests, tokens_in, tokens_out)` — whole-worker totals per day.
- `rate_minute(bucket, device_id, count)` — per-minute counter, `bucket` = `YYYY-MM-DDTHH:MM` Damascus.
- `reg_daily(day, key, count)` — registration counters; `key` is `ip:<addr>` or `all`.
- `codes(code_hash, units_per_day, days, used_by_device, used_at, created_at, expires_at, note)`

Queries a future agent will want:

```sql
SELECT day, used, tokens_in, tokens_out FROM usage_daily WHERE device_id = ? ORDER BY day DESC LIMIT 30;
SELECT * FROM global_daily ORDER BY day DESC LIMIT 14;
SELECT count(*) FROM devices WHERE revoked_at IS NULL;
```

## Activation codes

Codes are rows in `codes`. A code is 8 characters from `ABCDEFGHJKLMNPQRSTUVWXYZ23456789`
(no 0/O/1/I), and the stored value is `sha256("nawal:" + CODE.toUpperCase())` — the plaintext is
never stored, so an existing code cannot be recovered from the database.

Mint new ones with `mint-codes.py` (prints the plaintext codes to stderr and SQL to stdout), then
run the SQL against D1 (dashboard → D1 → nawal-quota → console, or the D1 query API):

```
python3 mint-codes.py 10 1000 30 > codes.sql
```

Redeeming is atomic: `UPDATE codes SET used_by_device=? WHERE code_hash=? AND used_by_device IS NULL`.

## Release downloads

`/nawal/latest.apk` resolves the newest tag from `https://github.com/hasan-bl/nawal/releases/latest`
(redirect header, no API rate limit), falls back to the GitHub API, then to the `KNOWN` table in the
code. `/nawal/version.json` reads `raw.githubusercontent.com/hasan-bl/nawal/main/version.json` and
rewrites only `url`.

**Maintenance trap:** `KNOWN` holds the size and sha256 per release. If a new release is published
and neither `KNOWN` nor the repo's `version.json` describes it, the worker falls back to the newest
release it can describe fully — so an update would not be offered. After each release, either add an
entry to `KNOWN` or make sure the repo's `version.json` names that version.

## Behaviour verified on 2026-12-24

Registration, quota counting, quota exhaustion (429), global cap (429), per-device rate limit (429),
per-IP registration limit (429), code redemption, code reuse rejection, missing token (401),
APK streaming with Range (206) and byte-exact sha256, version.json rewrite, and the legacy
`x-app-key` path all tested against the live worker.
