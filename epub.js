/* Turns an EPUB file into chapters, and chapters into the passages that are read aloud.
   Saved positions are "chapter, passage number": changing how the text is split moves every reader's place.
   tests/split.test.js fails if the splitting changes. */
'use strict';
class BookError extends Error {} // its message is meant for the reader, in Hebrew

/* ---------- EPUB parsing ---------- */
const SKIP = new Set(['script','style','svg','img','head','title','audio','video','math','image']);
const BLOCK = new Set(['p','div','h1','h2','h3','h4','h5','h6','ul','ol','li','blockquote','section','article','aside','table','tr','td','th','pre','figure','figcaption','header','footer','main','body','nav','dl','dt','dd','tbody','thead']);
const clean = s => (s || '').replace(/[\u00AD\u200B\u200E\u200F\uFEFF]/g, '').replace(/\s+/g, ' ').trim();
const hasBlockChild = el => Array.from(el.children).some(c => BLOCK.has(c.tagName.toLowerCase()));

function walk(el, out){
  for (const n of el.childNodes){
    if (n.nodeType === 3){
      const t = clean(n.textContent);
      if (t) out.paras.push({t, h:false});
    } else if (n.nodeType === 1){
      const tag = n.tagName.toLowerCase();
      if (SKIP.has(tag)) continue;
      if (n.id) out.anchors[n.id] = out.paras.length;
      const nm = n.getAttribute('name'); if (nm) out.anchors[nm] = out.paras.length;
      if (hasBlockChild(n)) { walk(n, out); }
      else {
        const t = clean(n.textContent);
        if (t){
          out.paras.push({t, h:/^h[1-6]$/.test(tag)});
          n.querySelectorAll('[id]').forEach(x => { out.anchors[x.id] = out.paras.length - 1; });
        }
      }
    }
  }
}

async function parseEpub(buf){
  let zip;
  try { zip = await JSZip.loadAsync(buf); }
  catch(e){ throw new BookError('הקובץ פגום או שאינו ספר EPUB. כדאי להוריד אותו שוב.'); }
  const readText = async p => { const f = zip.file(p) || zip.file(decodeURI(p)); return f ? f.async('string') : null; };
  const xml = s => new DOMParser().parseFromString(s, 'application/xml');
  const html = s => new DOMParser().parseFromString(s, 'text/html');
  const resolve = (from, href) => {
    const [p, frag] = href.split('#');
    const file = p ? decodeURIComponent(new URL(p, 'https://x/' + from).pathname.slice(1)) : from;
    return {file, frag: frag ? decodeURIComponent(frag) : ''};
  };

  const cont = await readText('META-INF/container.xml');
  if (!cont) throw new BookError('זה לא נראה כמו קובץ EPUB תקין.');

  const enc = await readText('META-INF/encryption.xml');
  if (enc){
    const algs = [...enc.matchAll(/Algorithm="([^"]+)"/g)].map(m => m[1]);
    const fontOnly = a => /idpf\.org\/2008\/embedding|ns\.adobe\.com\/pdf\/enc#RC/.test(a);
    if (algs.some(a => !fontOnly(a)))
      throw new BookError('הספר הזה מוגן ב-DRM, ואי אפשר לקרוא ממנו טקסט. יש להעלות קובץ EPUB בלי הגנה.');
  }

  const opfPath = xml(cont).getElementsByTagName('rootfile')[0].getAttribute('full-path');
  const opf = xml(await readText(opfPath));
  const items = {};
  for (const it of opf.getElementsByTagNameNS('*', 'item')){
    items[it.getAttribute('id')] = {
      href: resolve(opfPath, it.getAttribute('href')).file,
      type: it.getAttribute('media-type') || '',
      props: it.getAttribute('properties') || ''
    };
  }
  const spine = [];
  for (const r of opf.getElementsByTagNameNS('*', 'itemref')){
    const it = items[r.getAttribute('idref')];
    if (it && /html|xml/.test(it.type) && !/ncx/.test(it.type)) spine.push(it.href);
  }
  if (!spine.length) throw new BookError('לא נמצא תוכן בספר.');
  const meta = n => { const e = opf.getElementsByTagNameNS('*', n)[0]; return e ? clean(e.textContent) : ''; };
  const title = meta('title') || 'ספר ללא שם';
  const author = meta('creator');

  // text of every spine document
  const docs = [], docStart = {};
  const all = [];
  for (const file of spine){
    const raw = await readText(file);
    const out = {file, paras:[], anchors:{}};
    if (raw){ const d = html(raw); if (d.body) walk(d.body, out); }
    docStart[file] = all.length;
    out.start = all.length;
    for (const p of out.paras) all.push(p);
    docs.push(out);
  }
  const docByFile = Object.fromEntries(docs.map(d => [d.file, d]));

  // table of contents
  let toc = [];
  const navItem = Object.values(items).find(i => /(^|\s)nav(\s|$)/.test(i.props));
  if (navItem){
    const raw = await readText(navItem.href);
    if (raw){
      const d = html(raw);
      const navs = [...d.querySelectorAll('nav')];
      const n = navs.find(x => (x.getAttribute('epub:type') || '').includes('toc')) || navs[0];
      if (n) n.querySelectorAll('a[href]').forEach(a => {
        const r = resolve(navItem.href, a.getAttribute('href'));
        toc.push({title: clean(a.textContent), ...r});
      });
    }
  }
  if (!toc.length){
    const ncx = Object.values(items).find(i => /ncx/.test(i.type));
    if (ncx){
      const raw = await readText(ncx.href);
      if (raw){
        for (const np of xml(raw).getElementsByTagNameNS('*', 'navPoint')){
          const lab = np.getElementsByTagNameNS('*', 'text')[0];
          const con = np.getElementsByTagNameNS('*', 'content')[0];
          if (lab && con) toc.push({title: clean(lab.textContent), ...resolve(ncx.href, con.getAttribute('src'))});
        }
      }
    }
  }

  // chapter boundaries
  let marks = [];
  for (const e of toc){
    const d = docByFile[e.file]; if (!d) continue;
    const off = e.frag && e.frag in d.anchors ? d.anchors[e.frag] : 0;
    marks.push({start: d.start + off, title: e.title});
  }
  marks.sort((a, b) => a.start - b.start);
  marks = marks.filter((m, i) => i === 0 || m.start !== marks[i - 1].start);

  if (marks.length < 2){ // no usable table of contents: one chapter per document
    marks = docs.filter(d => d.paras.length).map((d, i) => {
      const h = d.paras.find(p => p.h);
      return {start: d.start, title: h ? h.t.slice(0, 60) : 'פרק ' + (i + 1)};
    });
  }
  if (!marks.length) throw new BookError('לא נמצא טקסט לקריאה בספר.');
  if (marks[0].start > 0 && all.slice(0, marks[0].start).join('').length > 0){
    const pre = all.slice(0, marks[0].start).reduce((s, p) => s + p.t.length, 0);
    if (pre > 300) marks.unshift({start: 0, title: 'פתיחה'});
    else marks[0].start = 0;
  }

  let chapters = marks.map((m, i) => ({
    title: m.title || ('פרק ' + (i + 1)),
    paras: all.slice(m.start, i + 1 < marks.length ? marks[i + 1].start : all.length)
  }));
  // very short sections (covers, part dividers) join the chapter after them
  const len = c => c.paras.reduce((s, p) => s + p.t.length, 0);
  const merged = [];
  for (let i = 0; i < chapters.length; i++){
    const c = chapters[i];
    if (len(c) < 150 && i + 1 < chapters.length) chapters[i + 1].paras = c.paras.concat(chapters[i + 1].paras);
    else merged.push(c);
  }
  chapters = merged.length ? merged : chapters;
  return {title, author, chapters};
}

