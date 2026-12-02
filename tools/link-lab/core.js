// Rylaide link simulator core. A line-by-line port of the app's own rules
// (Build 33): VoiceLevelPolicy, VoiceBundle sizes, JitterBuffer, RelayRouter,
// the 4-packet backlog guard, pings, presence, PathHealth and reconnect.
// Only the radio is made up (see RADIO below), and its numbers are editable.
(function (root) {
'use strict';

const FRAME = 20;
const LEVELS = [
  { name: 'normal', bitrate: 16000, fpp: 3 },
  { name: 'weak', bitrate: 12000, fpp: 4 },
  { name: 'poor', bitrate: 8000, fpp: 5 },
  { name: 'minimal', bitrate: 6000, fpp: 8 }, // Build 34
];
const PACKET_OVERHEAD = 3 + 8 + 24 + 8; // bundle hdr + relay hdr + crypto + type/seq
const MAX_IN_FLIGHT = 4, IN_FLIGHT_EXPIRY = 4000;
const PING_EVERY = 2000, CONGESTED_RTT = 1000, RECOVERED_RTT = 400;
const PRESENCE_EVERY = 3000, PRESENCE_EXPIRY = 10000;
const DEFAULT_TTL = 4;
const WEAK_RIDER_RTT = 500, WEAK_RIDER_SILENT = 4500;

// ---- Radio assumptions (editable from the page) ----
const RADIO = {
  budgetDb: 110,        // margin 0 dB at about 300 m in the open (field test: over 200 m)
  pathExp: 2.7,         // how fast signal falls with distance
  bodyDb: 4,            // phone in a pocket / rider's body
  wifiAboveDb: 15,      // above this margin Nearby runs on Wi-Fi
  btBelowDb: 5,         // below this it falls back to Bluetooth
  dropBelowDb: -4,      // link breaks below this
  discoverAboveDb: 0,   // must be this strong to be found again
  connectMinMs: 3000, connectMaxMs: 12000, // observed 7 to 52 s on real phones
  disconnectAfterMs: 6000, // Nearby reports a dead link after about this long
  internetOneWayMs: 140, internetJitterMs: 60, internetLoss: 0.01,
};
const MODES = {
  wifi: { pps: 80, bps: 40000, low: false, label: 'Wi-Fi' },
  medium: { pps: 30, bps: 8000, low: false, label: 'medium' },
  bt: { pps: 14, bps: 3000, low: true, label: 'Bluetooth' },
};

function rngFrom(seed) { let s = seed >>> 0 || 1; return () => { s ^= s << 13; s >>>= 0; s ^= s >> 17; s ^= s << 5; s >>>= 0; return s / 4294967296; }; }

// ---- VoiceLevelPolicy (audio/VoiceLevel.kt) ----
class LevelPolicy {
  constructor(maxLevel = 2) { this.level = 0; this.betterSince = -1; this.since = 0; this.maxLevel = maxLevel; }
  update(now, linked, avgRtt, low, lastSkip) {
    if (!linked) { this.level = 0; this.betterSince = -1; return 0; }
    const skipped = lastSkip > 0 && now - lastSkip < 5000;
    let wanted = (skipped || avgRtt > 600) ? 2 : (low || avgRtt > 300) ? 1 : 0;
    // Still skipping 2 s after reaching the lightest level: one step lighter (Build 34).
    if (skipped && this.level >= 2 && lastSkip > this.since + 2000) wanted = Math.min(this.level + 1, this.maxLevel);
    else if (wanted === 2 && this.level > 2 && skipped) wanted = this.level;
    if (wanted > this.level) { this.level = wanted; this.betterSince = -1; this.since = now; }
    else if (wanted < this.level) {
      if (this.betterSince < 0) this.betterSince = now;
      if (now - this.betterSince >= 10000) { this.level--; this.betterSince = now; this.since = now; }
    } else this.betterSince = -1;
    return this.level;
  }
}

// ---- JitterBuffer (audio/JitterBuffer.kt), with the ride settings ----
class Jitter {
  constructor(fixed = false, smart = false) {
    this.smart = smart; this.offs = []; this.stretch = 0; this.stretched = 0; // smart = Build 35 buffer
    this.fixed = fixed; this.wait = 0; this.stale = 0; // fixed = Build 34 jitter fixes
    this.pre = 3; this.maxFrames = 18; this.catchUp = 6; this.minPre = 3; this.maxPre = 9; this.conceal = 2;
    this.packetFrames = 0; this.target = 3; this.resumeAt = -1; this.packets = new Map(); this.highest = -1; this.next = -1;
    this.playing = false; this.empty = 0; this.good = 0; this.concealed = 0; this.filled = 0; this.late = 0; this.skipped = 0;
  }
  fit(n) {
    if (n <= this.packetFrames) return;
    this.packetFrames = n; this.minPre = Math.max(this.minPre, n); this.maxPre = Math.max(this.maxPre, n * 3);
    this.maxFrames = Math.max(this.maxFrames, n * 6); this.catchUp = Math.max(this.catchUp, n * 2);
    if (this.target < this.minPre) this.target = this.minPre;
  }
  firstKey() { let m = Infinity; for (const k of this.packets.keys()) if (k < m) m = k; return m; }
  unwrap(s16) {
    if (this.highest < 0) { this.highest = s16; return s16; }
    const diff = ((((s16 - (this.highest & 0xFFFF)) + 32768) & 0xFFFF) - 32768);
    const s = this.highest + diff; if (s > this.highest) this.highest = s; return s;
  }
  markResume(s16) { if (this.highest < 0) return; this.resumeAt = this.unwrap(s16); }
  grow() { this.good = 0; if (!this.smart && this.target < this.maxPre) this.target++; }
  /** Build 35: called once per packet with its first frame number and the arrival time. */
  arrived(s16, now, frames) {
    if (!this.smart) return;
    if (this.aHigh === undefined || this.aHigh < 0) this.aHigh = s16;
    const dd = ((((s16 - (this.aHigh & 0xFFFF)) + 32768) & 0xFFFF) - 32768), un = this.aHigh + dd;
    if (un > this.aHigh) this.aHigh = un;
    const s = un + frames - 1; // last frame: sent right after it was captured (own counter, never reset)
    this.offs.push([now, now - s * 20]);
    while (this.offs.length && now - this.offs[0][0] > 4000) this.offs.shift();
    const v = this.offs.map(o => o[1]); const base = Math.min(...v);
    const j = v.map(x => x - base).sort((a, b) => a - b);
    const p95 = j[Math.min(j.length - 1, Math.floor(j.length * 0.95))];
    this.target = Math.max(this.minPre, Math.min(this.maxPre, frames + Math.ceil(p95 / 20)));
  }
  unwrapPeek(s16) { const diff = ((((s16 - (this.highest & 0xFFFF)) + 32768) & 0xFFFF) - 32768); return this.highest + diff; }
  put(s16, data) {
    const s = this.unwrap(s16);
    if (this.playing && s < this.next) { this.late++; this.grow(); return; }
    if (this.fixed) while (this.packets.size && this.firstKey() < s - this.maxFrames) { this.packets.delete(this.firstKey()); this.stale++; }
    this.packets.set(s, data);
    while (this.packets.size > this.maxFrames) { this.packets.delete(this.firstKey()); if (this.playing) this.next = this.firstKey(); }
    if (!this.playing && this.packets.size >= this.target) { this.playing = true; this.next = this.firstKey(); this.empty = 0; this.wait = 0; }
  }
  take() { // returns data, 'miss', or null
    if (!this.playing) {
      if (this.fixed && this.packets.size && ++this.wait >= 10) { this.playing = true; this.next = this.firstKey(); this.empty = 0; this.wait = 0; }
      else return null;
    }
    if (this.fixed && this.packets.size && this.firstKey() - this.next > this.maxFrames) this.next = this.firstKey();
    if (this.resumeAt >= 0 && this.packets.size && this.firstKey() === this.resumeAt && this.next < this.resumeAt && !this.packets.has(this.next)) this.next = this.resumeAt;
    if (this.resumeAt >= 0 && this.resumeAt < this.next) this.resumeAt = -1;
    const d = this.packets.get(this.next);
    if (d !== undefined) {
      this.packets.delete(this.next); this.next++; this.empty = 0; this.good++;
      if (!this.smart && this.good >= 500 && this.target > this.minPre) { this.target--; this.good = 0; }
      this.stretch = 0;
      const extra = this.smart ? Math.max(2, this.packetFrames) : this.catchUp; // Build 35 sheds waiting delay sooner
      if (this.packets.size > this.target + extra && this.packets.size && this.firstKey() === this.next) {
        this.packets.delete(this.next); this.next++; this.skipped++;
      }
      return d;
    }
    if (this.packets.size) { this.next++; this.concealed++; this.grow(); return 'miss'; }
    this.empty++;
    if (this.smart && this.stretch < 8 && this.empty <= 8) { this.stretch++; this.stretched++; return 'miss'; } // wait up to 160 ms for late words
    if (this.empty <= this.conceal) { this.next++; this.filled++; return 'miss'; }
    if (this.empty > 5) { this.playing = false; this.highest = -1; this.next = -1; this.resumeAt = -1; }
    return null;
  }
}

// ---- RelayRouter (mesh/RelayRouter.kt). lateMs > 0 = Build 34 lateness check ----
class Router {
  constructor(me, win = 128, lateMs = 0) { this.me = me; this.win = win; this.h = new Map(); this.lateMs = lateMs; }
  slot(v) { return ((v % this.win) + this.win) % this.win; }
  lateness(h, num, now) {
    const off = now - num * 20;
    if (h.fastest === undefined) { h.fastest = off; h.fastestAt = now; return 0; }
    h.fastest += (now - h.fastestAt) / 1000 * 2; h.fastestAt = now;
    if (off < h.fastest) h.fastest = off;
    return off - h.fastest;
  }
  accept(type, origin, seq, ttl, now = 0) {
    if (origin === this.me) return null;
    const key = type + ':' + origin;
    let h = this.h.get(key); if (!h) { h = { newest: -1, seen: new Uint8Array(this.win), bad: 0 }; this.h.set(key, h); }
    const timed = this.lateMs > 0 && type === 4;
    let c;
    if (h.newest < 0) { c = seq; h.newest = c; h.seen[this.slot(c)] = 1; if (timed) this.lateness(h, c, now); }
    else {
      const diff = (((seq - (h.newest & 0xFFFF)) << 16) >> 16);
      c = h.newest + diff;
      if (timed && h.newest - c < this.win && c <= h.newest && h.seen[this.slot(c)]) return null;
      if (timed && h.newest - c < this.win && this.lateness(h, c, now) > this.lateMs) {
        this.staleDropped = (this.staleDropped || 0) + 1;
        return null;
      }
      if (c > h.newest) {
        if (c - h.newest >= this.win) h.seen.fill(0); else for (let v = h.newest + 1; v <= c; v++) h.seen[this.slot(v)] = 0;
        h.newest = c; h.seen[this.slot(c)] = 1;
      } else if (h.newest - c >= this.win) { if (timed && ++h.bad >= 12) { this.h.delete(key); return this.accept(type, origin, seq, ttl, now); } return null; }
      else if (h.seen[this.slot(c)]) return null;
      else h.seen[this.slot(c)] = 1;
    }
    h.bad = 0;
    return { deliver: true, forward: ttl > 1 };
  }
}

// ---- PathHealth + session state (mesh/PathHealth.kt, SessionState.kt) ----
class Health {
  constructor() { this.up = false; this.lastRx = 0; this.rtt = 0; this.rttBad = -1; this.goodSince = -1; this.state = 'DOWN'; this.out = []; }
  setUp(u, now) { if (u && !this.up) { this.lastRx = now; this.goodSince = -1; } this.up = u; }
  rx(now) { this.lastRx = now; this.out.push([now, 0]); }
  onRtt(ms, now) { this.rtt = ms; if (ms > 400) { if (this.rttBad < 0) this.rttBad = now; } else this.rttBad = -1; }
  evaluate(now) {
    if (!this.up || now - this.lastRx > 8000) { this.goodSince = -1; return this.state = 'DOWN'; }
    while (this.out.length && now - this.out[0][0] > 5000) this.out.shift();
    const loss = this.out.length < 10 ? 0 : this.out.filter(o => o[1]).length / this.out.length;
    const bad = now - this.lastRx > 4000 || (this.rttBad >= 0 && now - this.rttBad >= 3000) || loss > 0.1;
    if (bad) { this.goodSince = -1; return this.state = 'DEGRADED'; }
    if (this.state === 'UP') return this.state;
    const good = this.rtt < 250 && loss < 0.05 && now - this.lastRx < 4000;
    if (!good) { this.goodSince = -1; return this.state = 'DEGRADED'; }
    if (this.goodSince < 0) this.goodSince = now;
    return this.state = now - this.goodSince >= 5000 ? 'UP' : 'DEGRADED';
  }
}

// ---- EndpointBacklog (mesh/EndpointBacklog.kt, Build 34) ----
class Backlog {
  constructor(max = 4, expiry = 4000) { this.max = max; this.expiry = expiry; this.m = new Map(); }
  expire(now) { for (const [id, e] of this.m) if (now - e.at > this.expiry) this.m.delete(id); }
  count(r) { let c = 0; for (const e of this.m.values()) if (e.pending.has(r)) c++; return c; }
  withRoom(now, riders, limit = this.max) { this.expire(now); return riders.filter(r => this.count(r) < limit); }
  sent(now, id, riders) { if (riders.length) this.m.set(id, { at: now, pending: new Set(riders) }); }
  finished(id, r) { const e = this.m.get(id); if (!e) return; e.pending.delete(r); if (!e.pending.size) this.m.delete(id); }
  forget(r) { for (const [id, e] of this.m) { e.pending.delete(r); if (!e.pending.size) this.m.delete(id); } }
}

// ---- A road as a polyline; at(s) gives the point s metres along it ----
function Route(pts) {
  const seg = []; let L = 0;
  for (let i = 1; i < pts.length; i++) { const d = Math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1]); seg.push([L, d, pts[i - 1], pts[i]]); L += d; }
  return { length: L, pts, at(s) {
    for (const [a, d, p, q] of seg) if (s <= a + d) { const t = d ? (s - a) / d : 0; return [p[0] + (q[0] - p[0]) * t, p[1] + (q[1] - p[1]) * t]; }
    return pts[pts.length - 1];
  } };
}

