// Run: node run.js   (compares Build 32, 33 and 34 on the standard scenarios)
const S = require('./core.js');
const sc = {
  'Pair, open road 60 m': { riders: [{name:'Asha',x:0,y:0},{name:'Ravi',x:60,y:0}], obs: [] },
  'Pair, 180 m (Bluetooth)': { riders: [{name:'Asha',x:0,y:0},{name:'Ravi',x:180,y:0}], obs: [] },
  'Pair, truck between, 80 m': { riders: [{name:'Asha',x:0,y:0},{name:'Ravi',x:80,y:0}], obs: [{x:35,y:-5,w:10,h:10,db:12,label:'truck'}] },
  'Pair drifting apart 2 m/s': { riders: [{name:'Asha',x:0,y:0},{name:'Ravi',x:60,y:0,vx:2}], obs: [] },
  'Line of 4, ends 300 m apart': { riders: [{name:'Asha',x:0,y:0},{name:'Ravi',x:100,y:0},{name:'Meera',x:200,y:0},{name:'Kabir',x:300,y:0}], obs: [] },
  'Group of 3, one far behind a building': { riders: [{name:'Asha',x:0,y:0},{name:'Ravi',x:30,y:0},{name:'Meera',x:150,y:60}], obs:[{x:60,y:10,w:40,h:40,db:25,label:'building'}] },
};
for (const [name, s] of Object.entries(sc)) {
  console.log('\n## ' + name);
  for (const build of [32, 33, 34]) {
    const w = new S.World(s.riders, s.obs, { build, seed: 11 });
    w.run(90000);
    const rows = w.report();
    const line = rows.map(r => `${r.speaker[0]}→${r.listener[0]} ${r.heardPct.toFixed(0)}% gaps ${r.gaps} ${r.delay.toFixed(0)}/${r.delayMax}ms`).join(' | ');
    const skips = w.riders.map(r=>r.skipped).join(',');
    const lv = w.riders.map(r=>r.levelChanges).join(',');
    console.log(`B${build}: ${line}  skips[${skips}] lvlchg[${lv}] drops ${[...w.pairs.values()].map(p=>p.drops).join(',')}`);
    if (build===33) for (const f of w.findings()) console.log('   finding: ' + f.text);
  }
}
