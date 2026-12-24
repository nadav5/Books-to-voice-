// Keeps the app itself on the device so it opens offline. Fresh files are used whenever there is a connection.
const CACHE = 'books-to-voice-v10';
const SHELL = ['./', 'index.html', 'app.css', 'app.js', 'epub.js', 'jszip.min.js', 'manifest.webmanifest', 'icon-192.png', 'icon-512.png',
  'fonts/Rubik-hebrew.woff2', 'fonts/Rubik-latin.woff2', 'fonts/FrankRuhlLibre-hebrew.woff2', 'fonts/FrankRuhlLibre-latin.woff2'];
self.addEventListener('install', e => {
  e.waitUntil(caches.open(CACHE).then(c => c.addAll(SHELL)).then(() => self.skipWaiting()));
});
self.addEventListener('activate', e => {
  e.waitUntil(caches.keys().then(ks => Promise.all(ks.filter(k => k !== CACHE).map(k => caches.delete(k)))).then(() => self.clients.claim()));
});
self.addEventListener('fetch', e => {
  if (e.request.method !== 'GET' || new URL(e.request.url).origin !== location.origin) return;
  e.respondWith(
    fetch(e.request).then(r => {
      if (r.ok){ const copy = r.clone(); caches.open(CACHE).then(c => c.put(e.request, copy)).catch(() => {}); }
      return r;
    }).catch(() => caches.match(e.request, {ignoreSearch: true}).then(m => m || (e.request.mode === 'navigate' ? caches.match('index.html') : Response.error())))
  );
});