// ---- Geometry: does the line between two riders cross an obstacle? ----
function segHitsCircle(ax, ay, bx, by, c) {
  const dx = bx - ax, dy = by - ay, L2 = dx * dx + dy * dy || 1;
  let t = ((c.cx - ax) * dx + (c.cy - ay) * dy) / L2; t = Math.max(0, Math.min(1, t));
  const px = ax + t * dx - c.cx, py = ay + t * dy - c.cy;
  return px * px + py * py < c.r * c.r;
}
function inRect(p, o) { return p.x >= o.x && p.x <= o.x + o.w && p.y >= o.y && p.y <= o.y + o.h; }
function segHits(ax, ay, bx, by, o) { return o.r ? segHitsCircle(ax, ay, bx, by, o) : segHitsRect(ax, ay, bx, by, o); }
function segHitsRect(ax, ay, bx, by, r) {
  // Liang-Barsky clip of segment against rect
  let t0 = 0, t1 = 1; const dx = bx - ax, dy = by - ay;
  const p = [-dx, dx, -dy, dy], q = [ax - r.x, r.x + r.w - ax, ay - r.y, r.y + r.h - ay];
  for (let i = 0; i < 4; i++) {
    if (p[i] === 0) { if (q[i] < 0) return false; }
    else { const t = q[i] / p[i]; if (p[i] < 0) { if (t > t1) return false; if (t > t0) t0 = t; } else { if (t < t0) return false; if (t < t1) t1 = t; } }
  }
  return true;
}

