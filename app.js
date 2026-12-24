/* The reader's screen. Runs as a web app (speech by the browser) and inside the Android app, where
   window.NativeBridge does the reading, keeps the position and goes on without this screen. */
(() => {
'use strict';
const $ = id => document.getElementById(id);
const synth = window.speechSynthesis;
const NB = window.NativeBridge || null;
/* Calls the Android side; an older or failing bridge never breaks the screen. */
const nb = (name, ...a) => { try { return NB && NB[name] ? NB[name](...a) : undefined; } catch(e){ return undefined; } };
const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; };
const icon = n => { const s = document.createElementNS('http://www.w3.org/2000/svg', 'svg'), u = document.createElementNS('http://www.w3.org/2000/svg', 'use'); u.setAttribute('href', '#i-' + n); s.append(u); return s; };
const setIcon = (use, n) => use.setAttribute('href', '#i-' + n);
const json = (s, d) => { try { return s ? JSON.parse(s) : d; } catch(e){ return d; } };
const sum = (a, f) => a.reduce((n, x) => n + f(x), 0);

/* ---------- storage ---------- */
const ls = {
  get(k, d){ try { return json(localStorage.getItem(k), d); } catch(e){ return d; } },
  set(k, v){ try { localStorage.setItem(k, JSON.stringify(v)); } catch(e){} },
  del(k){ try { localStorage.removeItem(k); } catch(e){} }
};
const idb = {
  db: null,
  async open(){
    if (this.db) return this.db;
    return this.db = await new Promise((res, rej) => {
      const r = indexedDB.open('book-reader', 2);
      r.onupgradeneeded = () => { for (const s of ['meta', 'files', 'parsed', 'covers']) if (!r.result.objectStoreNames.contains(s)) r.result.createObjectStore(s, {keyPath: 'id'}); };
      r.onsuccess = () => { r.result.onversionchange = () => { r.result.close(); this.db = null; }; res(r.result); };
      r.onerror = () => rej(r.error);
    });
  },
  async tx(store, mode, fn){
    const db = await this.open();
    return new Promise((res, rej) => {
      const t = db.transaction(store, mode), out = fn(t.objectStore(store));
      t.oncomplete = () => res(out ? out.result : undefined);
      t.onerror = t.onabort = () => rej(t.error);
    });
  },
  put(s, v){ return this.tx(s, 'readwrite', o => o.put(v)); },
  get(s, id){ return this.tx(s, 'readonly', o => o.get(id)); },
  all(s){ return this.tx(s, 'readonly', o => o.getAll()); },
  del(s, id){ return this.tx(s, 'readwrite', o => o.delete(id)); }
};

/* ---------- state ---------- */
const S = {
  book: null, id: null, hue: 15, chap: 0, idx: 0, off: 0, chunks: [], spans: [], cc: [], total: 0,
  playing: false, rate: 1, cps: 14, gen: 0, sleep: {mode: '', at: 0}
};
const settings = Object.assign({rate: 1, voiceURI: '', theme: 'auto', fs: 1.3, view: 'text', keepOn: true}, ls.get('bk:settings', {}));
S.rate = +settings.rate || 1;
const saveSettings = () => ls.set('bk:settings', settings);
const inPlayer = () => !$('player').hidden;

/* ---------- look ---------- */
const hash = t => { let h = 0; for (const c of t || '') h = (h * 31 + c.codePointAt(0)) % 360; return h; };
const mq = matchMedia('(prefers-color-scheme:dark)');
let dark = NB && NB.isDark ? !!nb('isDark') : null; // inside the app the web view does not know the phone's theme
const themeNow = () => settings.theme !== 'auto' ? settings.theme : (dark != null ? dark : mq.matches) ? 'dark' : 'light';
/* Any CSS colour as #rrggbb, for the phone's own bars. */
function hex(color){
  const c = document.createElement('canvas'); c.width = c.height = 1;
  const x = c.getContext('2d'); x.fillStyle = color; x.fillRect(0, 0, 1, 1);
  return '#' + [...x.getImageData(0, 0, 1, 1).data].slice(0, 3).map(n => n.toString(16).padStart(2, '0')).join('');
}
function paintBars(){
  const css = e => hex(getComputedStyle(e).backgroundColor);
  const top = css(inPlayer() ? $('player') : document.body), bottom = inPlayer() ? css(document.querySelector('.bar')) : top;
  document.querySelector('meta[name=theme-color]').content = top;
  nb('bars', top, bottom, themeNow() !== 'dark');
}
function applyLook(){
  const r = document.documentElement;
  r.dataset.theme = themeNow();
  r.style.setProperty('--fs', settings.fs + 'rem');
  $('fsVal').textContent = Math.round(settings.fs / 1.3 * 100) + '%';
  $('fsDown').disabled = settings.fs <= 1.001; $('fsUp').disabled = settings.fs >= 1.899;
  paintBars();
}
const tint = (e, h) => { e.classList.add('tint'); e.style.setProperty('--h', h); };
function setFs(d){ settings.fs = Math.min(1.9, Math.max(1, Math.round((settings.fs + d) * 100) / 100)); saveSettings(); applyLook(); }
$('fsDown').onclick = () => setFs(-.1); $('fsUp').onclick = () => setFs(.1);
mq.addEventListener('change', applyLook);
window.__theme = d => { dark = d; applyLook(); };
function chips(box, items, isOn, pick){
  box.textContent = '';
  for (const [v, label, cls] of items){
    const on = isOn(v), b = el('button', 'chip' + (on ? ' on' : '') + (cls ? ' ' + cls : ''), label);
    b.setAttribute('aria-pressed', on); b.onclick = () => pick(v, label); box.append(b);
  }
}
const fillThemes = () => chips($('themeOpts'), [['auto','אוטומטי'],['light','בהיר'],['sepia','ספיה'],['dark','כהה']], v => settings.theme === v,
  v => { settings.theme = v; saveSettings(); applyLook(); fillThemes(); });

function fillCover(box, m, pic){
  box.textContent = ''; box.style.setProperty('--h', pic ? pic.hue : hash(m.title));
  if (pic && pic.data){ const i = el('img'); i.src = pic.data; i.alt = ''; box.append(i); }
  else { box.append(el('b', '', m.title)); if (m.author) box.append(el('em', '', m.author)); }
}
/* Shrinks a cover for storage and finds the colour that stands out in it. */
async function readCover(blob){
  const url = URL.createObjectURL(blob);
  try {
    const img = new Image(); img.src = url; await img.decode();
    const k = Math.min(1, 720 / Math.max(img.naturalWidth, img.naturalHeight)), c = document.createElement('canvas');
    c.width = Math.round(img.naturalWidth * k); c.height = Math.round(img.naturalHeight * k);
    if (c.width < 40 || c.height < 40) return null;
    const x = c.getContext('2d'); x.fillStyle = '#fff'; x.fillRect(0, 0, c.width, c.height); x.drawImage(img, 0, 0, c.width, c.height);
    const s = document.createElement('canvas'); s.width = s.height = 32; const y = s.getContext('2d'); y.drawImage(c, 0, 0, 32, 32);
    const d = y.getImageData(0, 0, 32, 32).data, bins = new Array(24).fill(0);
    for (let i = 0; i < d.length; i += 4){ // OKLab hue, weighted by how colourful the pixel is
      const [r, g, b] = [d[i], d[i+1], d[i+2]].map(v => (v /= 255) <= .04045 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4);
      const l = Math.cbrt(.4122 * r + .5363 * g + .0515 * b), m = Math.cbrt(.2119 * r + .6807 * g + .1074 * b), n = Math.cbrt(.0883 * r + .2817 * g + .63 * b);
      const A = 1.978 * l - 2.4286 * m + .4506 * n, B = .026 * l + .7828 * m - .8087 * n, C = Math.hypot(A, B);
      if (C > .04) bins[Math.floor(((Math.atan2(B, A) * 180 / Math.PI + 360) % 360) / 15) % 24] += C;
    }
    const top = Math.max(...bins);
    return {data: c.toDataURL('image/jpeg', .85), hue: top > 1 ? bins.indexOf(top) * 15 + 7 : null};
  } catch(e){ return null; } finally { URL.revokeObjectURL(url); }
}

/* ---------- voices ---------- */
let testing = null; // the voice whose sample is playing
let voices = []; // {id, name, sub, engine, engineLabel, network, installed, best, v}
const sameVoice = (v, id) => v.id === (id || '') || (!!id && v.id.endsWith('/' + id)); // older versions saved the name without its engine
const currentVoice = () => voices.find(v => sameVoice(v, settings.voiceURI)) || (NB ? null : voices[0]) || null;
function setNativeVoices(list){
  const speaker = n => n.replace(/[-_]?(local|network|embedded|compact)$/i, '');
  const order = {}; // the engines name their voices in code, so number the speakers instead
  voices = (list || []).filter(v => !/-language$/i.test(v.name)).map(v => {
    const o = order[v.engine] = order[v.engine] || []; let n = o.indexOf(speaker(v.name)); if (n < 0) n = o.push(speaker(v.name)) - 1;
    return {...v, label: 'קול ' + (n + 1) + (v.network ? ' · מקוון' : ''), sub: !v.installed ? 'צריך להתקין' : v.network ? 'דורש אינטרנט, הטקסט נשלח ליצרן הקול' : 'עובד בלי אינטרנט'};
  });
  const ok = voices.filter(v => v.installed);
  const best = ok.sort((a, b) => b.quality - a.quality || a.network - b.network)[0];
  if (best && ok.some(v => v.quality < best.quality)) best.best = true;
  if (voices.length) voices.unshift({id: '', engine: '', label: 'הקול של הטלפון', sub: 'הקול שנבחר בהגדרות הטלפון', installed: true});
  fillVoices();
}
function loadWebVoices(){
  if (!synth || NB) return;
  const score = v => /natural|online|neural/i.test(v.name) ? 0 : /google/i.test(v.name) ? 1 : 2;
  voices = synth.getVoices().filter(v => /^(he|iw)/i.test(v.lang)).sort((a, b) => score(a) - score(b) || a.name.localeCompare(b.name))
    .map((v, i) => ({id: v.voiceURI, label: v.name.replace(/^Microsoft /, '').replace(/ - Hebrew.*/, ''), sub: v.localService ? 'עובד בלי אינטרנט' : 'דורש אינטרנט, הטקסט נשלח ליצרן הקול', installed: true, best: i === 0 && score(v) === 0, v}));
  fillVoices();
}
if (synth && !NB){ loadWebVoices(); synth.addEventListener('voiceschanged', loadWebVoices); }
function fillVoices(){
  const ul = $('voiceList'), warn = $('noVoice'), cur = currentVoice();
  ul.textContent = '';
  $('voiceTools').hidden = !NB;
  warn.hidden = !!voices.length;
  warn.textContent = NB ? 'עוד לא נמצא קול עברי בטלפון. לוחצים על "התקנת קולות", מורידים עברית וחוזרים לכאן.'
    : 'לא נמצא קול עברי במכשיר. ב-Edge יש קול עברי מובנה. באנדרואיד מתקינים עברית בהגדרות, המרת טקסט לדיבור. באייפון: הגדרות, נגישות, תוכן מוקרא, קולות.';
  let engine = null;
  const groups = new Set(voices.map(v => v.engine)).size;
  for (const v of voices){
    if (groups > 1 && v.engine !== engine){ engine = v.engine; if (engine) ul.append(el('li', 'eng', v.engineLabel)); }
    const li = el('li', 'v'), go = el('button', 'go'), t = el('span', 't'), name = el('span', '', v.label);
    if (v.best) name.append(el('em', '', 'מומלץ'));
    t.append(name, el('small', '', v.sub)); go.append(el('i'), t);
    go.setAttribute('role', 'radio'); go.setAttribute('aria-checked', v === cur); go.disabled = !v.installed;
    go.onclick = () => { settings.voiceURI = v.id; saveSettings(); nb('setVoice', v.id); if (!NB && S.playing) speak(); fillVoices(); };
    const tr = el('button', 'try', testing === v.id ? 'עצירה' : 'האזנה'); tr.disabled = !v.installed;
    tr.setAttribute('aria-label', (testing === v.id ? 'עצירת הדוגמה של ' : 'האזנה לדוגמה של ') + v.label);
    tr.onclick = () => testVoice(v); li.append(go, tr); ul.append(li);
  }
}
function testVoice(v){
  const stop = testing === v.id;
  testing = stop ? null : v.id; fillVoices();
  if (NB){ if (stop) nb('stopTest'); else { S.playing = false; ui(); nb('test', v.id, S.rate); } return; }
  if (S.playing) pause(); S.gen++; synth.cancel(); if (stop) return;
  const u = new SpeechSynthesisUtterance('שלום, כך נשמע הקול הזה כשהוא מקריא את הספר שלך.');
  u.voice = v.v; u.lang = v.v.lang; u.rate = S.rate; u.onend = u.onerror = () => { testing = null; fillVoices(); };
  window.__u = u; synth.speak(u);
}
$('voiceInstall').onclick = () => { nb('installVoices', (currentVoice() || {engine: ''}).engine); };
$('voiceSettings').onclick = () => nb('ttsSettings');

/* ---------- where we are, in characters ---------- */
const startOf = i => { let n = 0; for (let k = 0; k < i; k++) n += S.chunks[k].t.length; return n; };
const chapLen = () => sum(S.chunks, c => c.t.length);
const into = () => startOf(S.idx) + S.off;
/* Character position inside the chapter -> passage and offset at the start of a word. */
function locate(pos){
  let n = Math.max(0, pos);
  for (let i = 0; i < S.chunks.length; i++){
    const t = S.chunks[i].t;
    if (n < t.length) return {i, o: t.lastIndexOf(' ', n) + 1};
    n -= t.length;
  }
  return {i: Math.max(0, S.chunks.length - 1), o: 0};
}
const secs = chars => chars / (S.cps * S.rate);
const clock = s => { s = Math.max(0, Math.round(s)); const h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60; return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(s % 60).padStart(2, '0'); };
function dur(chars){
  const m = Math.max(1, Math.round(secs(chars) / 60)), h = Math.floor(m / 60);
  return h ? h + ' שע׳' + (m % 60 ? ' ' + (m % 60) + ' דק׳' : '') : m + ' דק׳';
}
const leftInBook = () => Math.max(0, chapLen() - into()) + sum(S.cc.slice(S.chap + 1), n => n);

/* ---------- reading aloud in the browser ---------- */
function speak(){
  if (NB || !synth) return;
  synth.cancel();
  const my = ++S.gen, c = S.chunks[S.idx];
  if (!c) return;
  const base = S.off, u = new SpeechSynthesisUtterance(c.t.slice(base)), v = currentVoice();
  if (v) u.voice = v.v;
  u.lang = v ? v.v.lang : 'he-IL'; u.rate = S.rate;
  u.onboundary = e => { if (my !== S.gen || e.name === 'sentence') return; S.off = base + e.charIndex; markWord(S.idx, S.off, S.off + (e.charLength || (c.t.slice(S.off).match(/^\S+/) || [''])[0].length)); updSeek(); };
  u.onend = () => {
    if (my !== S.gen) return;
    if (S.idx + 1 >= S.chunks.length) return chapterEnded();
    S.idx++; S.off = 0; mark(); saveProgress();
    if (sleepDue){ sleepNow(); return; }
    speak();
  };
  u.onerror = e => {
    if (my !== S.gen || e.error === 'canceled' || e.error === 'interrupted') return;
    S.playing = false; keepAliveOff(); ui(); toast(voices.length ? 'ההקראה נכשלה. כדאי לבחור קול אחר בהגדרות.' : 'אין קול עברי במכשיר הזה. פרטים בהגדרות.');
  };
  window.__u = u; // keep a reference so the browser does not drop it mid-speech
  synth.speak(u);
}
/* Silent looping audio keeps the page registered as playing media, so the phone does not suspend it when the screen turns off. */
let keepAlive = null;
function silentWavUrl(){
  const rate = 8000, n = rate * 10, buf = new ArrayBuffer(44 + n), v = new DataView(buf);
  const w = (o, t) => { for (let i = 0; i < t.length; i++) v.setUint8(o + i, t.charCodeAt(i)); };
  w(0, 'RIFF'); v.setUint32(4, 36 + n, true); w(8, 'WAVEfmt '); v.setUint32(16, 16, true);
  v.setUint16(20, 1, true); v.setUint16(22, 1, true); v.setUint32(24, rate, true);
  v.setUint32(28, rate, true); v.setUint16(32, 1, true); v.setUint16(34, 8, true);
  w(36, 'data'); v.setUint32(40, n, true);
  const a = new Uint8Array(buf, 44); for (let i = 0; i < n; i++) a[i] = 128 + (i % 2); // faint dither, not pure silence
  return URL.createObjectURL(new Blob([buf], {type: 'audio/wav'}));
}
function keepAliveOn(){
  if (NB) return;
  try {
    if (!keepAlive){ keepAlive = new Audio(silentWavUrl()); keepAlive.loop = true; keepAlive.volume = 0.05;
      keepAlive.addEventListener('pause', () => { if (S.playing) setTimeout(() => S.playing && keepAliveOn(), 300); }); }
    const p = keepAlive.play(); if (p && p.catch) p.catch(() => {});
  } catch(e){}
}
function keepAliveOff(){ try { if (keepAlive) keepAlive.pause(); } catch(e){} }

/* ---------- playing ---------- */
function play(){
  syncFromNative();
  if (!S.chunks.length) return;
  if (!synth && !NB) return toast('הדפדפן הזה לא תומך בהקראה.');
  S.playing = true;
  if (NB) nb('play', S.id, S.chap, S.idx, S.rate, settings.voiceURI || ''); else { keepAliveOn(); speak(); }
  ui(); mediaMeta(); mediaState();
}
function pause(){
  S.playing = false;
  if (NB) nb('pause');
  else { keepAliveOff(); S.gen++; if (synth) synth.cancel(); saveProgress(); addHist('stop'); }
  ui(); mediaState();
}
/* Goes to a place the reader picked. start = begin reading even if paused. */
function goTo(c, i, {start = false, off = 0} = {}){
  const far = {c: S.chap, i: S.idx}, was = S.playing;
  if (!NB) addHist('jump', c, i);
  holdScroll = false;
  if (c !== S.chap) loadChapter(c, i); else { S.idx = Math.max(0, Math.min(S.chunks.length - 1, i)); S.off = off; mark(); }
  S.playing = was || start;
  if (NB){
    if (S.playing) nb(NB.playFrom ? 'playFrom' : 'play', S.id, S.chap, S.idx, S.rate, settings.voiceURI || '');
    else nb('savePos', S.id, S.chap, S.idx);
  } else { if (S.playing){ keepAliveOn(); speak(); } saveProgress(); }
  ui(); mediaMeta(); mediaState();
  return far;
}
function skip(sec){
  holdScroll = false;
  if (NB && NB.skip) return nb('skip', S.id, S.chap, S.idx, sec);
  const pos = into() + sec * S.cps * S.rate, len = chapLen();
  let c = S.chap, at = pos;
  if (pos < 0 && c > 0){ loadChapter(c - 1, 0); at = chapLen() + pos; }
  else if (pos >= len && c + 1 < S.book.chapters.length){ loadChapter(c + 1, 0); at = pos - len; }
  const p = locate(at);
  S.idx = p.i; S.off = p.o; mark(); if (S.playing) speak(); saveProgress(); ui();
}
function chapterEnded(){
  const more = S.chap + 1 < S.book.chapters.length, was = S.playing;
  if (more) loadChapter(S.chap + 1, 0);
  saveProgress();
  if (S.sleep.mode === 'chapter' || sleepDue) return sleepNow();
  if (more){ S.playing = was; speak(); ui(); mediaMeta(); }
  else { S.playing = false; keepAliveOff(); ui(); mediaState(); toast('הספר הסתיים.'); }
}

/* ---------- the page ---------- */
function loadChapter(n, idx = 0){
  if (synth && !NB){ S.gen++; synth.cancel(); }
  S.chap = n; S.off = 0;
  const ch = S.book.chapters[n];
  S.chunks = buildChunks(ch);
  S.idx = Math.min(idx, Math.max(0, S.chunks.length - 1));
  const page = $('page'), frag = document.createDocumentFragment(); S.spans = [];
  const byPara = {}; S.chunks.forEach((c, ci) => (byPara[c.p] = byPara[c.p] || []).push(ci));
  ch.paras.forEach((p, pi) => {
    const e = el('p', p.h ? 'h' : ''); e.dir = 'auto';
    for (const ci of byPara[pi] || []){
      const sp = el('span', 'c', S.chunks[ci].t); sp.dataset.i = ci;
      e.append(sp, ' '); S.spans[ci] = sp;
    }
    frag.append(e);
  });
  page.replaceChildren(frag);
  $('reader').scrollTop = 0; marked = null; mark(true); ui();
}
let marked = null, holdScroll = false;
const calm = matchMedia('(prefers-reduced-motion:reduce)');
function show(sp, now){ if (sp && !$('reader').hidden) sp.scrollIntoView({block: 'center', behavior: now || calm.matches || document.hidden ? 'auto' : 'smooth'}); }
/* Highlights the passage being read and keeps it in view. */
function mark(jump){
  const sp = S.spans[S.idx];
  if (sp !== marked){
    if (marked) marked.classList.remove('now');
    if (sp) sp.classList.add('now');
    marked = sp || null; clearWord();
    if (!holdScroll) show(sp, jump);
  } else if (!holdScroll && jump) show(sp, jump);
  $('nowLine').textContent = S.chunks[S.idx] ? S.chunks[S.idx].t : '';
  updSeek(); updTimes(); checkFollow();
}
const wordHl = window.Highlight && CSS.highlights ? new Highlight() : null;
if (wordHl) CSS.highlights.set('word', wordHl);
function clearWord(){ if (wordHl) wordHl.clear(); }
function markWord(i, s, e){
  const t = S.spans[i] && S.spans[i].firstChild; if (!wordHl || !t || e <= s) return;
  const r = document.createRange();
  try { r.setStart(t, Math.min(s, t.length)); r.setEnd(t, Math.min(e, t.length)); wordHl.clear(); wordHl.add(r); } catch(x){}
}
/* When the reader scrolls away by hand, stay there and offer a way back instead of jumping. */
function checkFollow(){
  const sp = S.spans[S.idx], box = $('reader').getBoundingClientRect(), r = sp && sp.getBoundingClientRect();
  const out = !!r && (r.bottom < box.top + 20 || r.top > box.bottom - 40);
  if (!out) holdScroll = false;
  $('follow').hidden = !(holdScroll && out) || $('reader').hidden;
}
for (const ev of ['touchmove', 'wheel']) $('reader').addEventListener(ev, () => { holdScroll = true; }, {passive: true});
$('reader').addEventListener('scroll', () => { if (holdScroll) checkFollow(); }, {passive: true});
$('follow').onclick = () => { holdScroll = false; show(S.spans[S.idx]); $('follow').hidden = true; };
$('page').addEventListener('click', e => { const sp = e.target.closest('.c'); if (sp && !String(getSelection())) goTo(S.chap, +sp.dataset.i, {start: true}); });

function setView(v){
  settings.view = v; saveSettings();
  const cover = v === 'cover';
  $('reader').hidden = cover; $('coverView').hidden = !cover;
  setIcon($('viewBtn').querySelector('use'), cover ? 'text' : 'cover');
  $('viewBtn').setAttribute('aria-label', cover ? 'תצוגת טקסט' : 'תצוגת כריכה');
  if (!cover) show(S.spans[S.idx], true);
  checkFollow();
}
$('viewBtn').onclick = () => setView(settings.view === 'cover' ? 'text' : 'cover');

/* ---------- numbers and buttons ---------- */
let dragging = false;
function updSeek(){
  if (dragging) return;
  const s = $('seek'), len = chapLen(), at = into(); s.max = Math.max(1, len); s.value = at;
  s.style.setProperty('--p', (at / Math.max(1, len) * 100) + '%');
  $('tNow').textContent = clock(secs(at));
}
function updTimes(){
  if (!S.book) return;
  const left = chapLen() - into(), book = leftInBook(), end = new Date(Date.now() + secs(book) * 1000);
  $('tLeft').textContent = 'נותרו ' + dur(left) + ' בפרק';
  $('seek').setAttribute('aria-valuetext', $('tLeft').textContent);
  const today = end.toDateString() === new Date().toDateString();
  $('tBook').textContent = Math.floor((1 - book / (S.total || 1)) * 100) + '% מהספר · נותרו ' + dur(book) + (secs(book) < 5 * 3600 && today ? ' · עד ' + String(end.getHours()).padStart(2, '0') + ':' + String(end.getMinutes()).padStart(2, '0') : '');
}
const rateText = r => '\u2066' + (Math.round(r * 100) / 100) + '×\u2069'; // kept left to right inside Hebrew text
function ui(){
  if (!S.book) return;
  $('chTitle').textContent = S.book.chapters[S.chap].title;
  $('bookTitle').textContent = 'פרק ' + (S.chap + 1) + ' מתוך ' + S.book.chapters.length + ' · ' + S.book.title;
  setIcon($('playIcon'), S.playing ? 'pause' : 'play');
  $('play').setAttribute('aria-label', S.playing ? 'השהיה' : 'הפעלה');
  $('speedLbl').textContent = rateText(S.rate);
  $('speedBtn').setAttribute('aria-label', 'מהירות הקראה, ' + rateText(S.rate));
  $('nextCh').disabled = S.chap >= S.book.chapters.length - 1;
  updSeek(); updTimes(); updSleep(); updMark(); heroState();
}

/* ---------- the saved position ---------- */
/* In the Android app the native database is the only record of the position: the car keeps reading while this
   screen is stale, so only something the reader did here may write to it. */
function saveProgress(){
  if (!S.id || NB) return;
  ls.set('bk:p:' + S.id, {c: S.chap, i: S.idx, o: S.off, t: Date.now(), r: leftInBook(), n: S.total});
}
const savedPos = id => NB ? json(nb('info', id), null) : ls.get('bk:p:' + id, null);
/* Bring the screen up to date with where the native player actually is. */
function syncFromNative(){
  if (!NB || !S.book) return;
  const [c, i] = String(nb('getPos', S.id) || '').split(',').map(Number);
  if (c >= 0 && c < S.book.chapters.length && i >= 0) moveTo(c, i, null);
  ui();
}
function moveTo(c, i, off){
  if (c !== S.chap) loadChapter(c, i);
  const n = Math.max(0, Math.min(i, S.chunks.length - 1));
  if (n !== S.idx){ S.idx = n; S.off = 0; }
  if (off != null) S.off = off;
  mark();
}
/* Earlier places and bookmarks. Native: in the backed-up database. Web: in local storage. */
const history = () => NB ? json(nb('history', S.id), []) : ls.get('bk:h:' + S.id, []);
function addHist(why, c, i){
  if (NB || !S.id) return;
  const pos = (ch, ix) => sum(S.cc.slice(0, ch), n => n) + (ch === S.chap ? startOf(Math.min(ix, S.chunks.length)) : 0), here = pos(S.chap, S.idx);
  if (why === 'jump' && Math.abs(pos(c, i) - here) < 2000) return;
  const h = history(); if (h[0] && Math.abs(h[0].at - here) < 400) h.shift();
  h.unshift({c: S.chap, i: S.idx, o: S.off, at: here, t: Date.now(), why}); ls.set('bk:h:' + S.id, h.slice(0, 20));
}
const marks = () => NB ? json(nb('marks', S.id), []) : ls.get('bk:m:' + S.id, []);
function setMark(c, i, on, text){
  if (NB) return on ? nb('addMark', S.id, c, i, text) : nb('delMark', S.id, c, i);
  const m = marks().filter(x => x.c !== c || x.i !== i); if (on) m.push({c, i, t: Date.now(), x: text});
  ls.set('bk:m:' + S.id, m.sort((a, b) => a.c - b.c || a.i - b.i));
}
const markedHere = () => marks().some(m => m.c === S.chap && m.i === S.idx);
let markKey = '';
function updMark(force){
  const k = S.id + S.chap + ',' + S.idx; if (k === markKey && !force) return; markKey = k;
  const on = markedHere(); $('markBtn').classList.toggle('on', on); $('markBtn').setAttribute('aria-pressed', on);
}
$('markBtn').onclick = () => {
  const on = !markedHere(), c = S.chunks[S.idx]; if (!c) return;
  setMark(S.chap, S.idx, on, c.t.slice(0, 120)); updMark(true); toast(on ? 'הסימנייה נשמרה' : 'הסימנייה נמחקה');
};

/* ---------- controls ---------- */
$('play').onclick = () => S.playing ? pause() : play();
$('back15').onclick = () => skip(-15);
$('fwd15').onclick = () => skip(15);
$('prevCh').onclick = () => goTo(secs(into()) > 15 || S.chap === 0 ? S.chap : S.chap - 1, 0);
$('nextCh').onclick = () => { if (S.chap + 1 < S.book.chapters.length) goTo(S.chap + 1, 0); };
$('seek').addEventListener('input', e => {
  dragging = true;
  const v = +e.target.value, p = locate(v), tip = $('scrubTip'), c = S.chunks[p.i];
  e.target.style.setProperty('--p', (v / (+e.target.max || 1) * 100) + '%');
  $('tNow').textContent = clock(secs(v));
  if (c){ tip.replaceChildren(el('b', '', clock(secs(v))), c.t.slice(0, 90) + (c.t.length > 90 ? '…' : '')); tip.hidden = false; show(S.spans[p.i], true); }
});
$('seek').addEventListener('change', e => {
  dragging = false; $('scrubTip').hidden = true;
  const p = locate(+e.target.value), from = goTo(S.chap, p.i);
  if (Math.abs(startOf(from.i) - startOf(p.i)) > 400) offerUndo(from);
});
let undoT;
function offerUndo(from){
  const b = $('undoJump'); b.textContent = 'ביטול הקפיצה'; b.hidden = false;
  b.onclick = () => { hideUndo(); goTo(from.c, from.i); };
  clearTimeout(undoT); undoT = setTimeout(hideUndo, 20000);
}
function hideUndo(){ clearTimeout(undoT); $('undoJump').hidden = true; }

/* ---------- speed ---------- */
const RATES = [0.75, 0.9, 1, 1.1, 1.25, 1.5, 1.75, 2];
function setRate(r, fromNative){
  S.rate = settings.rate = Math.min(2.5, Math.max(.5, Math.round(r * 100) / 100)); saveSettings();
  if (!fromNative){ if (NB) nb('setRate', S.rate); else if (S.playing) speak(); }
  ui(); fillRates();
}
function fillRates(){
  $('rateBig').textContent = rateText(S.rate);
  chips($('rateOpts'), RATES.map(r => [r, rateText(r)]), r => Math.abs(r - S.rate) < .01, r => setRate(r));
  $('rateNote').textContent = S.book ? 'במהירות הזאת נותרו ' + dur(leftInBook()) + ' עד סוף הספר.' : '';
}
$('rateDown').onclick = () => setRate(S.rate - .05); $('rateUp').onclick = () => setRate(S.rate + .05);
$('speedBtn').onclick = () => { fillRates(); openSheet('speedSheet'); };

/* ---------- sheets ---------- */
let sheet = null, opener = null;
function openSheet(id){
  $('toast').hidden = true;
  if (sheet) sheet.hidden = true; else opener = document.activeElement;
  sheet = $(id); sheet.hidden = false; $('scrim').hidden = false; $('app').inert = true;
  sheet.querySelector('[data-close]').focus({preventScroll: true});
}
function closeSheet(){
  if (!sheet) return;
  if (testing !== null){ nb('stopTest'); if (!NB && synth) synth.cancel(); testing = null; }
  sheet.hidden = true; sheet = null; $('scrim').hidden = true; $('app').inert = false;
  if (opener && opener.isConnected) opener.focus({preventScroll: true});
}
$('scrim').onclick = closeSheet;
document.querySelectorAll('[data-close]').forEach(b => b.onclick = closeSheet);
document.addEventListener('keydown', e => {
  if (e.key === 'Escape') return closeSheet();
  if (sheet && e.key === 'Tab'){ // keep the focus inside the open sheet
    const f = [...sheet.querySelectorAll('button:not(:disabled),input')].filter(x => x.offsetParent), a = document.activeElement;
    if (f.length && (e.shiftKey ? a === f[0] : a === f[f.length - 1])){ e.preventDefault(); (e.shiftKey ? f[f.length - 1] : f[0]).focus(); }
  }
  if (!inPlayer() || sheet || /INPUT|SELECT|TEXTAREA/.test(document.activeElement.tagName)) return;
  if (e.code === 'Space' && document.activeElement.tagName !== 'BUTTON'){ e.preventDefault(); $('play').click(); }
  if (e.key === 'ArrowLeft') skip(15); // the book runs from right to left
  if (e.key === 'ArrowRight') skip(-15);
});

/* ---------- finding a place: chapters, places, search ---------- */
function tab(n){
  for (const t of ['ch', 'pl', 'se']){ $('tab-' + t).setAttribute('aria-selected', t === n); $('p-' + t).hidden = t !== n; }
  if (n === 'pl') fillPlaces();
  if (n === 'se' && !NB) $('q').focus();
}
for (const t of ['ch', 'pl', 'se']) $('tab-' + t).onclick = () => tab(t);
function row(num, title, sub, end, go){
  const li = el('li'), b = el('button', 'go'), n = el('span', 'n'), t = el('span', 't');
  n.append(num); t.append(title); if (sub) t.append(el('small', '', sub)); b.append(n, t); if (end) b.append(el('span', 'd', end));
  b.onclick = go; li.append(b); return li;
}
$('chaptersBtn').onclick = () => {
  const ul = $('chList');
  ul.replaceChildren(...S.book.chapters.map((c, i) => {
    const li = row(i < S.chap ? icon('check') : String(i + 1), c.title, '', dur(S.cc[i]), () => { closeSheet(); if (i !== S.chap) goTo(i, 0); });
    if (i < S.chap) li.className = 'past';
    if (i === S.chap) li.firstChild.setAttribute('aria-current', 'true');
    return li;
  }));
  tab('ch'); openSheet('chSheet');
  const cur = ul.querySelector('[aria-current]'); if (cur) cur.scrollIntoView({block: 'center'});
};
const chName = c => (S.book.chapters[c] || {title: ''}).title;
const cache = new Map();
const chunksOf = c => { if (c === S.chap) return S.chunks; if (!cache.has(c)) cache.set(c, buildChunks(S.book.chapters[c])); return cache.get(c); };
const WHY = {sleep: 'הפעלת טיימר השינה', jump: 'לפני קפיצה', stop: 'עצירה'};
function when(t){
  const d = new Date(t), days = Math.round((new Date().setHours(0, 0, 0, 0) - new Date(t).setHours(0, 0, 0, 0)) / 864e5);
  return (days === 0 ? 'היום' : days === 1 ? 'אתמול' : d.getDate() + '.' + (d.getMonth() + 1)) + ' ' + String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
}
function fillPlaces(){
  const jump = p => () => { closeSheet(); goTo(p.c, p.i); };
  const ok = p => p.c < S.book.chapters.length;
  const m = marks().filter(ok), h = history().filter(ok);
  $('markList').replaceChildren(...m.map(p => {
    const li = row(icon('mark'), p.x, chName(p.c), '', jump(p)), d = el('button', 'ib'); d.append(icon('trash')); d.setAttribute('aria-label', 'מחיקת הסימנייה');
    d.onclick = () => { setMark(p.c, p.i, false); updMark(true); fillPlaces(); }; li.append(d); return li;
  }));
  if (!m.length) $('markList').append(el('li', 'note', 'אין עדיין סימניות. הכפתור "סימנייה" בנגן שומר את המקום הנוכחי.'));
  $('histList').replaceChildren(...h.map(p => row(p.why === 'sleep' ? icon('moon') : String(p.c + 1), ((chunksOf(p.c)[p.i] || {}).t || chName(p.c)).slice(0, 80), WHY[p.why] + ' · ' + chName(p.c), when(p.t), jump(p))));
  if (!h.length) $('histList').append(el('li', 'note', 'כאן יופיעו המקומות שבהם עצרת, קפצת או הפעלת טיימר, כדי שתמיד אפשר יהיה לחזור.'));
}
let qT;
$('q').addEventListener('input', () => { clearTimeout(qT); qT = setTimeout(runSearch, 180); });
const plain = s => s.replace(/[\u0591-\u05C7]/g, '').replace(/[״“”]/g, '"').replace(/[׳‘’]/g, "'").replace(/־/g, ' ').toLowerCase();
function runSearch(){
  const q = plain($('q').value.trim()), out = []; let n = 0;
  if (q.length >= 2) S.book.chapters.forEach((_, c) => chunksOf(c).forEach((k, i) => {
    const at = plain(k.t).indexOf(q); if (at < 0) return;
    if (++n > 60) return;
    const from = Math.max(0, k.t.lastIndexOf(' ', Math.max(0, at - 25)) + 1), t = el('span'); let to = k.t.indexOf(' ', at + q.length + 60); if (to < 0) to = k.t.length;
    t.append((from ? '…' : '') + k.t.slice(from, at)); // positions match unless the text has vowel points
    t.append(el('mark', '', k.t.slice(at, at + q.length)), k.t.slice(at + q.length, to) + (to < k.t.length ? '…' : ''));
    out.push(row(String(c + 1), t, chName(c), '', () => { closeSheet(); goTo(c, i); }));
  }));
  $('qList').replaceChildren(...out);
  $('qNote').textContent = q.length < 2 ? '' : n === 0 ? 'לא נמצא. כדאי לנסות מילה אחת או איות אחר.' : n === 1 ? 'נמצא מקום אחד' : n > 60 ? 'נמצאו ' + n + ' מקומות, מוצגים 60 הראשונים' : 'נמצאו ' + n + ' מקומות';
}

/* ---------- sleep timer ---------- */
let sleepDue = false, sleepTick = null;
function setSleep(mode, min = 0){
  sleepDue = false;
  S.sleep = {mode, at: mode === 'time' ? Date.now() + min * 60000 : 0};
  if (NB) nb('setSleep', mode, min); else if (mode) addHist('sleep');
  updSleep(); fillSleep();
}
function sleepNow(){ sleepDue = false; S.sleep = {mode: '', at: 0}; pause(); toast('טיימר השינה הסתיים. לילה טוב.'); }
function updSleep(){
  const left = (S.sleep.at - Date.now()) / 1000, on = !!S.sleep.mode;
  const t = S.sleep.mode === 'time' ? clock(left) : on ? 'סוף הפרק' : 'שינה';
  $('sleepLbl').textContent = t; $('sleepBtn').classList.toggle('on', on);
  $('sleepBig').textContent = on ? t : ''; $('sleepNow').hidden = !on; $('sleepMore').disabled = S.sleep.mode !== 'time';
  clearInterval(sleepTick); sleepTick = null;
  if (S.sleep.mode === 'time') sleepTick = setInterval(() => {
    if (Date.now() >= S.sleep.at && !NB){ // finish the sentence first; the browser may also have frozen the timer
      clearInterval(sleepTick);
      if (!S.playing || Date.now() - S.sleep.at > 60000) return sleepNow();
      sleepDue = true; setTimeout(() => { if (sleepDue) sleepNow(); }, 25000); return;
    }
    const s = clock((S.sleep.at - Date.now()) / 1000); $('sleepLbl').textContent = s; $('sleepBig').textContent = s;
  }, 1000);
}
function fillSleep(){
  chips($('sleepOpts'), [[10,'10 דק׳'],[15,'15 דק׳'],[20,'20 דק׳'],[30,'30 דק׳'],[45,'45 דק׳'],[60,'שעה'],['chapter','סוף הפרק','wide']], v => v === S.sleep.mode, (v, l) => {
    if (v === 'chapter') setSleep('chapter'); else setSleep('time', v);
    closeSheet(); toast(v === 'chapter' ? 'ההקראה תיעצר בסוף הפרק.' : 'ההקראה תיעצר בעוד ' + l + '.');
  });
}
$('sleepBtn').onclick = () => { fillSleep(); updSleep(); openSheet('sleepSheet'); };
$('sleepOff').onclick = () => setSleep('');
$('sleepMore').onclick = () => setSleep('time', Math.max(1, Math.round((S.sleep.at - Date.now()) / 60000)) + 10);

/* ---------- lock-screen controls in the browser ---------- */
const ms = 'mediaSession' in navigator && !NB ? navigator.mediaSession : null;
function mediaMeta(){ try { if (ms && S.book) ms.metadata = new MediaMetadata({title: S.book.chapters[S.chap].title, artist: S.book.author, album: S.book.title, artwork: [{src: S.pic || 'icon-512.png'}]}); } catch(e){} }
function mediaState(){ try { if (ms) ms.playbackState = S.playing ? 'playing' : 'paused'; } catch(e){} }
if (ms) for (const [a, f] of Object.entries({play, pause, previoustrack: () => $('prevCh').click(), nexttrack: () => $('nextCh').click(), seekbackward: () => skip(-15), seekforward: () => skip(15)}))
  try { ms.setActionHandler(a, () => f()); } catch(e){}

/* ---------- keep the screen on while reading ---------- */
let wake = null;
async function keepScreen(){
  const want = inPlayer() && settings.keepOn !== false;
  if (NB) return nb('keepScreen', want);
  try {
    if (want && navigator.wakeLock && !document.hidden){ if (!wake || wake.released) wake = await navigator.wakeLock.request('screen'); }
    else if (wake){ await wake.release(); wake = null; }
  } catch(e){ wake = null; }
}
const fillKeep = () => $('keepBtn').setAttribute('aria-checked', settings.keepOn !== false);
$('keepBtn').onclick = () => { settings.keepOn = settings.keepOn === false; saveSettings(); fillKeep(); keepScreen(); };
document.addEventListener('visibilitychange', () => {
  if (document.hidden) return saveProgress();
  keepScreen(); updSleep();
  if (!NB && S.playing && synth && !synth.speaking) speak(); // the system silenced us while the screen was off
  if (S.playing) keepAliveOn();
});

/* ---------- settings ---------- */
function fillCar(){
  $('carSec').hidden = !(NB && NB.getCarBar); if ($('carSec').hidden) return;
  chips($('carOpts'), [['book','כל הספר'],['chapter','הפרק הנוכחי']], v => v === nb('getCarBar'), v => { nb('setCarBar', v); fillCar(); });
}
function openSettings(){
  fillKeep(); fillVoices(); fillThemes(); fillCar(); nb('findVoices');
  $('about').textContent = NB ? 'גרסה ' + (nb('version') || '') : '';
  openSheet('voiceSheet');
}
$('voiceBtn').onclick = $('homeGear').onclick = openSettings;

let toastT;
function toast(msg){ const t = $('toast'); t.textContent = msg; t.hidden = false; clearTimeout(toastT); toastT = setTimeout(() => t.hidden = true, Math.max(3000, msg.length * 75)); }

/* ---------- library ---------- */
function status(msg, err){ const s = $('status'); s.hidden = !msg; s.textContent = msg || ''; s.classList.toggle('err', !!err); s.classList.toggle('busy', !!msg && !err); }
const pct = p => p && p.n ? Math.min(100, Math.floor((1 - p.r / p.n) * 100)) : 0;
const count = n => n === 1 ? 'פרק אחד' : n + ' פרקים';
let heroBook = null;
async function renderShelf(){
  let list = [], pics = [];
  try { list = await idb.all('meta'); pics = await idb.all('covers'); }
  catch(e){ $('home').classList.remove('wait'); status('לא הצלחתי לקרוא את הספרייה מהמכשיר. כדאי לסגור ולפתוח שוב.', true); return; }
  const pic = Object.fromEntries(pics.map(p => [p.id, p])), pos = Object.fromEntries(list.map(m => [m.id, savedPos(m.id)]));
  list.sort((a, b) => ((pos[b.id] || {}).t || b.added) - ((pos[a.id] || {}).t || a.added));
  const top = list.find(m => pos[m.id]) || null;
  $('home').classList.remove('wait'); $('home').classList.toggle('is-empty', !list.length);
  $('empty').hidden = !!list.length; $('homeTitle').textContent = list.length ? 'הספרייה' : 'מקריא ספרים';
  $('hero').hidden = !top; heroBook = top;
  if (top){
    const p = pos[top.id];
    tint($('hero'), pic[top.id] ? pic[top.id].hue : hash(top.title)); fillCover($('heroCover'), top, pic[top.id]);
    $('heroTitle').textContent = top.title; $('heroCh').textContent = (top.titles && top.titles[p.c]) || 'פרק ' + (p.c + 1);
    $('heroPg').style.setProperty('--w', pct(p) + '%');
    $('heroLeft').textContent = p.n ? pct(p) + '% · נותרו ' + dur(p.r) : '';
    $('heroOpen').onclick = () => openById(top.id);
    $('heroMore').onclick = () => bookMenu(top, p); $('heroMore').setAttribute('aria-label', 'אפשרויות עבור ' + top.title);
  }
  heroState();
  const rest = list.filter(m => m !== top);
  $('shelfWrap').hidden = !rest.length; $('shelfH').textContent = top ? 'עוד בספרייה' : 'כל הספרים';
  $('shelf').replaceChildren(...rest.map(m => {
    const li = el('li'), b = el('button', 'open'), cv = el('span', 'cover'), p = pos[m.id], more = el('button', 'ib more');
    fillCover(cv, m, pic[m.id]); b.append(cv, el('span', 't', m.title), el('span', 'm', p && pct(p) > 0 ? pct(p) + '% · נותרו ' + dur(p.r) : m.author || count(m.chapters)));
    b.onclick = () => openById(m.id);
    more.append(icon('dots')); more.setAttribute('aria-label', 'אפשרויות עבור ' + m.title); more.onclick = () => bookMenu(m, p);
    li.append(b, more); return li;
  }));
}
/* The card's button plays without leaving the library. */
function heroState(){
  if (!heroBook) return;
  const on = S.playing && S.id === heroBook.id;
  $('heroPlay').replaceChildren(icon(on ? 'pause' : 'play'), el('span', '', on ? 'השהיה' : 'המשך האזנה'));
  $('heroKick').textContent = on ? 'מתנגן עכשיו' : 'ממשיכים מכאן';
}
$('heroPlay').onclick = async () => {
  if (!heroBook) return;
  if (S.id === heroBook.id && S.book) return S.playing ? pause() : play();
  if (await openById(heroBook.id, {show: false})) play();
};
function bookMenu(m, p){
  $('bkH').textContent = m.title;
  $('bkInfo').textContent = [m.author, count(m.chapters), p ? pct(p) + '% הושלמו' : 'עוד לא התחלת'].filter(Boolean).join(' · ');
  $('bkOpen').onclick = () => { closeSheet(); openById(m.id); };
  $('bkRestart').hidden = !p;
  $('bkRestart').onclick = async () => { closeSheet(); if (await openById(m.id)){ const from = goTo(0, 0); offerUndo(from); } };
  const d = $('bkDel'), label = d.querySelector('span'); d.classList.remove('sure'); label.textContent = 'מחיקה מהספרייה';
  d.onclick = async () => {
    if (!d.classList.contains('sure')){ d.classList.add('sure'); label.textContent = 'למחוק גם את המקום השמור?'; return; }
    if (S.id === m.id){ if (S.playing) pause(); S.book = S.id = null; }
    for (const s of ['meta', 'files', 'parsed', 'covers']) await idb.del(s, m.id).catch(() => {});
    for (const k of ['p', 'h', 'm']) ls.del('bk:' + k + ':' + m.id);
    nb('deleteBook', m.id); closeSheet(); renderShelf(); toast('הספר נמחק.');
  };
  openSheet('bookSheet');
}

function sendToNative(book, id){
  if (!NB || nb('hasBook', id)) return true;
  return nb('saveBook', id, JSON.stringify({id, title: book.title, author: book.author, chapters: book.chapters.map(c => ({title: c.title, chunks: buildChunks(c).map(x => x.t)}))})) !== false;
}
/* The parsed book is kept, so opening it again does not unzip and split the whole file. */
async function getBook(id, buf){
  const p = await idb.get('parsed', id).catch(() => null); if (p) return p.book;
  if (!buf){ const f = await idb.get('files', id); if (!f) throw new BookError('הקובץ של הספר חסר. אפשר להוסיף אותו שוב, והמקום השמור יישאר.'); buf = f.buf; }
  const book = await parseEpub(buf);
  if (book.title === 'ספר ללא שם') book.title = id.replace(/(\.epub)?\|\d+$/i, '').replace(/_/g, ' '); // no title inside: use the file's name
  idb.put('parsed', {id, book}).catch(() => {});
  return book;
}
async function addCover(id, buf, title){
  let pic = null; try { const b = await epubCover(buf); if (b) pic = await readCover(b); } catch(e){}
  const rec = {id, data: pic ? pic.data : '', hue: pic && pic.hue != null ? pic.hue : hash(title)};
  await idb.put('covers', rec);
  if (rec.data) nb('saveCover', id, rec.data.split(',')[1]);
  return rec;
}
const failed = e => { console.warn(e); status(e instanceof BookError ? e.message : 'לא הצלחתי לפתוח את הספר. כדאי לנסות שוב.', true); };
async function openById(id, {show: visible = true} = {}){
  try {
    if (S.id === id && S.book){ syncFromNative(); if (visible) showPlayer(); return true; }
    const t = setTimeout(() => status('פותחים את הספר…'), 250);
    try { await openBook(await getBook(id), id, null, visible); } finally { clearTimeout(t); }
    status(''); return true;
  } catch(e){ failed(e); return false; }
}
async function openBook(book, id, at, visible = true){
  if (S.playing && S.id !== id) pause();
  openedAt = Date.now();
  const pic = await idb.get('covers', id).catch(() => null);
  S.book = book; S.id = id; S.pic = pic && pic.data; S.hue = pic ? pic.hue : hash(book.title); cache.clear(); clearWord(); hideUndo(); holdScroll = dragging = false; $('q').value = ''; runSearch();
  S.cc = book.chapters.map(c => sum(c.paras, p => p.t.length)); S.total = sum(S.cc, n => n);
  tint($('player'), S.hue); document.documentElement.style.setProperty('--wh', S.hue); fillCover($('bigCover'), book, pic);
  for (const s of document.querySelectorAll('.sheet')) tint(s, S.hue);
  sendToNative(book, id);
  let p = at;
  if (!p && NB){ const [c, i] = String(nb('getPos', id) || '').split(',').map(Number); if (c >= 0 && i >= 0) p = {c, i}; }
  if (!p) p = ls.get('bk:p:' + id, null) || {c: 0, i: 0};
  const c = p.c < book.chapters.length ? p.c : 0;
  if (visible) showPlayer();
  loadChapter(c, c === p.c ? p.i : 0);
  if (p.o && !NB && c === p.c) S.off = Math.min(p.o, (S.chunks[S.idx] || {t: ''}).t.length);
  if (!NB) saveProgress(); // lists a newly opened book under "continue"
  mediaMeta(); ui();
}
function showPlayer(){
  const first = !inPlayer();
  $('home').hidden = true; $('player').hidden = false; document.body.classList.add('in-player'); status('');
  if (first && !NB) try { window.history.pushState({p: 1}, ''); } catch(e){}
  setView(settings.view); keepScreen(); paintBars();
  if (S.book){ mark(true); ui(); }
}
/* Back to the library. The reading goes on. */
function goHome(){
  closeSheet(); $('player').hidden = true; $('home').hidden = false; document.body.classList.remove('in-player');
  saveProgress(); keepScreen(); paintBars(); renderShelf();
}
$('backBtn').onclick = () => { if (!NB && window.history.state && window.history.state.p) window.history.back(); else goHome(); };
window.addEventListener('popstate', () => { if (sheet){ closeSheet(); window.history.pushState({p: 1}, ''); } else if (inPlayer()) goHome(); });

async function addBook(name, size, buf){
  status('קוראים את הספר ומחלקים לפרקים…');
  try {
    const id = name + '|' + size, had = await idb.get('meta', id).catch(() => null), book = await getBook(id, buf);
    try {
      await idb.put('files', {id, buf});
      await idb.put('meta', {id, title: book.title, author: book.author, chapters: book.chapters.length, titles: book.chapters.map(c => c.title), added: had ? had.added : Date.now()});
      if (navigator.storage && navigator.storage.persist) navigator.storage.persist().catch(() => {});
    } catch(e){ toast('אין מספיק מקום פנוי, ולכן הספר לא יישמר לפעם הבאה.'); }
    await addCover(id, buf, book.title).catch(() => {});
    if (!sendToNative(book, id)) toast('אין מספיק מקום פנוי בטלפון.');
    await openBook(book, id); status('');
  } catch(e){ failed(e); }
}
async function handleFile(f){
  if (!f) return;
  const head = new Uint8Array(await f.slice(0, 4).arrayBuffer().catch(() => new ArrayBuffer(4)));
  if (head[0] !== 0x50 || head[1] !== 0x4B) return status('זה לא קובץ EPUB. אפשר להוסיף רק ספרים בפורמט EPUB.', true); // every EPUB is a zip file
  return addBook(f.name, f.size, await f.arrayBuffer());
}
$('file').onchange = async e => { const f = e.target.files[0]; await handleFile(f); e.target.value = ''; };
$('emptyAdd').onclick = () => $('file').click();
/* A book opened from the phone's files, or shared to the app. */
window.__incoming = async () => {
  const f = json(nb('takeIncoming'), null); if (!f) return;
  if (inPlayer()) goHome();
  try { const r = await fetch(f.url), b = await r.blob(); await handleFile(new File([b], f.name)); } catch(e){ failed(e); }
};
for (const ev of ['dragover', 'dragleave', 'drop']) window.addEventListener(ev, e => {
  e.preventDefault(); document.body.classList.toggle('over', ev === 'dragover'); if (ev === 'drop' && e.dataTransfer.files[0]){ if (inPlayer()) goHome(); handleFile(e.dataTransfer.files[0]); }
});

/* ---------- events from the Android player ---------- */
let switching = false, openedAt = 0; // a late report about the previous book must not bring it back
async function onNative(ev){
  if (ev.t === 'voices') return setNativeVoices(ev.list);
  if (ev.t === 'toast') return toast(ev.m);
  if (ev.t === 'testEnd'){ testing = null; return fillVoices(); }
  if (ev.t === 'rate') return setRate(ev.r, true);
  if (ev.t === 'sleepEnd'){ S.sleep = {mode: '', at: 0}; updSleep(); return toast('טיימר השינה הסתיים. לילה טוב.'); }
  if (ev.t === 'word'){ if (S.book && ev.idx === S.idx){ S.off = ev.s; if (!document.hidden && inPlayer()){ markWord(ev.idx, ev.s, ev.e); updSeek(); } } return; }
  if (ev.t !== 'pos') return;
  if (ev.cps) S.cps = ev.cps;
  if (ev.rate && Math.abs(ev.rate - S.rate) > .005) setRate(ev.rate, true);
  if (ev.sleep !== undefined) S.sleep = {mode: ev.sleep, at: ev.sleepAt};
  if (S.book && ev.book === S.id){
    const was = S.playing; S.playing = ev.playing;
    moveTo(ev.chap, ev.idx, ev.off); ui();
    if (was !== S.playing && !inPlayer()) renderShelf();
  } else if (ev.playing && !switching && Date.now() - openedAt > 1500){ // started from the car, the headphones or the notification
    switching = true;
    try { if (await idb.get('meta', ev.book)){ await openBook(await getBook(ev.book), ev.book, {c: ev.chap, i: ev.idx}, inPlayer()); S.playing = true; ui(); if (!inPlayer()) renderShelf(); } }
    finally { switching = false; }
  }
}
if (NB) window.__nat = ev => onNative(ev).catch(e => console.warn(e));
window.__resume = () => { if (S.book) syncFromNative(); if (!inPlayer()) renderShelf(); };
window.__back = () => { if (sheet){ closeSheet(); return true; } if (!inPlayer()) return false; goHome(); return true; };
/* Books added by earlier versions: read their covers and chapter names, and make sure the car knows them. */
async function catchUp(){
  let changed = false;
  for (const m of await idb.all('meta')){
    try {
      const cover = await idb.get('covers', m.id), known = !NB || nb('hasBook', m.id);
      if (cover && cover.data && NB && !nb('hasCover', m.id)) nb('saveCover', m.id, cover.data.split(',')[1]);
      if (cover && m.titles && known) continue;
      const f = await idb.get('files', m.id); if (!f) continue;
      const book = await getBook(m.id, f.buf); sendToNative(book, m.id);
      if (!m.titles) await idb.put('meta', {...m, titles: book.chapters.map(c => c.title)});
      if (!cover) await addCover(m.id, f.buf, m.title);
      changed = true; await new Promise(r => setTimeout(r, 200));
    } catch(e){ console.warn(e); }
  }
  if (changed && !inPlayer()) renderShelf();
}

/* ---------- start ---------- */
window.addEventListener('pagehide', saveProgress);
applyLook();
if (NB) setNativeVoices(json(nb('voices'), []));
if (!synth && !NB) status('הדפדפן הזה לא תומך בהקראה. כדאי לנסות Chrome, Edge או Safari.', true);
(async () => {
  const st = json(nb('state'), null); // the screen was closed while the reading went on
  if (st) await onNative(st).catch(() => {});
  await renderShelf(); window.__incoming(); setTimeout(() => catchUp().catch(() => {}), 1200);
  if (NB && !voices.length) nb('findVoices');
})();
if ('serviceWorker' in navigator && !NB) navigator.serviceWorker.register('sw.js').catch(() => {});

/* ---------- install banner (web only) ---------- */
if (!NB && !matchMedia('(display-mode: standalone)').matches && !navigator.standalone){
  const box = $('install'), KEY = 'installDismissedAt';
  const dismissed = Date.now() - (ls.get(KEY, 0) || 0) < 30 * 864e5; let ask = null;
  $('installClose').onclick = () => { box.hidden = true; ls.set(KEY, Date.now()); };
  window.addEventListener('beforeinstallprompt', e => { e.preventDefault(); ask = e; if (!dismissed) box.hidden = false; });
  $('installBtn').onclick = async () => { box.hidden = true; if (ask){ ask.prompt(); ask = null; } };
  window.addEventListener('appinstalled', () => { box.hidden = true; });
  if (/iphone|ipad|ipod/i.test(navigator.userAgent) && !dismissed){ $('installHint').textContent = 'לוחצים על כפתור השיתוף ואז "הוסף למסך הבית".'; $('installBtn').hidden = true; box.hidden = false; }
}
})();
