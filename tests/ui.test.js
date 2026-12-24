// Walks through the app as a person would, inside the Android app (fake bridge) and in the browser (fake voice).
// Run: node tests/ui.test.js     SHOT=dir saves pictures.
const K = require('./kit.js'), {check} = K;
const SIZES = [[390, 780], [320, 568], [412, 915], [844, 390], [900, 1200]];

async function app(b, url){
  const page = await K.open(b, url, K.BRIDGE);
  check('an empty library explains what to do', await page.isVisible('#emptyAdd'));
  await K.add(page, await K.epub());
  await page.waitForSelector('#player:not([hidden])');
  const id = await page.evaluate(() => Object.keys(__books)[0]);
  const db = () => page.evaluate(id => __db[id] ? [__db[id].c, __db[id].i] : null, id);
  // the car keeps reading while the app is in the background: only the database moves
  const car = (c, i) => page.evaluate(([id, c, i]) => { __db[id] = {c, i, t: ++__clock}; }, [id, c, i]);
  const back = () => page.evaluate(() => window.__resume());
  const now = () => page.evaluate(() => [document.getElementById('chTitle').textContent, +document.querySelector('.c.now').dataset.i]);
  const calls = n => page.evaluate(n => __calls.filter(c => c[0] === n), n), clear = () => page.evaluate(() => { __calls.length = 0; });
  const nat = ev => page.evaluate(ev => window.__nat(ev), {t: 'pos', book: id, ...ev});

  // --- the two things that were reported ---
  check('the player has exactly one seek bar', await page.$$eval('#player input[type=range]', e => e.filter(x => x.offsetParent).length), 1);
  const box = s => page.$eval(s, e => { const r = e.getBoundingClientRect(); return r.x + r.width / 2; });
  check('forward 15 is left of play, back 15 is right of it', [await box('#fwd15') < await box('#play'), await box('#back15') > await box('#play')], [true, true]);
  await clear(); await page.click('#fwd15'); await page.click('#back15');
  check('the left button goes forward, the right one back', await calls('skip'), [['skip', 15], ['skip', -15]]);
  /* Where the arrow head really points, measured from the drawing: the head is the filled part above the circle's top. */
  const points = s => page.$eval(s, b => { const u = document.querySelector(b.querySelector('use').getAttribute('href')), svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 24 24'); svg.style.cssText = 'position:fixed;width:240px;height:240px'; svg.innerHTML = u.innerHTML; document.body.append(svg);
    const head = [...svg.querySelectorAll('path')].find(p => p.dataset.head !== undefined) || [...svg.querySelectorAll('path')].pop(), n = head.getTotalLength(); let min = [99, 0], max = [-99, 0], xs = [];
    for (let i = 0; i <= 200; i++){ const p = head.getPointAtLength(n * i / 200); xs.push(p); }
    const l = Math.min(...xs.map(p => p.x)), r = Math.max(...xs.map(p => p.x)), spread = x => { const y = xs.filter(p => Math.abs(p.x - x) < .4).map(p => p.y); return Math.max(...y) - Math.min(...y); };
    svg.remove(); return spread(l) < spread(r) ? 'left' : 'right'; });
  check('the arrows point the way they move', [await points('#fwd15'), await points('#back15')], ['left', 'right']);
  check('chapter buttons: next is on the left', await box('#nextCh') < await box('#prevCh'));

  // --- the saved place ---
  await page.click('.c[data-i="5"]'); check('tapping a sentence reads from it', (await calls('playFrom')).pop(), ['playFrom', 0, 5]);
  await page.click('#play'); await clear();
  await car(2, 30); await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
  check('closing a stale screen keeps the newer position', await db(), [2, 30]);
  await page.click('#backBtn'); check('going back from a stale screen keeps the newer position', await db(), [2, 30]);
  check('nothing was written by the screen itself', (await calls('savePos')).length, 0);
  await page.click('#heroOpen'); await page.waitForSelector('#player:not([hidden])');
  check('opening the book again shows the newest place', await now(), ['פרק 3', 30]);
  await car(3, 12); await back(); check('returning to the app shows where the car got to', await now(), ['פרק 4', 12]);
  await car(3, 20); await clear(); await page.click('#play');
  check('play continues from the newest position', await calls('play'), [['play', 3, 20]]);

  // --- leaving the player does not stop the book ---
  await clear(); await page.click('#backBtn');
  check('going to the library does not pause', (await calls('pause')).length, 0);
  check('the library shows what is playing', await page.textContent('#heroKick'), 'מתנגן עכשיו');
  await page.click('#heroPlay'); check('it can be paused from the library', (await calls('pause')).length, 1);
  await clear(); await page.click('#heroPlay'); check('and continued with one tap', await calls('play'), [['play', 3, 20]]);
  await page.click('#heroOpen');

  // --- the seek bar ---
  await page.click('.c[data-i="3"]'); await page.click('#play');
  const before = await db();
  const drag = v => page.evaluate(v => { const s = document.getElementById('seek'); s.value = Math.round(s.max * v); s.dispatchEvent(new Event('input', {bubbles: true})); }, v);
  const drop = () => page.evaluate(() => document.getElementById('seek').dispatchEvent(new Event('change', {bubbles: true})));
  await drag(.6); const held = await page.inputValue('#seek');
  await nat({chap: 3, idx: 3, off: 0, playing: false});
  check('playback updates do not move the thumb while dragging', await page.inputValue('#seek'), held);
  check('dragging previews the sentence', /זה משפט מספר/.test(await page.textContent('#scrubTip')));
  check('nothing is saved while still dragging', await db(), before);
  await drop(); const at = await db(); check('releasing jumps inside the same chapter', [at[0], at[1] > 30 && at[1] < 42], [3, true]);
  await page.click('#undoJump'); check('a jump can be undone', await db(), before);
  const seek = await page.$eval('#seek', e => { const r = e.getBoundingClientRect(); return [r.x, r.y + r.height / 2, r.width]; });
  await page.mouse.click(seek[0] + seek[2] * .1, seek[1]); check('the bar runs from right to left', (await db())[1] > 48); // near its left end = near the end

  // --- chapters ---
  await page.click('#prevCh'); check('"previous" first returns to the start of the chapter', await db(), [3, 0]);
  await page.click('#prevCh'); check('and then to the chapter before', await db(), [2, 0]);
  await page.click('#nextCh'); check('next chapter', await db(), [3, 0]); check('the last chapter has no next', await page.isDisabled('#nextCh'));
  await page.click('#chaptersBtn'); await page.click('#chList li:nth-child(2) button'); check('picking a chapter', await db(), [1, 0]);

  // --- places, bookmarks, search ---
  await page.click('.c[data-i="7"]'); await page.click('#play'); await page.click('#markBtn');
  check('a bookmark is kept', await page.evaluate(() => __marks.map(m => [m.c, m.i])), [[1, 7]]);
  await page.click('#chaptersBtn'); await page.click('#tab-pl');
  await page.click('#histList button'); check('going back to where the sleep timer was set', await db(), [1, 4]);
  await page.click('#chaptersBtn'); await page.click('#tab-pl'); await page.click('#markList .go'); check('opening a bookmark', await db(), [1, 7]);
  await page.click('#markBtn'); check('removing a bookmark', await page.evaluate(() => __marks.length), 0);
  await page.click('#chaptersBtn'); await page.click('#tab-se'); await page.fill('#q', 'מספר 44 בפרק 3'); await page.waitForSelector('#qList button');
  check('search finds one place', await page.textContent('#qNote'), 'נמצא מקום אחד');
  await page.click('#qList button'); check('and opens it', (await now())[0], 'פרק 3'); check('at the right sentence', /מספר 44/.test(await page.textContent('.c.now')));
  await page.click('#chaptersBtn'); await page.click('#tab-se'); await page.fill('#q', 'אין כזה דבר'); await page.waitForTimeout(300);
  check('a search with no results says so', /לא נמצא/.test(await page.textContent('#qNote'))); await page.keyboard.press('Escape');

  // --- sleep timer and speed ---
  await clear(); await page.click('#sleepBtn'); await page.click('#sleepOpts button:nth-child(3)'); check('sleep timer', await calls('setSleep'), [['setSleep', 'time', 20]]);
  check('time left is shown', /^(20:00|19:5\d)$/.test(await page.textContent('#sleepLbl')));
  await page.click('#sleepBtn'); await page.click('#sleepMore'); check('ten more minutes', (await calls('setSleep')).pop(), ['setSleep', 'time', 30]);
  await page.click('#sleepOff'); check('timer off', (await calls('setSleep')).pop(), ['setSleep', '', 0]); await page.keyboard.press('Escape');
  await page.click('#speedBtn'); await page.click('#rateUp'); await page.keyboard.press('Escape'); check('speed in small steps', await calls('setRate'), [['setRate', 1.05]]);
  await nat({chap: 2, idx: 1, off: 0, playing: true, rate: 1.5}); check('speed changed in the car shows here', /1\.5×/.test(await page.textContent('#speedLbl')));

  // --- back button of the phone ---
  await page.click('#sleepBtn'); check('back closes a sheet', [await page.evaluate(() => __back()), await page.isVisible('#player'), await page.isHidden('#sleepSheet')], [true, true, true]);
  check('then returns to the library', [await page.evaluate(() => __back()), await page.isVisible('#home')], [true, true]);
  check('then leaves the app', await page.evaluate(() => __back()), false);

  // --- reading along ---
  await page.click('#heroOpen'); await nat({chap: 2, idx: 2, off: 0, playing: true}); await page.evaluate(() => __nat({t: 'word', idx: 2, s: 3, e: 7}));
  check('the word being heard is marked', await page.evaluate(() => { const h = CSS.highlights.get('word'); return [...h].map(r => r.toString()); }), ['משפט'.slice(0, 4)]);
  await page.evaluate(() => { const r = document.getElementById('reader'); r.dispatchEvent(new Event('touchmove')); r.scrollTop = 3000; }); await page.waitForTimeout(150);
  await nat({chap: 2, idx: 3, off: 0, playing: true}); await page.waitForTimeout(100);
  check('scrolling away is respected', [await page.$eval('#reader', e => e.scrollTop > 2500), await page.isVisible('#follow')], [true, true]);
  await page.click('#follow'); await page.waitForTimeout(900); check('and there is a way back', await page.$eval('.c.now', e => { const r = e.getBoundingClientRect(); return r.top > 0 && r.bottom < innerHeight; }));

  // --- books that arrive from other apps, and bad files ---
  await page.evaluate(() => { __in = JSON.stringify({name: 'שותף.epub', size: 5, url: '/incoming/in.epub'}); return __incoming(); });
  await page.waitForFunction(() => /משותף/.test(document.getElementById('bookTitle').textContent)); check('a shared book opens', true);
  await page.click('#backBtn');
  await K.add(page, await K.epub({title: ''}), 'הספר_שלי.epub'); await page.waitForSelector('#player:not([hidden])'); check('a book without a title takes the file name', /הספר שלי/.test(await page.textContent('#bookTitle'))); await page.click('#backBtn');
  for (const [name, buf, re] of [['not a book', Buffer.from('%PDF-1.4 hello'), /EPUB/], ['a protected book', await K.epub({drm: true}), /DRM|מוגן|הגנ/], ['a damaged book', await K.epub({broken: true}), /[א-ת]/]]){
    await K.add(page, buf, name + '.epub'); await page.waitForSelector('#status.err'); const m = await page.textContent('#status');
    check(name + ' gives a clear Hebrew message', re.test(m) && !/[a-z]{5,}/.test(m)); }
  check('and the library is untouched', await page.$$eval('#shelf .open', e => e.length), 2);

  // --- layout ---
  await page.click('#shelf .open'); await page.waitForSelector('#player:not([hidden])');
  for (const [w, h] of SIZES){
    await page.setViewportSize({width: w, height: h}); await page.waitForTimeout(80);
    const bad = await page.evaluate(() => { const out = []; if (document.documentElement.scrollWidth > innerWidth) out.push('page wider than screen');
      for (const e of document.querySelectorAll('#player button, #player input')){ if (!e.offsetParent) continue; const r = e.getBoundingClientRect(); if (r.left < -1 || r.right > innerWidth + 1 || r.bottom > innerHeight + 1 || r.top < 0) out.push(e.id + ' off screen'); if (r.height < 36 || r.width < 44) out.push(e.id + ' small ' + Math.round(r.width) + 'x' + Math.round(r.height)); }
      const p = document.getElementById('play').getBoundingClientRect(); if (Math.abs(p.width - p.height) > 1) out.push('play button not round'); return out; });
    check(`player fits ${w}x${h}`, bad, []);
    if (process.env.SHOT) await page.screenshot({path: `${process.env.SHOT}/fit-${w}.png`});
  }
  await page.setViewportSize({width: 390, height: 780}); await page.click('#backBtn');

  // --- removing a book ---
  await page.click('#shelf .more'); await page.click('#bkDel'); check('deleting asks first', await page.evaluate(() => Object.keys(__books).length), 3);
  await page.click('#bkDel'); await page.waitForFunction(() => Object.keys(__books).length === 2); check('and then deletes only that book', await page.isVisible('#heroOpen'));
  check('no page errors in the app', page.errors, []); await page.context().close();
}

