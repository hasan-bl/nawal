-- D1 database: nawal-quota (id af6aee2d-be2f-4cbb-8487-eeb16498bb09)
CREATE TABLE IF NOT EXISTS devices (
  id TEXT PRIMARY KEY,
  token_hash TEXT NOT NULL UNIQUE,
  created_at TEXT NOT NULL,
  created_ip TEXT,
  revoked_at TEXT,
  units_per_day INTEGER NOT NULL DEFAULT 150,
  units_until TEXT
);
CREATE TABLE IF NOT EXISTS usage_daily (
  day TEXT NOT NULL,
  device_id TEXT NOT NULL,
  used INTEGER NOT NULL DEFAULT 0,
  tokens_in INTEGER NOT NULL DEFAULT 0,
  tokens_out INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (day, device_id)
);
CREATE TABLE IF NOT EXISTS global_daily (
  day TEXT PRIMARY KEY,
  requests INTEGER NOT NULL DEFAULT 0,
  tokens_in INTEGER NOT NULL DEFAULT 0,
  tokens_out INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS rate_minute (
  bucket TEXT NOT NULL,
  device_id TEXT NOT NULL,
  count INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (bucket, device_id)
);
CREATE TABLE IF NOT EXISTS reg_daily (
  day TEXT NOT NULL,
  key TEXT NOT NULL,
  count INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (day, key)
);
CREATE TABLE IF NOT EXISTS codes (
  code_hash TEXT PRIMARY KEY,
  units_per_day INTEGER NOT NULL DEFAULT 1000,
  days INTEGER NOT NULL DEFAULT 30,
  used_by_device TEXT,
  used_at TEXT,
  created_at TEXT NOT NULL,
  expires_at TEXT,
  note TEXT
);
CREATE INDEX IF NOT EXISTS idx_usage_device ON usage_daily (device_id, day);
