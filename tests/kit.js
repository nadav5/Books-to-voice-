// Shared by the tests: a small server for the app, sample books, and a stand-in for the Android side.
const {chromium} = require('playwright');
const JSZip = require('../jszip.min.js');
const http = require('http'), fs = require('fs'), path = require('path');
const root = path.join(__dirname, '..');
const TYPES = {'.html':'text/html; charset=utf-8', '.js':'text/javascript', '.css':'text/css', '.png':'image/png', '.woff2':'font/woff2', '.webmanifest':'application/manifest+json'};

function serve(extra = {}){
  return new Promise(res => { const s = http.createServer((q, r) => {
    const u = decodeURI(q.url.split('?')[0]); if (extra[u]) return r.end(extra[u]);
    const f = path.join(root, u === '/' ? 'index.html' : u.slice(1));
    if (!f.startsWith(root) || !fs.existsSync(f)){ r.statusCode = 404; return r.end(); }
    if (TYPES[path.extname(f)]) r.setHeader('content-type', TYPES[path.extname(f)]);
    fs.createReadStream(f).pipe(r);
  }).listen(0, () => res({url: 'http://localhost:' + s.address().port + '/', close: () => s.close()})); });
}
async function epub({title = 'ספר בדיקה', chapters = 4, paras = 60, text, drm, broken} = {}){
  const z = new JSZip(), ch = Array.from({length: chapters}, (_, i) => i + 1);
  z.file('mimetype', 'application/epub+zip');
  if (!broken) z.file('META-INF/container.xml', '<container><rootfiles><rootfile full-path="c.opf"/></rootfiles></container>');
  if (drm) z.file('META-INF/rights.xml', '<x/>'), z.file('META-INF/encryption.xml', '<encryption><EncryptedData><EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/><CipherData><CipherReference URI="c1.html"/></CipherData></EncryptedData></encryption>');
  z.file('c.opf', `<package xmlns="http://www.idpf.org/2007/opf"><metadata><title>${title}</title></metadata><manifest>${ch.map(n => `<item id="c${n}" href="c${n}.html" media-type="application/xhtml+xml"/>`).join('')}</manifest><spine>${ch.map(n => `<itemref idref="c${n}"/>`).join('')}</spine></package>`);
  const t = text || ((n, i) => `זה משפט מספר ${i} בפרק ${n} של ספר הבדיקה, והוא ארוך מספיק כדי לעמוד לבדו בקטע הקראה אחד ולא להתאחד עם השכן שלו.`);
  for (const n of ch) z.file(`c${n}.html`, `<html><body><h1>פרק ${n}</h1>${Array.from({length: paras}, (_, i) => `<p>${t(n, i)}</p>`).join('')}</body></html>`);
  return z.generateAsync({type: 'nodebuffer'});
}
/* The fake Android side keeps the "database" in memory, where a test can move it as the car would. */
const BRIDGE = `
window.__db = {}; window.__books = {}; window.__calls = []; window.__clock = 1000; window.__marks = []; window.__in = '';
(() => { const log = n => (...a) => { __calls.push([n, ...a]); }, at = (id, c, i) => { __db[id] = {c, i, t: ++__clock}; };
window.NativeBridge = {
  hasBook: id => id in __books, saveBook: (id, j) => { __books[id] = JSON.parse(j); return true; }, deleteBook: id => { delete __books[id]; delete __db[id]; },
  hasCover: () => true, saveCover: log('saveCover'), takeIncoming: () => { const x = __in; __in = ''; return x; },
  getPos: id => __db[id] ? __db[id].c + ',' + __db[id].i : '',
  info: id => { const p = __db[id]; if (!p) return ''; let n = 0, r = 0;
    __books[id].chapters.forEach((c, ci) => c.chunks.forEach((s, i) => { n += s.length; if (ci > p.c || (ci === p.c && i >= p.i)) r += s.length; }));
    return JSON.stringify({c: p.c, i: p.i, t: p.t, r, n}); },
  savePos: (id, c, i) => { __calls.push(['savePos', c, i]); at(id, c, i); },
  play: (id, c, i) => { __calls.push(['play', c, i]); at(id, c, i); }, playFrom: (id, c, i) => { __calls.push(['playFrom', c, i]); at(id, c, i); },
  pause: log('pause'), skip: (id, c, i, s) => __calls.push(['skip', s]), setRate: log('setRate'), setSleep: log('setSleep'),
  history: () => JSON.stringify([{c: 1, i: 4, t: Date.now(), why: 'sleep'}]), marks: () => JSON.stringify(__marks),
  addMark: (id, c, i, x) => { __marks.push({c, i, x, t: 1}); }, delMark: (id, c, i) => { __marks = __marks.filter(m => m.c !== c || m.i !== i); },
  state: () => window.__state || '', voices: () => '[]', findVoices(){}, setVoice: log('setVoice'), test: log('test'), stopTest: log('stopTest'),
  installVoices: log('installVoices'), ttsSettings(){}, keepScreen: log('keepScreen'), isDark: () => false, bars: (a, b, l) => { __bars = [a, b, l]; },
  getCarBar: () => window.__cb || 'book', setCarBar: v => { __cb = v; }, version: () => '2.0.test'
}; })();`;
/* A browser voice that "reads" at the speed a test asks for: finishes a passage every __ms milliseconds. */
const SYNTH = `
window.__ms = 1e9; window.__spoken = [];
(() => { let cur = null, t = 0;
const fake = {speaking: false, getVoices: () => [{name: 'Microsoft Hila Online (Natural) - Hebrew (Israel)', lang: 'he-IL', voiceURI: 'hila', localService: false}, {name: 'Asaf', lang: 'he-IL', voiceURI: 'asaf', localService: true}],
  addEventListener(){}, cancel(){ clearTimeout(t); const u = cur; cur = null; this.speaking = false; if (u && u.onerror) setTimeout(() => u.onerror({error: 'canceled'})); },
  speak(u){ cur = u; this.speaking = true; __spoken.push(u.text); __last = u; t = setTimeout(() => { if (cur === u){ cur = null; this.speaking = false; u.onend && u.onend({}); } }, __ms); }};
Object.defineProperty(window, 'speechSynthesis', {value: fake});
window.SpeechSynthesisUtterance = function(text){ this.text = text; }; })();`;
let failed = 0;
const check = (name, got, want = true) => {
  const ok = JSON.stringify(got) === JSON.stringify(want); if (!ok) failed++;
  console.log((ok ? 'PASS ' : 'FAIL ') + name + (ok ? '' : `  got ${JSON.stringify(got)} want ${JSON.stringify(want)}`));
};
const open = async (browser, url, init, ctx = {}) => {
  const c = await browser.newContext({viewport: {width: 390, height: 780}, hasTouch: true, isMobile: true, ...ctx}), page = await c.newPage();
  page.errors = []; page.on('pageerror', e => page.errors.push(e.message)); page.setDefaultTimeout(8000);
  if (init) await page.addInitScript(init);
  await page.goto(url); await page.waitForSelector('#home:not(.wait)', {state: 'attached'}); return page;
};
const add = async (page, buffer, name = 't.epub') => page.setInputFiles('#file', {name, mimeType: 'application/epub+zip', buffer});
module.exports = {chromium, JSZip, root, serve, epub, BRIDGE, SYNTH, check, open, add, result: () => failed};