/**
 * World: riders {name, x, y, vx, internet, talks}, obstacles {x,y,w,h,db,label}.
 * opts.build: 32 (fixed voice), 33 (adaptive, current app), 34 (proposed fixes).
 */
class World {
  constructor(riders, obstacles, opts = {}) {
    this.radio = Object.assign({}, RADIO, opts.radio || {});
    this.build = opts.build || 33;
    this.allTalk = !!opts.allTalk; // stress test: everyone talks at once
    this.pauses = opts.pauses !== false; // short pauses inside sentences, like real speech
    this.rng = rngFrom(opts.seed || 7);
    this.now = 0;
    this.obstacles = obstacles.map(o => Object.assign({}, o));
    this.events = [];
    this.route = opts.route ? Route(opts.route) : null;
    this.riders = riders.map((r, i) => ({
      s: r.s || 0, v: r.v || 0, vVar: r.vVar != null ? r.vVar : 0.15, vPhase: i * 1.7,
      netPeriod: r.netPeriod || 0, netOn: r.netOn != null ? r.netOn : 1, netAlways: !!r.internet,
      i, name: r.name, x: r.x, y: r.y, vx: r.vx || 0, vy: r.vy || 0, internet: !!r.internet, talks: r.talks !== false,
      talkOffset: r.talkOffset != null ? r.talkOffset : i * 1300,
      router: new Router(i, 128, (opts.build || 33) >= 34 ? 1000 : 0), policy: new LevelPolicy((opts.build || 33) >= 34 ? 3 : 2), level: 0, levelChanges: 0, levelTime: [0, 0, 0, 0],
      seq: 0, bundle: [], bundleFirst: 0, inFlight: new Map(), backlog: new Backlog(), slowSkips: 0, relaySkips: 0, payloadId: 0, lastSkip: 0, skipped: 0,
      rttWin: [], congested: false, health: new Health(), presenceSeq: 0, reach: new Map(),
      jit: new Map(), // origin -> Jitter
      stats: new Map(), // origin -> {heard, gaps, delaySum, delayMax, viaNet, hopsSum}
      spoken: 0, capturedAt: new Map(),
    }));
    const n = this.riders.length;
    // Directed links a->b: queue, service, connection state
    this.links = [];
    for (let a = 0; a < n; a++) for (let b = 0; b < n; b++) if (a !== b) {
      this.links.push({ a, b, q: [], serviceLeft: 0, stalledUntil: 0, arriving: [], maxWait: 0, waitNow: 0 });
    }
    this.pairs = new Map(); // "a-b" (a<b) -> connection
    for (let a = 0; a < n; a++) for (let b = a + 1; b < n; b++) {
      this.pairs.set(a + '-' + b, { a, b, state: 'DOWN', until: 0, lastOkMs: 0, attempts: 0, retryAt: 0, sig: new Map(), drops: 0, downAt: -1, recoveries: [], lags: [], availSince: -1, margin: 0, mode: 'bt', everUp: false, rtt: [0, 0], pongAt: [0, 0] });
    }
    this.net = []; // internet packets in flight
  }

