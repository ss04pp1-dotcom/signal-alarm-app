// v1.23.82 (the D1 round) — a tiny in-memory D1 double for the mock-based
// worker suites. NOT a SQL engine: it dispatches on the EXACT statement
// shapes src/worker.js issues (every one is a fixed string built by the
// d1* helpers), so a suite can exercise the D1 paths without Cloudflare.
//
// Supported statements (see the d1* helpers in src/worker.js):
//   INSERT OR IGNORE INTO signals (...) VALUES (?..)
//   UPDATE signals SET <cols> WHERE signalId = ?
//   SELECT createdAt FROM signals WHERE targetDeviceId = ? ORDER BY createdAt DESC LIMIT 1
//   SELECT signalId, type, ... FROM signals WHERE targetDeviceId = ? ORDER BY createdAt DESC LIMIT ?
//   INSERT INTO devices (...) VALUES (...) ON CONFLICT(deviceId) DO UPDATE SET ...
//   SELECT fcmToken FROM devices WHERE deviceId = ?
//   DELETE FROM signals WHERE createdAt < ?          (Round 2 fix backend#3:
//                                          the createdAt>0 guard is gone —
//                                          createdAt=0 rows prune too)
//   DELETE FROM devices WHERE deviceId = ?           (Round 2 fix backend#4:
//                                          the zombie sweep's mirror twin)
//
// Usage:
//   const { d1, tables } = makeFakeD1();
//   env.SIGNAL_DB = d1;           // tables.signals / tables.devices = Maps
//
// Run: imported by test/signal-put.mjs and test/sig-bridge.mjs.

export function makeFakeD1() {
  const tables = {
    signals: new Map(), // signalId -> row object
    devices: new Map(), // deviceId -> row object
  };
  let clock = () => Date.now();

  function dispatch(sql, params) {
    const s = String(sql).trim();

    // --- signals inserts --------------------------------------------------
    let m = s.match(/^INSERT OR IGNORE INTO signals/i);
    if (m) {
      const [signalId, targetDeviceId, type, title, message, senderName, status, createdAt, updatedAt, expiresAt] = params;
      if (tables.signals.has(signalId)) return { meta: { changes: 0 } };
      tables.signals.set(signalId, {
        signalId, targetDeviceId, type, title, message, senderName,
        status, createdAt: Number(createdAt), updatedAt: Number(updatedAt),
        expiresAt: expiresAt === null ? null : Number(expiresAt),
      });
      return { meta: { changes: 1 } };
    }

    // --- signals meta updates ---------------------------------------------
    m = s.match(/^UPDATE signals SET (.+) WHERE signalId = \?$/i);
    if (m) {
      const cols = m[1].split(',').map((c) => c.trim().split(/\s*=\s*\?$/)[0]);
      const signalId = params[params.length - 1];
      const row = tables.signals.get(signalId);
      if (!row) return { meta: { changes: 0 } };
      cols.forEach((c, i) => { row[c] = params[i]; });
      return { meta: { changes: 1 } };
    }

    // --- signals newest probe ----------------------------------------------
    m = s.match(/^SELECT createdAt FROM signals WHERE targetDeviceId = \? ORDER BY createdAt DESC LIMIT 1$/i);
    if (m) {
      const did = params[0];
      let newest = null;
      for (const row of tables.signals.values()) {
        if (row.targetDeviceId !== did) continue;
        if (!newest || Number(row.createdAt) > Number(newest.createdAt)) newest = row;
      }
      return { results: newest ? [newest] : [], first: newest || null };
    }

    // --- signals pending page ----------------------------------------------
    m = s.match(/^SELECT signalId, type, title, message, senderName, createdAt, status FROM signals WHERE targetDeviceId = \? ORDER BY createdAt DESC LIMIT \?$/i);
    if (m) {
      const did = params[0];
      const limit = Number(params[1]);
      const rows = [...tables.signals.values()]
        .filter((r) => r.targetDeviceId === did)
        .sort((a, b) => Number(b.createdAt) - Number(a.createdAt))
        .slice(0, limit);
      return { results: rows, first: rows[0] || null };
    }

    // --- devices upsert ------------------------------------------------------
    m = s.match(/^INSERT INTO devices .*ON CONFLICT\(deviceId\) DO UPDATE/i);
    if (m) {
      const [deviceId, fcmToken, appType, deviceName, ownerUid, updatedAt] = params;
      const cur = tables.devices.get(deviceId) || {
        deviceId, fcmToken: null, appType: null, deviceName: null, ownerUid: null, updatedAt: 0,
      };
      const next = {
        deviceId,
        fcmToken: fcmToken !== null && fcmToken !== undefined ? fcmToken : cur.fcmToken,
        appType: appType !== null && appType !== undefined ? appType : cur.appType,
        deviceName: deviceName !== null && deviceName !== undefined ? deviceName : cur.deviceName,
        ownerUid: ownerUid !== null && ownerUid !== undefined ? ownerUid : cur.ownerUid,
        updatedAt: Number(updatedAt),
      };
      tables.devices.set(deviceId, next);
      return { meta: { changes: 1 } };
    }

    // --- devices token read ---------------------------------------------------
    m = s.match(/^SELECT fcmToken FROM devices WHERE deviceId = \?$/i);
    if (m) {
      const row = tables.devices.get(params[0]);
      return { results: row ? [row] : [], first: row || null };
    }

    // --- signals TTL sweep ------------------------------------------------------
    // Round 2 fix (backend#3): createdAt=0 rows (hostile/legacy mirrors)
    // prune with the rest — the `createdAt > 0` guard was unbounded growth.
    m = s.match(/^DELETE FROM signals WHERE createdAt < \?$/i);
    if (m) {
      const cutoff = Number(params[0]);
      let changes = 0;
      for (const [id, row] of tables.signals.entries()) {
        if (Number(row.createdAt) < cutoff) { tables.signals.delete(id); changes++; }
      }
      return { meta: { changes } };
    }

    // --- devices zombie-mirror delete --------------------------------------------
    // Round 2 fix (backend#4): the zombie sweep drops the D1 mirror row with
    // the Firestore doc.
    m = s.match(/^DELETE FROM devices WHERE deviceId = \?$/i);
    if (m) {
      const gone = tables.devices.delete(params[0]);
      return { meta: { changes: gone ? 1 : 0 } };
    }

    throw new Error('fake-d1: unsupported statement: ' + s.slice(0, 120));
  }

  const d1 = {
    prepare(sql) {
      let bound = [];
      const stmt = {
        bind(...args) { bound = args; return stmt; },
        async first() {
          const r = dispatch(sql, bound);
          return r.first !== undefined ? r.first : (r.results && r.results[0]) || null;
        },
        async all() { return { results: (dispatch(sql, bound).results) || [] }; },
        async run() { return dispatch(sql, bound); },
      };
      return stmt;
    },
    // test hooks
    __setClock(fn) { clock = fn; },
    __tables: tables,
  };
  return { d1, tables };
}
