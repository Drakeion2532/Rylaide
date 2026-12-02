# Rylaide Link Lab

A simulator for testing the offline link without phones. `core.js` is a port of the
app's own rules (voice level, packing, per-rider backlog, relay router, jitter buffer,
pings, presence, reconnect). Only the radio is made up, and its numbers are in `RADIO`.

- `page.html` is the interactive page. To open it locally, run
  `python3 -c "open('lab.html','w').write(open('page.html').read().replace('/*CORE*/', open('core.js').read()))"`
  and open `lab.html` in a browser.
- `node matrix.js` runs every scenario in `scenarios.js` (open road, city trucks, convoys,
  ghat switchbacks, road round a mountain, tunnel, leader and sweep with patchy data, valley,
  everyone talking, phones in pockets) several times for Builds 33, 34 and 35.
  Options: `builds=34,35 seeds=5 dur=240 only=ghat-switch radio={"budgetDb":104}`.
- `node diag2.js ghat-switch 35` shows whether lost voice had a good path the app missed
  (an app problem) or only weak paths (the radio's limit).
- Columns: `reach` = % of speech when a path physically existed; `inReach` = % of that heard
  within 0.8 s; `lag` = seconds to reconnect after the signal came back.

When the app's rules change, change `core.js` to match, so the lab keeps testing what
the phones actually do. Confirm anything important on real phones.