  pair(a, b) { return this.pairs.get(Math.min(a, b) + '-' + Math.max(a, b)); }
  link(a, b) { return this.links[a * (this.riders.length - 1) + (b < a ? b : b - 1)]; }
  log(msg) { this.events.push({ t: this.now, msg }); if (this.events.length > 400) this.events.shift(); }

  margin(a, b) {
    const A = this.riders[a], B = this.riders[b], R = this.radio;
    const d = Math.max(1, Math.hypot(A.x - B.x, A.y - B.y));
    let loss = 40 + 10 * R.pathExp * Math.log10(d) + R.bodyDb;
    for (const o of this.obstacles) {
      if (o.insideOk && inRect(A, o) && inRect(B, o)) continue; // both inside a tunnel: it carries the signal
      if (segHits(A.x, A.y, B.x, B.y, o)) loss += o.db;
    }
    return R.budgetDb - loss;
  }
  modeFor(m) { const R = this.radio; return m > R.wifiAboveDb ? 'wifi' : m > R.btBelowDb ? 'medium' : 'bt'; }
  connected(a, b) { const p = this.pair(a, b); return p && p.state === 'UP'; }
  neighbours(a) { const out = []; for (let b = 0; b < this.riders.length; b++) if (b !== a && this.connected(a, b)) out.push(b); return out; }

