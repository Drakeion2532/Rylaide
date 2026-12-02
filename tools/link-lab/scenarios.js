// The scenario set used for "is it good enough" checks. Each run is several minutes of riding.
const N = ['Asha', 'Ravi', 'Meera', 'Kabir', 'Isha', 'Dev'];
const conv = (n, gap, v, extra = {}) => Array.from({ length: n }, (_, i) => Object.assign({ name: N[i], s: (n - 1 - i) * gap, v }, extra));

// Ghat switchbacks: legs 160 m long, 35 m apart, hillside between legs blocks the signal.
function switchbacks(legs = 6, len = 160, gapY = 35) {
  const pts = [[0, 0]]; const obs = [];
  for (let k = 0; k < legs; k++) {
    const y = k * gapY, x = k % 2 ? 0 : len;
    pts.push([x, y]); pts.push([x, y + gapY]);
    obs.push({ x: 8, y: y + 7, w: len - 16, h: gapY - 14, db: 25, label: 'Hillside' });
  }
  return { route: pts, obs };
}
// Road wrapping round a mountain (radius 130 m) with the mountain in the middle.
function aroundMountain() {
  const pts = []; for (let a = 0; a <= Math.PI * 1.8; a += Math.PI / 36) pts.push([130 * Math.cos(a), 130 * Math.sin(a)]);
  return { route: pts, obs: [{ x: 0, cx: 0, cy: 0, r: 105, db: 40, label: 'Mountain' }] };
}
const straight = (len) => [[0, 0], [len, 0]];

const SCENARIOS = [
  { id: 'open-pair', name: 'Open highway, 2 riders 30 m apart', route: straight(4000), riders: conv(2, 30, 14), obs: [] },
  { id: 'city-trucks', name: 'City, trucks passing between 2 riders', route: straight(4000), riders: conv(2, 45, 9),
    obs: [0, 1, 2].map(k => ({ x: -200 + k * 250, y: -2, w: 12, h: 4, db: 12, vx: 12, wrap: [-300, 3000], label: 'Truck' })) },
  { id: 'convoy4', name: 'Highway convoy of 4, 40 m gaps', route: straight(5000), riders: conv(4, 40, 15), obs: [] },
  { id: 'spread6', name: 'Convoy of 6 spreading out (different speeds)', route: straight(9000),
    riders: conv(6, 30, 0).map((r, i) => Object.assign(r, { v: 13 + i * 0.9 })), obs: [] },
  { id: 'ghat-switch', name: 'Ghat switchbacks, 4 riders 50 m apart', ...switchbacks(), riders: conv(4, 50, 8), obsFrom: 'route' },
  { id: 'ghat-switch-gap', name: 'Ghat switchbacks, 3 riders 120 m apart', ...switchbacks(8), riders: conv(3, 120, 8), obsFrom: 'route' },
  { id: 'ghat-mountain', name: 'Road round a mountain, 3 riders 80 m apart', ...aroundMountain(), riders: conv(3, 80, 7), obsFrom: 'route' },
  { id: 'tunnel', name: 'Tunnel 300 m long, convoy of 3', route: straight(3000), riders: conv(3, 60, 12),
    obs: [{ x: 600, y: -40, w: 300, h: 80, db: 45, insideOk: true, label: 'Tunnel' }] },
  { id: 'leader-sweep', name: 'Leader and sweep 280 m apart, patchy mobile data', route: straight(6000),
    riders: [{ name: 'Asha', s: 280, v: 13, internet: true, netPeriod: 60, netOn: 0.6 }, { name: 'Ravi', s: 0, v: 13, internet: true, netPeriod: 45, netOn: 0.6 }], obs: [] },
  { id: 'valley', name: 'Across a valley, 450 m, no mobile data', route: null,
    riders: [{ name: 'Asha', x: 0, y: 0 }, { name: 'Ravi', x: 450, y: 0 }], obs: [] },
  { id: 'all-talk', name: 'Convoy of 5, everyone talking at once', route: straight(5000), riders: conv(5, 35, 14), obs: [], allTalk: true },
  { id: 'pocket', name: 'Phones in pockets (10 dB), convoy of 4', route: straight(5000), riders: conv(4, 60, 14), obs: [], radio: { bodyDb: 10 } },
];

module.exports = { SCENARIOS };