async function started(b, url){ // the screen opens while the car is already reading
  const page = await K.open(b, url, K.BRIDGE); await K.add(page, await K.epub()); await page.waitForSelector('#player:not([hidden])');
  const keep = await page.evaluate(() => ({b: __books, id: Object.keys(__books)[0]}));
  await page.addInitScript(k => { __books = k.b; __db[k.id] = {c: 2, i: 9, t: 5}; __state = JSON.stringify({t: 'pos', book: k.id, chap: 2, idx: 9, off: 0, playing: true, rate: 1.25, cps: 15, sleep: '', sleepAt: 0}); }, keep);
  await page.reload(); await page.waitForSelector('#heroOpen');
  await page.waitForFunction(() => document.getElementById('heroKick').textContent === 'מתנגן עכשיו');
  check('opening the app while the book plays shows it playing', true);
  await page.click('#heroOpen'); await page.waitForSelector('.c.now'); check('at the right place', await page.$eval('.c.now', e => +e.dataset.i), 9); check('and does not restart it', await page.evaluate(() => __calls.filter(c => /play|pause|savePos/.test(c[0])).length), 0);
  check('no page errors on reopening', page.errors, []); await page.context().close();
}

async function web(b, url){
  const page = await K.open(b, url, K.SYNTH); await K.add(page, await K.epub({chapters: 3, paras: 6})); await page.waitForSelector('#player:not([hidden])');
  const now = () => page.evaluate(() => [document.getElementById('chTitle').textContent, +document.querySelector('.c.now').dataset.i]);
  await page.click('#play'); await page.evaluate(() => __last.onboundary({charIndex: 20, charLength: 4, name: 'word'}));
  await page.click('#play'); await page.click('#play'); check('the browser continues from the word, not from the start', await page.evaluate(() => __spoken[0].slice(20) === __spoken[1]));
  await page.click('#fwd15'); const f = await now(); check('15 seconds forward moves on', f[1] >= 1); await page.click('#back15'); check('and back returns', (await now())[1] < f[1] || f[1] === 1);
  await page.evaluate(() => { __ms = 15; }); await page.click('#fwd15'); await page.waitForFunction(() => document.getElementById('chTitle').textContent === 'פרק 3', null, {timeout: 15000}); check('chapters follow each other', true);
  await page.waitForFunction(() => /הסתיים/.test(document.getElementById('toast').textContent)); check('the end of the book is announced', await page.getAttribute('#play', 'aria-label'), 'הפעלה');
  await page.evaluate(() => { __ms = 1e9; }); await page.click('#chaptersBtn'); await page.click('#chList button'); await page.click('.c[data-i="4"]'); await page.click('#play');
  await page.reload(); await page.waitForSelector('#heroOpen'); await page.click('#heroOpen'); await page.waitForSelector('.c.now'); check('the place survives closing the browser', await now(), ['פרק 1', 4]);
  await page.goBack(); check('the browser back button returns to the library', await page.isVisible('#home'));
  // timer: ends after the sentence, not in the middle of it
  await page.click('#heroOpen'); await page.clock.install(); await page.click('#sleepBtn'); await page.click('#sleepOpts button:first-child'); await page.evaluate(() => { __ms = 8 * 60000; }); await page.click('#play');
  await page.clock.runFor(10 * 60000 + 2000); check('at the end of the timer the sentence is finished first', await page.getAttribute('#play', 'aria-label'), 'השהיה');
  await page.clock.runFor(40000); check('and then it stops', await page.getAttribute('#play', 'aria-label'), 'הפעלה');
  check('no page errors in the browser', page.errors, []); await page.context().close();
}