  // ---- Connection lifecycle (Nearby + ReconnectPolicy) ----
  stepConnections() {
    const R = this.radio;
    for (const p of this.pairs.values()) {
      const m = this.margin(p.a, p.b); p.margin = m; p.mode = this.modeFor(m);
      const alive = m > R.dropBelowDb;
      if (p.state === 'UP') {
        if (alive) p.lastOkMs = this.now;
        else if (this.now - p.lastOkMs > R.disconnectAfterMs) {
          p.state = 'DOWN'; p.drops++; p.downAt = this.now; p.attempts = 0;
          p.retryAt = this.now + this.retryDelay(p);
          for (const l of [this.link(p.a, p.b), this.link(p.b, p.a)]) { l.q.length = 0; l.serviceLeft = 0; }
          this.riders[p.a].backlog.forget(p.b); this.riders[p.b].backlog.forget(p.a);
          this.log(`${this.riders[p.a].name} and ${this.riders[p.b].name} lost their link (${m.toFixed(0)} dB). Reconnecting…`);
        }
      } else if (p.state === 'DOWN') {
        if (alive && p.availSince < 0) p.availSince = this.now; else if (!alive) p.availSince = -1;
        if (m > R.discoverAboveDb && this.now >= p.retryAt) {
          p.state = 'CONNECTING';
          p.until = this.now + R.connectMinMs + this.rng() * (R.connectMaxMs - R.connectMinMs);
        }
      } else if (p.state === 'CONNECTING') {
        if (alive && p.availSince < 0) p.availSince = this.now;
        if (!alive) { p.state = 'DOWN'; p.attempts++; p.retryAt = this.now + this.retryDelay(p); }
        else if (this.now >= p.until) {
          p.state = 'UP'; p.lastOkMs = this.now; p.everUp = true;
          p.pongAt = [this.now, this.now];
          if (p.downAt >= 0) { p.recoveries.push((this.now - p.downAt) / 1000); p.downAt = -1; }
          if (p.availSince >= 0) { p.lags.push((this.now - p.availSince) / 1000); }
          p.availSince = -1;
          this.log(`${this.riders[p.a].name} and ${this.riders[p.b].name} connected (${MODES[p.mode].label}, ${m.toFixed(0)} dB)`);
        }
      }
    }
  }
  /** Which riders could reach each other right now if the app were perfect (radio or both on data). */
  physicalReach() {
    const n = this.riders.length, R = this.radio, comp = new Array(n).fill(-1);
    let c = 0;
    for (let i = 0; i < n; i++) if (comp[i] < 0) {
      const st = [i]; comp[i] = c;
      while (st.length) { const a = st.pop(); for (let b = 0; b < n; b++) if (comp[b] < 0 && this.pair(a, b).margin > R.dropBelowDb) { comp[b] = c; st.push(b); } }
      c++;
    }
    const net = this.riders.filter(r => r.internet).map(r => comp[r.i]);
    return (a, b) => comp[a] === comp[b] || (net.includes(comp[a]) && net.includes(comp[b]));
  }
  retryDelay(p) { // ReconnectPolicy.delayMs for the phone that asks first
    return Math.min(1000 + p.attempts * 500, 4000) + this.rng() * 400;
  }

  // ---- Sending ----
  // In-flight count, as in MeshDiscoveryManager: one id per payload, removed when ANY target reports it done.
  backlogFull(r) {
    for (const [id, t] of r.inFlight) if (this.now - t > IN_FLIGHT_EXPIRY) r.inFlight.delete(id);
    return r.inFlight.size >= MAX_IN_FLIGHT;
  }
  enqueue(from, to, pkt) {
    const l = this.link(from, to);
    l.q.push(Object.assign({ enq: this.now }, pkt));
  }
  sendVoice(r, firstSeq, frames) {
    const bytes = PACKET_OVERHEAD + frames.length * (1 + LEVELS[r.level].bitrate / 400);
    const pkt = { kind: 'audio', origin: r.i, seq: firstSeq, frames: frames.length, ttl: DEFAULT_TTL, bytes, cap: frames.slice(), afterPause: !!r.afterPause };
    const nbs = this.neighbours(r.i);
    if (nbs.length) {
      if (this.build >= 34) {
        // Build 34: each rider has their own room; a slow rider is skipped, the others still get voice.
        const room = r.backlog.withRoom(this.now, nbs);
        if (room.length < nbs.length) { r.lastSkip = this.now; if (room.length) r.slowSkips++; else r.skipped++; }
        const id = ++r.payloadId; pkt.id = id; r.backlog.sent(this.now, id, room);
        for (const b of room) this.enqueue(r.i, b, pkt);
      } else if (this.backlogFull(r)) {
        r.skipped++; r.lastSkip = this.now;
      } else {
        const id = ++r.payloadId; r.inFlight.set(id, this.now); pkt.id = id;
        for (const b of nbs) this.enqueue(r.i, b, pkt);
      }
    }
    if (r.internet) this.sendNet(r.i, pkt);
  }
  sendNet(from, pkt) {
    const R = this.radio;
    for (const o of this.riders) {
      if (o.i === from || !o.internet) continue;
      if (this.rng() < R.internetLoss) continue;
      this.net.push({ at: this.now + R.internetOneWayMs + this.rng() * R.internetJitterMs, to: o.i, pkt });
    }
  }
  flush(r) {
    if (!r.bundle.length) return;
    this.sendVoice(r, r.bundleFirst, r.bundle);
    r.bundle = [];
  }

