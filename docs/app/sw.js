/* Increment version on any shell change. No document or network-response caching. */
const name = 'seliascan-web-shell-v7';
const shell = ['./','./index.html','./styles.css','./app.mjs','./document.mjs','./paper.mjs','./paper-bytes.mjs','./library.mjs','./draft.mjs','./manifest.webmanifest','./icon.png','./icon-192.png'].map(path => new URL(path, self.registration.scope).href);
self.addEventListener('install', event => event.waitUntil(
  caches.open(name).then(cache => cache.addAll(shell.map(url => new Request(url, { cache: 'reload' }))))
));
self.addEventListener('activate', event => event.waitUntil(
  caches.keys().then(keys => Promise.all(keys.filter(key => key.startsWith('seliascan-web-shell-') && key !== name).map(key => caches.delete(key))))
    .then(() => self.clients.claim())
));
self.addEventListener('fetch', event => {
  const {request} = event;
  if (request.method !== 'GET' || !shell.includes(request.url)) return;
  event.respondWith(caches.open(name).then(async cache => (await cache.match(request)) ?? fetch(request)));
});
