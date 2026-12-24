// The saved place is "chapter, passage number", so the way a book is cut into passages may never change:
// a different cut would move every reader's place. tests/split.snapshot.json holds the cut of the released version.
// Run: node tests/split.test.js
const K = require('./kit.js'), fs = require('fs'), path = require('path'), crypto = require('crypto');
const SNAP = path.join(__dirname, 'split.snapshot.json');
const rnd = (() => { let s = 7; return n => (s = (s * 1103515245 + 12345) % 2147483648) % n; })();
const W = 'בוקר אחד יצא המפקד אל המדבר, והחיילים אחריו. שקט! האם שמעתם? לא: רק הרוח; "כן", אמר דוד. ד״ר כהן וגב\' לוי הגיעו בשעה 10.30 עם 3.5 ק״ג ציוד... ואז... נעלמו? באמת?! (כך סיפרו) – איש לא ידע – Hello world. U.S. army 2.0 נגמר'.split(' ');
const make = (n, i) => Array.from({length: 1 + rnd(i % 9 === 0 ? 220 : 45)}, () => W[rnd(W.length)]).join(' ') + (i % 7 === 0 ? '' : '.');
(async () => {
  const srv = await K.serve(), b = await K.chromium.launch(), page = await K.open(b, srv.url);
  const buf = await K.epub({chapters: 12, paras: 70, text: make});
  const src = process.env.APP_SRC ? fs.readFileSync(process.env.APP_SRC, 'utf8') : null; // the released page, to record the snapshot
  const cut = await page.evaluate(async ([data, src]) => {
    const bytes = Uint8Array.from(atob(data), c => c.charCodeAt(0)).buffer;
    let parse = window.parseEpub, chunks = window.buildChunks;
    if (src){ const js = src.slice(src.indexOf('/* ---------- EPUB parsing'), src.indexOf('/* ---------- player state')); [parse, chunks] = new Function(js + ';return [parseEpub, buildChunks]')(); }
    const book = await (parse || parseEpub)(bytes);
    return book.chapters.map(c => [c.title, ...(chunks || buildChunks)(c).map(x => x.p + ':' + x.t)]);
  }, [buf.toString('base64'), src]);
  const got = cut.map(c => ({title: c[0], passages: c.length - 1, sha: crypto.createHash('sha256').update(c.join('\n')).digest('hex').slice(0, 16)}));
  if (process.env.WRITE) fs.writeFileSync(SNAP, JSON.stringify(got, null, 1));
  K.check('books are cut into the same passages as in the released version', got, JSON.parse(fs.readFileSync(SNAP)));
  await b.close(); srv.close(); process.exit(K.result() ? 1 : 0);
})().catch(e => { console.error(e); process.exit(1); });