  // ---- Receiving ----
  receive(to, from, pkt) { // from = rider index, or -1 for internet
    const r = this.riders[to];
    if (pkt.kind === 'ping') { this.enqueue(to, from, { kind: 'pong', sentAt: pkt.sentAt, bytes: 9 }); return; }
    if (pkt.kind === 'pong') {
      const rtt = this.now - pkt.sentAt;
      r.rttWin.push(rtt); if (r.rttWin.length > 10) r.rttWin.shift();
      r.health.onRtt(rtt, this.now);
      if (!r.congested && rtt > CONGESTED_RTT) r.congested = true; else if (r.congested && rtt < RECOVERED_RTT) r.congested = false;
      const p = this.pair(to, from); const k = to < from ? 0 : 1; p.rtt[k] = rtt; p.pongAt[k] = this.now;
      return;
    }
    const type = pkt.kind === 'audio' ? 4 : 5;
    const d = r.router.accept(type, pkt.origin, pkt.seq, pkt.ttl, this.now);
    if (!d) return;
    if (d.forward && from >= 0) {
      const fwd = Object.assign({}, pkt, { ttl: pkt.ttl - 1, id: undefined });
      let others = this.neighbours(to).filter(b => b !== from);
      if (this.build >= 34 && pkt.kind === 'audio') {
        const room = r.backlog.withRoom(this.now, others, MAX_IN_FLIGHT * 2);
        if (room.length < others.length) r.relaySkips++;
        others = room; fwd.id = ++r.payloadId; r.backlog.sent(this.now, fwd.id, others);
      }
      for (const b of others) this.enqueue(to, b, fwd);
      if (r.internet) this.sendNet(to, fwd);
    }
    const hops = DEFAULT_TTL - pkt.ttl + 1;
    if (pkt.kind === 'presence') { r.reach.set(pkt.origin, { hops: from < 0 ? 0 : hops, at: this.now }); return; }
    let j = r.jit.get(pkt.origin); if (!j) { j = new Jitter(this.build >= 34, this.build >= 35); r.jit.set(pkt.origin, j); }
    j.fit(pkt.frames);
    j.arrived(pkt.seq, this.now, pkt.frames);
    if (this.build >= 34 && pkt.afterPause) j.markResume(pkt.seq);
    for (let i = 0; i < pkt.frames; i++) j.put((pkt.seq + i) & 0xFFFF, { cap: pkt.cap[i], net: from < 0, hops });
  }

