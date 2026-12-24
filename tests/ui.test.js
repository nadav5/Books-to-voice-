// UI tests against a fake Android bridge. Run: node tests/ui.test.js
const {chromium} = require('playwright');
const JSZip = require('../jszip.min.js');
const http = require('http'), fs = require('fs'), path = require('path');
const root = path.join(__dirname, '..');

async function epub(){
  const z = new JSZip();
  z.file('META-INF/container.xml', '<container><rootfiles><rootfile full-path="c.opf"/></rootfiles></container>');
  const ch = [1,2,3,4];
  z.file('c.opf', `<package xmlns="http://www.idpf.org/2007/opf"><metadata><title>ספר בדיקה</title></metadata><manifest>${ch.map(n=>`<item id="c${n}" href="c${n}.html" media-type="application/xhtml+xml"/>`).join('')}</manifest><spine>${ch.map(n=>`<itemref idref="c${n}"/>`).join('')}</spine></package>`);
  for (const n of ch) z.file(`c${n}.html`, `<html><body><h1>פרק ${n}</h1>${Array.from({length:60},(_,i)=>`<p>זה משפט מספר ${i} בפרק ${n} של ספר הבדיקה, והוא ארוך מספיק כדי לעמוד לבדו בקטע הקראה אחד ולא להתאחד עם השכן שלו.</p>`).join('')}</body></html>`);
  return z.generateAsync({type:'nodebuffer'});
}

// The fake bridge keeps the "native database" in sessionStorage-like globals the test can poke.
const BRIDGE = `
window.__db = {}; window.__books = {}; window.__calls = []; window.__clock = 1000;
window.NativeBridge = {
  hasBook: id => id in __books, saveBook: (id, j) => { __books[id] = JSON.parse(j); }, deleteBook: id => { delete __books[id]; delete __db[id]; },
  getPos: id => __db[id] ? __db[id].c + ',' + __db[id].i : '',
  info: id => { const p = __db[id]; if (!p) return ''; const ch = __books[id].chapters; let n=0, r=0;
    ch.forEach((c,ci) => c.chunks.forEach((s,i) => { n+=s.length; if (ci>p.c || (ci===p.c && i>=p.i)) r+=s.length; }));
    return JSON.stringify({c:p.c,i:p.i,t:p.t,r,n}); },
  savePos: (id,c,i) => { __calls.push(['savePos',c,i]); __db[id] = {c,i,t:++__clock}; },
  play: (id,c,i) => { __calls.push(['play',c,i]); __db[id] = {c,i,t:++__clock}; },
  pause(){ __calls.push(['pause']); }, keepScreen(){}, voices: () => '[]', setSleep(){}, test(){}
};`;

let failed = 0;
const check = (name, got, want) => {
  const ok = JSON.stringify(got) === JSON.stringify(want);
  if (!ok) failed++;
  console.log((ok ? 'PASS ' : 'FAIL ') + name + (ok ? '' : `  got ${JSON.stringify(got)} want ${JSON.stringify(want)}`));
};

(async () => {
  const srv = http.createServer((q, r) => {
    const f = path.join(root, q.url === '/' ? 'index.html' : q.url.slice(1));
    if (!fs.existsSync(f)) { r.statusCode = 404; return r.end(); }
    if (f.endsWith('.html')) r.setHeader('content-type', 'text/html; charset=utf-8');
    if (f.endsWith('.js')) r.setHeader('content-type', 'text/javascript');
    fs.createReadStream(f).pipe(r);
  }).listen(0);
  const browser = await chromium.launch();
  const page = await browser.newPage({viewport:{width:390, height:780}, hasTouch:true});
  const errors = []; page.on('pageerror', e => errors.push(e.message));
  await page.route(/fonts\./, r => r.abort());
  await page.addInitScript(BRIDGE);
  await page.goto('http://localhost:' + srv.address().port + '/');
  await page.setInputFiles('#file', {name:'t.epub', mimeType:'application/epub+zip', buffer: await epub()});
  await page.waitForSelector('#player:not([hidden])');
  const id = await page.evaluate(() => Object.keys(__books)[0]);
  const db = () => page.evaluate(id => __db[id] ? [__db[id].c, __db[id].i] : null, id);
  // the car keeps reading while the app is in the background: only the database moves
  const car = (c, i) => page.evaluate(([id,c,i]) => { __db[id] = {c,i,t:++__clock}; }, [id,c,i]);
  const back = () => page.evaluate(() => window.__resume && window.__resume());
  const highlighted = () => page.evaluate(() => +document.querySelector('.c.now').dataset.i);

  await page.click('.c[data-i="5"]'); await page.click('#play');
  await page.evaluate(() => __calls.length = 0);

  await car(2, 30);
  await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
  check('closing a stale screen keeps the newer position', await db(), [2,30]);
  await page.click('#backBtn');
  check('going back from a stale screen keeps the newer position', await db(), [2,30]);

  await page.click('#shelf .open'); await page.waitForSelector('#player:not([hidden])');
  await car(3, 12); await back();
  check('returning to the app shows where the car got to', [await highlighted(), await page.textContent('#chTitle')], [12, 'פרק 4']);
  await car(3, 20); await page.evaluate(() => __calls.length = 0); await page.click('#play');
  check('play continues from the newest position', await page.evaluate(() => __calls.find(c => c[0]==='play')), ['play',3,20]);
  await page.click('#play');

  // whole-book scrubber
  await page.click('.c[data-i="3"]'); await page.click('#play');
  const drag = v => page.evaluate(v => { const s = document.getElementById('bookSeek'); if (!s) return false; s.value = Math.round(s.max * v); s.dispatchEvent(new Event('input', {bubbles:true})); return true; }, v);
  const drop = () => page.evaluate(() => { const s = document.getElementById('bookSeek'); s && s.dispatchEvent(new Event('change', {bubbles:true})); });
  check('there is a whole-book scrubber', await drag(0.6), true);
  const before = await db();
  const held = await page.inputValue('#bookSeek');
  await page.evaluate(id => window.__nat({t:'pos', book:id, chap:3, idx:3, playing:false}), id);
  check('playback updates do not move the thumb while dragging', await page.inputValue('#bookSeek'), held);
  check('dragging shows the target chapter',
    /פרק 3/.test(await page.evaluate(() => document.getElementById('scrubTip')?.textContent || '')), true);
  check('nothing is saved while still dragging', await db(), before);
  await drop();
  check('releasing the scrubber jumps there and saves', (await db())?.[0], 2);
  const undo = await page.$('#undoJump:not([hidden])');
  check('a jump can be undone', !!undo, true);
  if (undo) { await undo.click(); check('undo returns to the previous place', await db(), before); }

  await page.screenshot({path: process.env.SHOT || '/dev/null', type: 'png'});
  check('no page errors', errors, []);
  await browser.close(); srv.close();
  process.exit(failed ? 1 : 0);
})().catch(e => { console.error(e); process.exit(1); });
