// Cache-first app shell. Bump CACHE on every change of a shell file, together with VERSION in util.js
// (CACHE = 'standheizung-v' + VERSION, checked by test/util.test.js).
var CACHE = 'standheizung-v33';
var SHELL = ['./', 'index.html', 'styles.css', 'i18n.js', 'parser.js', 'util.js', 'history.js', 'charts.js', 'blecrypto.js', 'setup.js', 'ble.js', 'demo.js', 'app.js',
  'manifest.webmanifest', 'icons/favicon.svg', 'icons/icon-192.png', 'icons/icon-512.png', 'icons/icon-maskable-512.png'];

self.addEventListener('install', function (e) {
  // cache: 'reload' skips the HTTP cache (GitHub Pages: max-age=600), so a new worker never mixes new and old files.
  e.waitUntil(caches.open(CACHE).then(function (c) { return c.addAll(SHELL.map(function (u) { return new Request(u, { cache: 'reload' }); })); }).then(function () { return self.skipWaiting(); }));
});
self.addEventListener('activate', function (e) {
  e.waitUntil(caches.keys().then(function (keys) {
    return Promise.all(keys.filter(function (k) { return k !== CACHE; }).map(function (k) { return caches.delete(k); }));
  }).then(function () { return self.clients.claim(); }));
});
self.addEventListener('fetch', function (e) {
  if (e.request.method !== 'GET') return;
  e.respondWith(caches.match(e.request, { ignoreSearch: true }).then(function (hit) { return hit || fetch(e.request); }));
});
