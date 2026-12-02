// Runs every scenario several times for each build and prints one line per scenario and build.
const S = require('./core.js');
const { SCENARIOS } = require('./scenarios.js');
const args = Object.fromEntries(process.argv.slice(2).map(a => a.split('=')));
const builds = (args.builds || '33,34').split(',').map(Number);
const seeds = +(args.seeds || 5), dur = +(args.dur || 240) * 1000;
const only = args.only ? args.only.split(',') : null;
const radio = args.radio ? JSON.parse(args.radio) : {};
const pad = (x, n) => String(x).padEnd(n);
console.log(pad('scenario', 16), 'bld', ' reach  ontime  inReach minR  delay  worst  drops  lag(s)');
for (const sc of SCENARIOS) {
  if (only && !only.includes(sc.id)) continue;
  for (const b of builds) {
    let on = [], heard = [], d = [], worst = 0, drops = 0, rec = [], reach = [], onR = [];
    for (let seed = 1; seed <= seeds; seed++) {
      const w = new S.World(sc.riders, sc.obs, { build: b, seed: seed * 101, route: sc.route, allTalk: sc.allTalk, radio: Object.assign({}, sc.radio || {}, radio) });
      w.run(dur);
      const rows = w.report();
      on.push(...rows.map(x => x.onTimePct)); heard.push(...rows.map(x => x.heardPct)); d.push(...rows.map(x => x.delay));
      worst = Math.max(worst, ...rows.map(x => x.delayMax));
      for (const p of w.pairs.values()) { drops += p.drops; rec.push(...p.lags); }
      reach.push(...rows.map(x => x.reachPct)); onR.push(...rows.filter(x => x.onTimeReachPct != null).map(x => x.onTimeReachPct));
    }
    const avg = a => a.length ? a.reduce((x, y) => x + y, 0) / a.length : 0;
    console.log(pad(sc.id, 16), b, ' ', avg(reach).toFixed(0).padStart(4), avg(on).toFixed(1).padStart(6), avg(onR).toFixed(1).padStart(7), (onR.length ? Math.min(...onR) : 0).toFixed(0).padStart(5),
      avg(d).toFixed(0).padStart(6), String(worst).padStart(6), String(drops).padStart(6), rec.length ? avg(rec).toFixed(1).padStart(7) : '      -');
  }
}