  // ---- One millisecond ----
  step() {
    const now = this.now, n = this.riders.length;
    if (now % 100 === 0) {
      for (const r of this.riders) {
        if (this.route && r.v) {
          // Follow the road, speed drifting +-vVar over about a minute (traffic, bends).
          const v = r.v * (1 + r.vVar * Math.sin(now / 9000 + r.vPhase) * Math.sin(now / 23000 + r.vPhase * 2));
          r.s = Math.min(this.route.length, r.s + v * 0.1);
          const p = this.route.at(r.s); r.x = p[0]; r.y = p[1];
        } else { r.x += r.vx * 0.1; r.y += r.vy * 0.1; }
        if (r.netPeriod) r.internet = r.netAlways && ((now / 1000 + r.i * 7) % r.netPeriod) < r.netPeriod * r.netOn;
      }
      for (const o of this.obstacles) if (o.vx) {
        o.x += o.vx * 0.1;
        if (o.wrap) { if (o.x > o.wrap[1]) o.x = o.wrap[0]; if (o.x < o.wrap[0]) o.x = o.wrap[1]; }
        if (o.r) o.cx = o.x;
      }
      this.stepConnections();
      this.physReach = this.physicalReach();
    }
    // Radio: each directed link sends one payload at a time
    for (const l of this.links) {
      const p = this.pair(l.a, l.b);
      if (p.state !== 'UP') { l.arriving.length = 0; continue; }
      if (now % 100 === 0) {
        const m = p.margin;
        const pStall = m < 8 ? Math.min(0.5, (8 - m) / 30) / 10 : 0; // per 100 ms
        if (now >= l.stalledUntil && this.rng() < pStall) l.stalledUntil = now + 300 + this.rng() * (m < 0 ? 2500 : 1200);
      }
      l.waitNow = l.q.length ? now - l.q[0].enq : 0;
      if (l.waitNow > l.maxWait) l.maxWait = l.waitNow;
      if (now >= l.stalledUntil && l.q.length) {
        const mode = MODES[p.mode];
        if (l.serviceLeft <= 0) l.serviceLeft = 1000 / mode.pps + l.q[0].bytes * 1000 / mode.bps;
        l.serviceLeft -= 1;
        if (l.serviceLeft <= 0) {
          const pkt = l.q.shift();
          l.arriving.push({ at: now + 15, pkt });
          if (pkt.id !== undefined) {
            if (this.build >= 34) this.riders[l.a].backlog.finished(pkt.id, l.b);
            else this.riders[l.a].inFlight.delete(pkt.id); // Build 33: first finished report clears it
          }
        }
      }
      for (let k = l.arriving.length - 1; k >= 0; k--) if (l.arriving[k].at <= now) {
        const { pkt } = l.arriving.splice(k, 1)[0];
        this.riders[l.b].health.rx(now);
        this.receive(l.b, l.a, pkt);
      }
    }
    for (let k = this.net.length - 1; k >= 0; k--) if (this.net[k].at <= now) {
      const e = this.net.splice(k, 1)[0]; this.receive(e.to, -1, e.pkt);
    }

    for (const r of this.riders) {
      // Mic and speaker, every 20 ms
      if (now % FRAME === 0) {
        r.levelTime[r.level] += FRAME;
        const talking = this.isTalking(r, now) && now >= 5000; // first talk after the first connect
        // Build 34 numbers every 20 ms frame, talking or not, so the number is a clock.
        let s = -1;
        if (talking || this.build >= 34) { s = r.seq; r.seq = (r.seq + 1) & 0xFFFF; }
        if (talking) {
          if (r.bundle.length && s !== ((r.bundleFirst + r.bundle.length) & 0xFFFF)) this.flush(r);
          if (!r.bundle.length) { r.bundleFirst = s; r.afterPause = r.lastSent == null || s !== ((r.lastSent + 1) & 0xFFFF); }
          r.lastSent = s;
          r.bundle.push(now); r.spoken++;
          if (this.physReach) for (const o of this.riders) if (o !== r && this.physReach(r.i, o.i)) { r.reachSpoken = r.reachSpoken || new Map(); r.reachSpoken.set(o.i, (r.reachSpoken.get(o.i) || 0) + 1); r.reachCap = r.reachCap || new Set(); r.reachCap.add(now * 8 + o.i); }
          if (r.bundle.length >= LEVELS[r.level].fpp) this.flush(r);
        } else this.flush(r);
        for (const [origin, j] of r.jit) {
          let st = r.stats.get(origin); if (!st) { st = { heard: 0, onTime: 0, gaps: 0, delaySum: 0, delayMax: 0, viaNet: 0, hopsLast: 0 }; r.stats.set(origin, st); }
          const before = j.concealed + j.filled;
          const d = j.take();
          if (d && d !== 'miss') {
            st.heard++; const del = now - d.cap + 10; if (del <= 800) { st.onTime++; if (this.trackFrames) this.onTimeSet.add(d.cap * 8 + r.i); const sp = this.riders[origin]; if (sp.reachCap && sp.reachCap.has(d.cap * 8 + r.i)) st.onTimeReach = (st.onTimeReach || 0) + 1; } st.delaySum += del; if (del > st.delayMax) st.delayMax = del;
            if (d.net) st.viaNet++; st.hopsLast = d.net ? 0 : d.hops;
          }
          const speakerTalking = now >= 5300 && this.isTalking(this.riders[origin], now - 300);
          if (j.concealed + j.filled > before && speakerTalking) st.gaps++;
        }
      }
      // Ping every 2 s, presence every 3 s, health and voice level every 1 s
      const nbs = this.neighbours(r.i);
      if (now % PING_EVERY === r.i * 37 % PING_EVERY) for (const b of nbs) this.enqueue(r.i, b, { kind: 'ping', sentAt: now, bytes: 9 });
      if (now % PRESENCE_EVERY === (r.i * 211) % PRESENCE_EVERY) {
        const pkt = { kind: 'presence', origin: r.i, seq: r.presenceSeq, ttl: DEFAULT_TTL, bytes: 40, frames: 0 };
        r.presenceSeq = (r.presenceSeq + 1) & 0xFFFF;
        for (const b of nbs) this.enqueue(r.i, b, pkt);
        if (r.internet) this.sendNet(r.i, pkt);
      }
      if (now % 1000 === 0) {
        r.health.setUp(nbs.length > 0, now); r.offline = r.health.evaluate(now);
        if (this.build >= 33) {
          let low = nbs.some(b => this.pair(r.i, b).mode === 'bt');
          let avg = r.rttWin.length ? r.rttWin.reduce((a, b) => a + b, 0) / r.rttWin.length : -1;
          let cong = r.congested;
          if (this.build >= 99 && nbs.length > 1) { // tried in the lab, made on-time voice worse: kept off
            // Build 34: follow the typical rider, not the slowest (slow ones are skipped on their own).
            const rtts = nbs.map(b => { const p = this.pair(r.i, b); return p.rtt[r.i < b ? 0 : 1]; }).sort((x, y) => x - y);
            avg = rtts[Math.floor((rtts.length - 1) / 2)];
            low = nbs.filter(b => this.pair(r.i, b).mode === 'bt').length * 2 > nbs.length;
            cong = false;
          }
          const lvl = r.policy.update(now, nbs.length > 0, cong ? 1e9 : avg, low, r.lastSkip);
          if (lvl !== r.level) { r.level = lvl; r.levelChanges++; this.log(`${r.name}: voice ${LEVELS[lvl].name}`); }
        }
      }
    }
    this.now++;
  }

