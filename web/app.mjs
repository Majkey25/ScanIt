import { createPdf, emptyCrop, geometry, moved, pdfName } from './document.mjs';

const $ = id => document.getElementById(id);
const maxPages = 16;
const maximumEdge = 1800;
const maxFile = 20 * 1024 * 1024;
let pages = [];
let busy = false;
let prepared = null;
const download = document.createElement('a');
download.hidden = true;
download.className = 'download';
download.textContent = 'Open or download PDF';
$('share').after(download);

function notice(message, error = false) {
  $('status').classList.toggle('error', error);
  $('status').textContent = message;
}
function controls() {
  $('take').disabled = $('choose').disabled = busy || pages.length >= maxPages;
  $('save').disabled = busy || !pages.length;
  $('share').disabled = busy || !prepared;
  $('share').hidden = !prepared || !navigator.canShare?.({ files: [prepared.file] });
}
function clearPrepared() {
  if (prepared) URL.revokeObjectURL(prepared.url);
  prepared = null;
  download.hidden = true;
  download.removeAttribute('href');
}
function draw(page, canvas, limit) {
  const g = geometry(page.image.width, page.image.height, page.turns, page.crop, limit);
  canvas.width = g.w;
  canvas.height = g.h;
  const ctx = canvas.getContext('2d', { alpha: false });
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, g.w, g.h);
  ctx.scale(g.scale, g.scale);
  ctx.translate(g.fullWidth / 2 - g.x, g.fullHeight / 2 - g.y);
  ctx.rotate(page.turns * Math.PI / 2);
  ctx.drawImage(page.image, -page.image.width / 2, -page.image.height / 2);
}
function redraw(focus) {
  $('count').textContent = pages.length + (pages.length === 1 ? ' page' : ' pages');
  $('empty').hidden = !!pages.length;
  const fragment = document.createDocumentFragment();
  for (const [index, page] of pages.entries()) {
    const row = $('page').content.firstElementChild.cloneNode(true);
    row.dataset.id = page.id;
    row.querySelector('h3').textContent = 'Page ' + (index + 1);
    draw(page, row.querySelector('canvas'), 180);
    row.querySelector('details').open = page.cropOpen;
    row.querySelector('details').addEventListener('toggle', e => { page.cropOpen = e.target.open; });
    for (const slider of row.querySelectorAll('input[data-edge]')) slider.value = page.crop[slider.dataset.edge];
    for (const button of row.querySelectorAll('[data-action]')) {
      const action = button.dataset.action;
      if (action === 'up' || action === 'down') button.setAttribute('aria-label', button.title + ': page ' + (index + 1));
      const valid = action !== 'up' || index > 0;
      const canMove = action !== 'down' || index < pages.length - 1;
      button.disabled = busy || !valid || !canMove;
    }
    for (const slider of row.querySelectorAll('input[data-edge]')) slider.disabled = busy;
    fragment.append(row);
  }
  $('pages').replaceChildren(fragment);
  controls();
  if (focus) {
    const row = [...$('pages').children].find(item => item.dataset.id === focus.id);
    const button = row?.querySelector('[data-action=' + focus.action + ']:not(:disabled)');
    (button || row?.querySelector('[data-action=rotate]') || $('choose')).focus();
  }
}
function canvasBlob(canvas, quality) {
  return new Promise((resolve, reject) => canvas.toBlob(blob => {
    if (blob?.type === 'image/jpeg') resolve(blob);
    else reject(new Error('Could not encode the image.'));
  }, 'image/jpeg', quality));
}
async function decode(blob) {
  const url = URL.createObjectURL(blob);
  try {
    const image = new Image();
    await new Promise((resolve, reject) => {
      image.onload = resolve;
      image.onerror = reject;
      image.src = url;
    });
    const ratio = Math.min(1, maximumEdge / Math.max(image.naturalWidth, image.naturalHeight));
    const canvas = document.createElement('canvas');
    canvas.width = Math.max(1, Math.round(image.naturalWidth * ratio));
    canvas.height = Math.max(1, Math.round(image.naturalHeight * ratio));
    const context = canvas.getContext('2d', { alpha: false });
    context.fillStyle = '#fff';
    context.fillRect(0, 0, canvas.width, canvas.height);
    context.drawImage(image, 0, 0, canvas.width, canvas.height);
    const jpeg = await canvasBlob(canvas, 0.9);
    canvas.width = canvas.height = 1;
    return createImageBitmap(jpeg);
  } finally { URL.revokeObjectURL(url); }
}

