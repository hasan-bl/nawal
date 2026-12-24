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
