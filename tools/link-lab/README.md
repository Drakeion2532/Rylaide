# Rylaide Link Lab

A simulator for testing the offline link without phones. `core.js` is a port of the
app's own rules (voice level, packing, per-rider backlog, relay router, jitter buffer,
pings, presence, reconnect). Only the radio is made up, and its numbers are in `RADIO`.

- `page.html` is the interactive page. To open it locally, run
  `python3 -c "open('lab.html','w').write(open('page.html').read().replace('/*CORE*/', open('core.js').read()))"`
  and open `lab.html` in a browser.
- `node run.js` runs the standard scenarios headless and prints a comparison.

When the app's rules change, change `core.js` to match, so the lab keeps testing what
the phones actually do. Confirm anything important on real phones.