  /** Riders take turns: 4 s of talk each, one after another. With allTalk, everyone talks 4 s in every 5. */
  isTalking(r, t) {
    if (!r.talks || t < 0) return false;
    const pause = this.pauses && (t % 1200) >= 950; // short breaths inside a sentence
    if (this.allTalk) return ((t + r.talkOffset) % 5000) < 4000 && !pause;
    const talkers = this.riders.filter(x => x.talks);
    const turn = Math.floor(t / 5000) % talkers.length;
    return talkers[turn] === r && (t % 5000) < 4000 && !pause;
  }

  run(ms) { const end = this.now + ms; while (this.now < end) this.step(); }

  /** Is rider b's direct signal weak as seen from a (MeshDiscoveryManager.isWeakDirect)? */
  weakDirect(a, b) {
    const p = this.pair(a, b); if (!p || p.state !== 'UP') return false;
    const k = a < b ? 0 : 1;
    return p.rtt[k] > WEAK_RIDER_RTT || this.now - p.pongAt[k] > WEAK_RIDER_SILENT;
  }

  reachable(a) {
    const r = this.riders[a], out = [];
    for (const [o, e] of r.reach) if (this.now - e.at < PRESENCE_EXPIRY) out.push({ i: o, hops: e.hops, weak: e.hops === 1 && this.weakDirect(a, o) });
    return out.sort((x, y) => x.hops - y.hops);
  }

  /** Summary per listener and speaker. */
  report() {
    const rows = [];
    for (const r of this.riders) for (const s of this.riders) {
      if (r === s || !s.talks || !s.spoken) continue;
      const st = r.stats.get(s.i) || { heard: 0, gaps: 0, delaySum: 0, delayMax: 0, viaNet: 0 };
      const rs = s.reachSpoken ? (s.reachSpoken.get(r.i) || 0) : 0;
      rows.push({ listener: r.name, speaker: s.name, heardPct: 100 * st.heard / s.spoken, onTimePct: 100 * (st.onTime || 0) / s.spoken,
        reachPct: 100 * rs / s.spoken, onTimeReachPct: rs ? 100 * (st.onTimeReach || 0) / rs : null, gaps: st.gaps,
        delay: st.heard ? st.delaySum / st.heard : 0, delayMax: st.delayMax, viaNetPct: st.heard ? 100 * st.viaNet / st.heard : 0 });
    }
    return rows;
  }

  /** Problems the run uncovered, in plain words. */
  findings() {
    const f = [];
    for (const l of this.links) if (l.maxWait > (this.build >= 34 ? 3000 : 1500)) {
      const A = this.riders[l.a].name, B = this.riders[l.b].name;
      f.push(this.build >= 34
        ? { key: 'queue', sev: 1, text: `The link from ${A} to ${B} stalled for up to ${(l.maxWait / 1000).toFixed(1)} s (weak signal). Old voice from it is dropped, not played late; other riders relay meanwhile.` }
        : { key: 'queue', sev: 2, text: `Voice from ${A} to ${B} queued up to ${(l.maxWait / 1000).toFixed(1)} s on their link. The backlog guard counts a packet as sent once the fastest rider has it, so a slow rider's queue can grow while the others are fine.` });
    }
    for (const p of this.pairs.values()) {
      const slow = p.recoveries.filter(x => x > 10);
      if (slow.length) f.push({ key: 'reconnect', sev: 1, text: `${this.riders[p.a].name}–${this.riders[p.b].name}: reconnect took ${slow.map(x => x.toFixed(0) + ' s').join(', ')} after the signal came back.` });
    }
    for (const r of this.riders) if (r.levelChanges >= 8) f.push({ key: 'flap', sev: 1, text: `${r.name}'s voice level changed ${r.levelChanges} times; listeners hear quality jump up and down.` });
    const lvlRiders = this.riders.filter(r => r.levelTime[2] > 5000);
    for (const r of lvlRiders) {
      const nbs = this.neighbours(r.i);
      if (nbs.length >= 2 && nbs.some(b => this.pair(r.i, b).margin > 15)) f.push({ key: 'shared', sev: 1, text: `${r.name} went to light voice for everyone because one rider's link is weak. This is on purpose: the lab showed lighter voice keeps more voice on time for the whole group.` });
    }
    for (const row of this.report()) {
      if (row.onTimePct < 70) f.push({ key: 'lost', sev: 2, text: `${row.listener} heard only ${row.onTimePct.toFixed(0)} % of ${row.speaker} on time.` });
      if (row.delayMax > 3000) f.push({ key: 'late', sev: 2, text: `${row.listener} heard part of ${row.speaker} ${(row.delayMax / 1000).toFixed(1)} s late: old voice played as if new.` });
    }
    return f;
  }
}

const api = { Route, World, LEVELS, MODES, RADIO, Jitter, Router, LevelPolicy };
if (typeof module !== 'undefined') module.exports = api; else root.RylaideSim = api;
})(this);