async function upgrade(b, url){ // data left by the previous version
  const page = await K.open(b, url, K.SYNTH); const buf = (await K.epub()).toString('base64');
  await page.evaluate(async data => {
    await new Promise(r => { const d = indexedDB.deleteDatabase('book-reader'); d.onsuccess = d.onerror = d.onblocked = r; });
    const db = await new Promise(r => { const o = indexedDB.open('book-reader', 1); o.onupgradeneeded = () => { o.result.createObjectStore('meta', {keyPath: 'id'}); o.result.createObjectStore('files', {keyPath: 'id'}); }; o.onsuccess = () => r(o.result); });
    const t = db.transaction(['meta', 'files'], 'readwrite'), id = 'old.epub|77'; t.objectStore('meta').put({id, title: 'ספר ישן', author: '', chapters: 4, added: 1});
    t.objectStore('files').put({id, buf: Uint8Array.from(atob(data), c => c.charCodeAt(0)).buffer}); await new Promise(r => t.oncomplete = r); db.close();
    localStorage.setItem('bk:p:' + id, JSON.stringify({c: 2, i: 17, t: 5, r: 900, n: 1800})); localStorage.setItem('bk:settings', JSON.stringify({rate: 1.25, voiceURI: 'asaf', theme: 'sepia', fs: 1.45}));
  }, buf);
  await page.reload(); await page.waitForSelector('#heroOpen'); await page.click('#heroOpen'); await page.waitForSelector('.c.now');
  check('a book and place from the previous version are kept', await page.evaluate(() => [document.getElementById('chTitle').textContent, +document.querySelector('.c.now').dataset.i]), ['פרק 3', 17]);
  check('and so are the settings', [await page.evaluate(() => document.documentElement.dataset.theme), /1\.25×/.test(await page.textContent('#speedLbl'))], ['sepia', true]);
  check('no page errors after an upgrade', page.errors, []); await page.context().close();
}

(async () => {
  const srv = await K.serve({'/incoming/in.epub': await K.epub({title: 'ספר משותף'})}), b = await K.chromium.launch();
  const r = await Promise.allSettled([app, started, web, upgrade].map(f => f(b, srv.url)));
  for (const x of r) if (x.status === 'rejected'){ check('finished without a crash: ' + x.reason, false); }
  await b.close(); srv.close(); process.exit(K.result() ? 1 : 0);
})();