/* The cover picture as a Blob, or null. */
async function epubCover(buf){
  const zip = await JSZip.loadAsync(buf);
  const file = p => { try { return zip.file(p) || zip.file(decodeURIComponent(p)); } catch(e){ return null; } };
  const abs = (from, href) => { try { return decodeURIComponent(new URL(href, 'https://x/' + from).pathname.slice(1)); } catch(e){ return ''; } };
  const xml = async p => { const f = file(p); return f ? new DOMParser().parseFromString(await f.async('string'), 'application/xml') : null; };
  const cont = await xml('META-INF/container.xml'); if (!cont) return null;
  const opfPath = cont.getElementsByTagName('rootfile')[0].getAttribute('full-path');
  const opf = await xml(opfPath); if (!opf) return null;
  const items = [...opf.getElementsByTagNameNS('*', 'item')].map(i => ({id: i.getAttribute('id') || '', href: abs(opfPath, i.getAttribute('href') || ''),
    type: i.getAttribute('media-type') || '', props: i.getAttribute('properties') || ''}));
  const pics = items.filter(i => /^image\/(jpe?g|png|webp|gif)/.test(i.type));
  const meta = [...opf.getElementsByTagNameNS('*', 'meta')].find(m => m.getAttribute('name') === 'cover');
  let pic = pics.find(i => /(^|\s)cover-image(\s|$)/.test(i.props)) || (meta && pics.find(i => i.id === meta.getAttribute('content')))
    || pics.find(i => /cover/i.test(i.id + ' ' + i.href.split('/').pop()));
  if (!pic){ // the first page of the book is often nothing but the cover
    const ref = opf.getElementsByTagNameNS('*', 'itemref')[0], first = ref && items.find(i => i.id === ref.getAttribute('idref'));
    const f = first && file(first.href);
    if (f){
      const d = new DOMParser().parseFromString(await f.async('string'), 'text/html');
      const el = d.querySelector('img[src], image'), href = el && (el.getAttribute('src') || el.getAttribute('xlink:href') || el.getAttribute('href'));
      if (href && clean(d.body.textContent).length < 200) pic = pics.find(i => i.href === abs(first.href, href));
    }
  }
  const f = pic && file(pic.href);
  return f ? new Blob([await f.async('arraybuffer')], {type: pic.type}) : null;
}

/* ---------- chunking for speech ---------- */
function splitLong(s, max){
  if (s.length <= max) return [s];
  const parts = s.match(/[^,;:،]+[,;:،]?\s*/g) || [s];
  const out = []; let cur = '';
  for (const p of parts){
    if ((cur + p).length > max && cur){ out.push(cur); cur = ''; }
    cur += p;
    while (cur.length > max){
      let cut = cur.lastIndexOf(' ', max); if (cut < max / 2) cut = max;
      out.push(cur.slice(0, cut)); cur = cur.slice(cut).trimStart();
    }
  }
  if (cur.trim()) out.push(cur);
  return out;
}
function buildChunks(ch){
  const chunks = [];
  ch.paras.forEach((p, pi) => {
    const sents = (p.t.match(/[^.!?…]+(?:[.!?…]+["'”’׳״)\]]*|$)\s*/g) || [p.t]).flatMap(s => splitLong(s, 200));
    let cur = '';
    for (const s of sents){
      if (cur && (cur + s).length > 170){ chunks.push({t: cur.trim(), p: pi}); cur = ''; }
      cur += s;
    }
    if (cur.trim()) chunks.push({t: cur.trim(), p: pi});
  });
  return chunks;
}
