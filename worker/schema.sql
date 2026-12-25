CREATE TABLE IF NOT EXISTS reports (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  day TEXT NOT NULL,
  device_id TEXT NOT NULL,
  app_version TEXT,
  model TEXT,
  path TEXT,
  kind TEXT,
  message TEXT,
  raw_excerpt TEXT,
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS reports_created ON reports(created_at DESC);

-- Which key/model pairs are sitting out, and until when. Keyed by a hash of the key, never the key.
CREATE TABLE IF NOT EXISTS key_cooldown (
 key_id TEXT NOT NULL,
 model TEXT NOT NULL,
 until_ts TEXT NOT NULL,
 reason TEXT,
 PRIMARY KEY (key_id, model)
);
