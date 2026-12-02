const S = require('./core.js'); const { SCENARIOS } = require('./scenarios.js');
const id = process.argv[2], b = +(process.argv[3] || 34);
const sc = SCENARIOS.find(s => s.id === id);
const buckets = {}; let lostCount = 0, total = 0;
for (let seed = 1; seed <= 3; seed++) {
  const w = new S.World(sc.riders, sc.obs, { build: b, seed: seed * 101, route: sc.route, allTalk: sc.allTalk, radio: sc.radio || {} });
  w.trackFrames = true; w.onTimeSet = new Set();
  const spoken = [];
  // widest path over UP links: bottleneck margin
  const widest = (a, z) => { const n = w.riders.length, best = Array(n).fill(-1e9); best[a] = 1e9; const done = Array(n).fill(false);
    for (let k = 0; k < n; k++) { let u = -1; for (let i = 0; i < n; i++) if (!done[i] && (u < 0 || best[i] > best[u])) u = i; if (u < 0 || best[u] <= -1e9) break; done[u] = true;
      for (const v of w.neighbours(u)) { const m = Math.min(best[u], w.pair(u, v).margin); if (m > best[v]) best[v] = m; } }
    return best[z]; };
  while (w.now < 240000) {
    w.run(20); const t = w.now - 20;
    for (const r of w.riders) if (w.isTalking(r, t) && t >= 5000) for (const o of w.riders) if (o !== r && w.physReach(r.i, o.i)) {
      const wm = widest(r.i, o.i); spoken.push([t, r.i, o.i, wm, w.pair(r.i, o.i).state === 'UP', w.riders[r.i].level]); }
  }
  for (const [t, s, l, wm, direct, lvl] of spoken) {
    total++;
    if (w.onTimeSet.has(t * 8 + l)) continue;
    lostCount++;
    const k = wm <= -1e8 ? 'no app path' : wm < 0 ? 'best path < 0 dB (edge, stalls)' : wm < 5 ? 'best path 0-5 dB (BT, stalls)' : wm < 8 ? 'best path 5-8 dB (some stalls)' : 'best path > 8 dB (no stalls!)';
    buckets[k] = (buckets[k] || 0) + 1;
  }
}
console.log(id, 'lost', (100 * lostCount / total).toFixed(1) + '% of in-reach speech');
for (const [k, v] of Object.entries(buckets).sort((a, b) => b[1] - a[1])) console.log('   ', (100 * v / total).toFixed(1).padStart(5) + '%', k);