async function add(files) {
  if (busy || !files.length) return;
  busy = true;
  redraw();
  const available = maxPages - pages.length;
  let failures = 0, added = 0;
  for (const file of files.slice(0, available)) {
    if (file.size > maxFile || (file.type && !file.type.startsWith('image/'))) { failures += 1; continue; }
    try {
      const image = await decode(file);
      pages.push({ id: crypto.randomUUID(), image, turns: 0, crop: emptyCrop(), cropOpen: false });
      added += 1;
    } catch { failures += 1; }
  }
  if (added) clearPrepared();
  busy = false;
  redraw();
  const skipped = failures ? ' Could not read ' + failures + ' image(s). Try JPEG or PNG under 20 MB.' : '';
  const limited = files.length > available ? ' The limit is ' + maxPages + ' pages.' : '';
  notice((added ? 'Added ' + added + ' page(s).' : 'No pages added.') + skipped + limited, failures > 0);
}

$('take').addEventListener('click', () => $('camera').click());
$('choose').addEventListener('click', () => $('files').click());
for (const id of ['camera','files']) $(id).addEventListener('change', e => {
  const files = Array.from(e.target.files || []);
  e.target.value = '';
  void add(files);
});
$('pages').addEventListener('click', e => {
  const button = e.target.closest('[data-action]');
  if (!button || busy) return;
  const id = button.closest('[data-id]').dataset.id;
  const index = pages.findIndex(page => page.id === id);
  const page = pages[index];
  const action = button.dataset.action;
  if (action === 'rotate') {
    page.turns = (page.turns + 1) % 4;
    const { top, right, bottom, left } = page.crop;
    page.crop = { top: left, right: top, bottom: right, left: bottom };
  }
  if (action === 'up' || action === 'down') pages = moved(pages, index, action === 'up' ? -1 : 1);
  if (action === 'remove') {
    page.image.close();
    pages.splice(index, 1);
  }
  clearPrepared();
  redraw({ id, action });
});
$('pages').addEventListener('input', e => {
  const slider = e.target.closest('[data-edge]');
  if (!slider || busy) return;
  const row = slider.closest('[data-id]');
  const page = pages.find(item => item.id === row.dataset.id);
  page.crop[slider.dataset.edge] = Number(slider.value);
  draw(page, row.querySelector('canvas'), 180);
  clearPrepared();
  controls();
});
$('filename').addEventListener('input', () => { clearPrepared(); controls(); });

$('save').addEventListener('click', async () => {
  if (busy || !pages.length) return;
  busy = true;
  $('filename').disabled = true;
  redraw();
  clearPrepared();
  notice('Preparing PDF…');
  try {
    const canvas = document.createElement('canvas');
    const pdfPages = [];
    for (const page of pages) {
      draw(page, canvas, maximumEdge);
      const blob = await canvasBlob(canvas, 0.85);
      pdfPages.push({ width: canvas.width, height: canvas.height, bytes: new Uint8Array(await blob.arrayBuffer()) });
    }
    canvas.width = canvas.height = 1;
    const pdf = createPdf(pdfPages);
    const file = new File([pdf], pdfName($('filename').value), { type: pdf.type });
    prepared = { file, url: URL.createObjectURL(file) };
    download.href = prepared.url;
    download.download = file.name;
    download.hidden = false;
    download.click();
    notice('PDF ready. Use the download link if it did not open.');
  } catch { notice('Could not create the PDF. Try fewer or smaller pages.', true); }
  finally { busy = false; $('filename').disabled = false; redraw(); }
});
$('share').addEventListener('click', async () => {
  if (!prepared) return;
  try { await navigator.share({ files: [prepared.file] }); }
  catch (error) { if (error.name !== 'AbortError') notice('Sharing failed. You can still download the PDF.', true); }
});
if ('serviceWorker' in navigator) {
  navigator.serviceWorker.register('./sw.js').catch(() => notice('Offline setup is unavailable. You can still scan while this page is open.'));
}
redraw();
