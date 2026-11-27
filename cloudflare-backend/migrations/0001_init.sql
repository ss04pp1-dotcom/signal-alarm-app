-- v1.23.82 (the D1 round) — the kid's signal inbox + the device push-token
-- mirror, on Cloudflare D1 (free tier: 5M rows read / 100K rows written per
-- day — vs Firestore Spark's 50K document READS per day, the quota the kid
-- phone's old safety nets burned by 04:09 UTC on 2026-11-20).
--
-- DESIGN — "kisu Firestore kisu D1 e" (the split the owner asked for):
--   * D1  = the HOT lane: the pending poll's query surface (the single
--     biggest read burner), the /api/signal/put inbox insert, and the
--     devices.fcmToken mirror /api/signal/put pushes through. All rows are
--     SMALL (< ~3 KB): pending NEVER echoes payload fields (screenshots,
--     photos, audio, reports stay in Firestore, which the OWNER reads), so
--     no row ever carries a media blob.
--   * Firestore = the source of truth + the owner's read surface: every
--     signal the Worker accepts is ALSO mirrored there (best-effort), so
--     old apps, the owner's result reads, the pair/poll lane and the
--     Vercel backup keep working unchanged.
--   * Fallback doctrine (same as RATE_LIMIT_KV / MEDIA_R2): the binding is
--     OPTIONAL at runtime. No SIGNAL_DB in env -> every D1 call is skipped
--     and the exact v1.23.81 Firestore behavior serves the request.
--
-- Idempotent by design: the deploy workflow re-runs this file on every
-- deploy (wrangler d1 execute --remote --file), so every statement must be
-- safe to replay.

CREATE TABLE IF NOT EXISTS signals (
  signalId TEXT PRIMARY KEY,
  targetDeviceId TEXT NOT NULL,
  type TEXT NOT NULL DEFAULT '',
  title TEXT NOT NULL DEFAULT '',
  message TEXT NOT NULL DEFAULT '',
  senderName TEXT,
  status TEXT,
  createdAt INTEGER NOT NULL DEFAULT 0,
  updatedAt INTEGER NOT NULL DEFAULT 0,
  deliveredAt INTEGER,
  expiresAt INTEGER
);

CREATE INDEX IF NOT EXISTS idx_signals_target_created
  ON signals(targetDeviceId, createdAt DESC);

-- Round 2 fix (backend#3): the TTL cron's sweep DELETE (createdAt < cutoff)
-- is a createdAt-ONLY predicate — the composite (targetDeviceId, createdAt)
-- index above cannot serve it, so the sweep full-scanned the signals table
-- every 30 min (on the free D1 tier that reads every row, every run, as the
-- inbox grows). Leading-column index on createdAt serves the sweep.
-- Safe to replay (IF NOT EXISTS), like every statement in this file.
CREATE INDEX IF NOT EXISTS idx_signals_created
  ON signals(createdAt);

-- The push-token mirror. /api/signal/put reads the token from HERE first
-- (one D1 read, zero Firestore) and only falls to the Firestore devices doc
-- on a miss/stale-UNREGISTERED — the send path can no longer die on the
-- Firestore read quota. Written by: /api/pair/register, /api/dev-bridge/write
-- (updatedAt refresh), /api/send (dead-token clear) and /api/signal/put
-- (dead-token clear).
CREATE TABLE IF NOT EXISTS devices (
  deviceId TEXT PRIMARY KEY,
  fcmToken TEXT,
  appType TEXT,
  deviceName TEXT,
  ownerUid TEXT,
  updatedAt INTEGER NOT NULL DEFAULT 0
);
