import { cleanPixels, createPdf, emptyCrop, geometry, moved, pdfName } from './document.mjs';
import { recentScans, loadScan, deleteScan } from './library.mjs';
import { maxFile, maxPages, settings, createDraft, readDraft } from './draft.mjs';

const $ = id => document.getElementById(id);
const presets = { standard: [1800, .85], compact: [1200, .73], high: [1800, .94] };
const sliders = document.querySelectorAll('[data-edge]');
const filters = document.querySelectorAll('[data-filter]');
const fresh = () => ({ turns: 0, crop: emptyCrop(), filter: 'original' });
let pages = [];
let active;
let busy = false;
let prepared;
let previewReady = false;

function notice(message, error = false, target = 'status') {
  $(target).classList.toggle('error', error);
  $(target).textContent = message;
}
function controls() {
  for (const element of document.querySelectorAll('button, input, select')) element.disabled = busy;
  $('take').disabled = $('choose').disabled = busy || pages.length >= maxPages;
  $('save').disabled = busy || !pages.length;
  $('up').disabled = busy || active === pages[0];
  $('down').disabled = busy || active === pages.at(-1);
  $('all').disabled = busy || pages.length < 2;
}
function working(value) {
  busy = value;
  $('workspace').setAttribute('aria-busy', String(busy));
  controls();
}
function invalidate() {
  if (prepared) URL.revokeObjectURL(prepared.url);
  prepared = null;
  $('ready').hidden = true;
  $('save').hidden = false;
  $('download').removeAttribute('href');
  notice('', false, 'result');
}
function release(canvas) {
  canvas.width = canvas.height = 1;
}
function context(canvas, w, h) {
  canvas.width = w;
  canvas.height = h;
  const ctx = canvas.getContext('2d', { alpha: false });
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, w, h);
  return ctx;
}
function draw(page, image, canvas, limit) {
  const w = image.naturalWidth || image.width, h = image.naturalHeight || image.height;
  const g = geometry(w, h, page.turns, page.crop, limit);
  const ctx = context(canvas, g.w, g.h);
  ctx.scale(g.scale, g.scale);
  ctx.translate(g.fullWidth / 2 - g.x, g.fullHeight / 2 - g.y);
  ctx.rotate(page.turns * Math.PI / 2);
  ctx.drawImage(image, -w / 2, -h / 2, w, h);
  if (page.filter !== 'original') {
    const pixels = ctx.getImageData(0, 0, g.w, g.h);
    cleanPixels(pixels.data, page.filter);
    ctx.putImageData(pixels, 0, 0);
  }
}
function canvasBlob(canvas, quality) {
  return new Promise((resolve, reject) => canvas.toBlob(blob => {
    if (blob?.type === 'image/jpeg') resolve(blob);
    else reject(new Error('Could not encode the image.'));
  }, 'image/jpeg', quality));
}

async function withImage(blob, use) {
  if (!(blob instanceof Blob) || !blob.size || blob.size > maxFile ||
      (blob.type && !/^image\/(jpeg|png|heic|heif|webp|avif|gif|bmp)$/i.test(blob.type))) {
    throw new TypeError('Expected a photo.');
  }
  const image = new Image();
  const url = URL.createObjectURL(blob);
  try {
    await new Promise((resolve, reject) => {
      image.onload = resolve;
      image.onerror = reject;
      image.src = url;
    });
    if (!image.naturalWidth || !image.naturalHeight) throw new RangeError('Empty image.');
    return await use(image);
  } finally {
    URL.revokeObjectURL(url);
    image.removeAttribute('src');
  }
}

// Only compressed, normalized pages and small previews survive between operations.
// Re-encode external drafts too. Never pass user-supplied bytes directly to the PDF writer.
async function decode(blob, edits = fresh()) {
  return withImage(blob, async image => {
    const full = document.createElement('canvas');
    const preview = document.createElement('canvas');
    try {
      draw(fresh(), image, full, 1800);
      const source = await canvasBlob(full, .94);
      draw(fresh(), full, preview, 700);
      const thumb = document.createElement('button');
      thumb.className = 'thumb';
      thumb.append(document.createElement('canvas'), document.createElement('span'));
      const page = { ...edits, preview, source, width: full.width, height: full.height, thumb };
      thumb.onclick = () => { active = page; render(); };
      thumbnail(page);
      return page;
    } catch (error) {
      release(preview);
      throw error;
    } finally { release(full); }
  });
}
function thumbnail(page) {
  draw(page, page.preview, page.thumb.firstChild, 140);
}
function discard(page) {
  release(page.preview);
  release(page.thumb.firstChild);
  page.thumb.remove();
}
function render({ orderOnly = false } = {}) {
  if (!orderOnly) previewReady = false;
  document.body.classList.toggle('editing', !!active);
  $('intro').hidden = $('help').hidden = !!active;
  $('workspace').hidden = !active;
  controls();
  if (!active) {
    release($('large'));
    return;
  }
  $('count').textContent = 'Page ' + (pages.indexOf(active) + 1) + ' of ' + pages.length;
  for (const [index, page] of pages.entries()) {
    const { thumb } = page;
    if ($('pages').children[index] !== thumb) $('pages').insertBefore(thumb, $('pages').children[index] ?? null);
    thumb.lastChild.textContent = index + 1;
    thumb.setAttribute('aria-pressed', String(page === active));
    thumb.setAttribute('aria-label', 'Preview page ' + (index + 1));
  }
  const strip = $('pages');
  const left = active.thumb.getBoundingClientRect().left - strip.getBoundingClientRect().left;
  if (left < 0 || left + active.thumb.offsetWidth > strip.clientWidth) strip.scrollLeft += left - 12;
  for (const button of filters) button.setAttribute('aria-pressed', String(button.dataset.filter === active.filter));
  for (const slider of sliders) {
    slider.value = active.crop[slider.dataset.edge];
    slider.previousElementSibling.textContent = slider.value + '%';
    slider.setAttribute('aria-valuetext', slider.value + '%');
  }
  if (!previewReady) {
    draw(active, active.preview, $('large'), 700);
    previewReady = true;
  }
}
function changed() {
  // An edit changes the preview even if drawing its thumbnail fails.
  previewReady = false;
  invalidate();
  notice('');
  if (active) thumbnail(active);
  render();
}
async function add(files) {
  if (busy || !files.length) return;
  working(true);
  const available = maxPages - pages.length;
  let failures = 0;
  try {
    for (const file of files.slice(0, available)) {
      notice('Reading image ' + (pages.length + 1) + '…');
      try {
        active = await decode(file);
        pages.push(active);
        invalidate();
      } catch { failures++; }
    }
  } finally {
    working(false);
    render();
  }
  const skipped = failures ? 'Could not read ' + failures + ' image(s). Try JPEG or PNG under 20 MiB. ' : '';
  const limited = files.length > available ? 'The limit is 16 pages.' : '';
  notice(skipped + limited, Boolean(failures || limited));
}

$('large').addEventListener('contextrestored', () => { previewReady = false; });
$('take').onclick = () => $('camera').click();
$('choose').onclick = () => $('files').click();
for (const id of ['camera', 'files']) $(id).onchange = e => {
  const files = Array.from(e.target.files || []);
  e.target.value = '';
  void add(files);
};
$('rotate').onclick = () => {
  active.turns = (active.turns + 1) % 4;
  const { top, right, bottom, left } = active.crop;
  active.crop = { top: left, right: top, bottom: right, left: bottom };
  changed();
};
for (const id of ['up', 'down']) $(id).onclick = () => {
  pages = moved(pages, pages.indexOf(active), id === 'up' ? -1 : 1);
  invalidate();
  render({ orderOnly: true });
  if ($(id).disabled) active.thumb.focus();
};
$('remove').onclick = () => {
  const index = pages.indexOf(active);
  if (!confirm('Remove page ' + (index + 1) + ' from this scan?')) return;
  discard(active);
  pages.splice(index, 1);
  active = pages[index] ?? pages.at(-1);
  invalidate();
  render();
  (active?.thumb ?? $('choose')).focus();
};
$('reset').onclick = () => { Object.assign(active, fresh()); changed(); };
for (const slider of sliders) slider.oninput = () => {
  active.crop[slider.dataset.edge] = Number(slider.value);
  changed();
};
for (const id of ['filename', 'quality', 'paper']) $(id).oninput = invalidate;
for (const button of filters) button.onclick = () => {
  active.filter = button.dataset.filter;
  changed();
};
$('all').onclick = () => {
  for (const page of pages) {
    if (page.filter === active.filter) continue;
    page.filter = active.filter;
    thumbnail(page);
  }
  invalidate();
  notice('Filter applied to all pages.');
};
function reset() {
  for (const page of pages) discard(page);
  pages = [];
  active = undefined;
  invalidate();
  $('filename').value = 'ScanGlint';
  $('paper').value = 'a4';
  $('quality').value = 'standard';
  $('crop').open = false;
}
$('new').onclick = () => {
  if (!confirm('Discard this scan and start again?')) return;
  reset();
  render();
  notice('');
  $('take').focus();
};

async function restore(read) {
  if (busy || (pages.length && !confirm('Replace your current scan with the saved copy?'))) return;
  working(true);
  const decoded = [];
  try {
    const scan = await read();
    if (!Array.isArray(scan.pages) || !scan.pages.length || scan.pages.length > maxPages ||
        typeof scan.name !== 'string' || typeof scan.quality !== 'string' ||
        !Object.hasOwn(presets, scan.quality)) throw new TypeError('Invalid draft.');
    for (const page of scan.pages) decoded.push(await decode(page.source, settings(page)));
    reset();
    pages = decoded;
    active = pages[0];
    $('filename').value = scan.name.slice(0, 80);
    $('quality').value = scan.quality;
    $('paper').value = ['letter', 'fit'].includes(scan.paper) ? scan.paper : 'a4';
    notice('Saved scan opened.');
    $('legacy').open = false;
  } catch {
    decoded.forEach(discard);
    notice('Could not read the scan. Use a valid ScanGlint draft.', true);
    if (active) notice('The draft did not open. Your scan is unchanged.', true, 'result');
  } finally { working(false); render(); }
}
$('open').onclick = $('replace').onclick = () => $('draft').click();
$('draft').onchange = e => {
  const file = e.target.files[0];
  e.target.value = '';
  if (file) void restore(() => readDraft(file));
};
$('keep').onclick = () => {
  try {
    const name = $('filename').value;
    const draft = createDraft(name, $('quality').value, $('paper').value, pages);
    const link = document.createElement('a');
    link.download = pdfName(name).slice(0, -4) + '.seliascan';
    link.href = URL.createObjectURL(draft);
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 30000);
  } catch { notice('Could not save this draft. Try exporting a PDF.', true, 'result'); }
};
$('lookup').onclick = refreshLibrary;
async function refreshLibrary() {
  try {
    const records = await recentScans();
    $('library-empty').textContent = records.length ? '' : 'No older scans found in this browser.';
    const fragment = document.createDocumentFragment();
    for (const scan of records) {
      const li = document.createElement('li');
      const open = document.createElement('button');
      open.className = 'open-saved';
      const detail = document.createElement('small');
      detail.textContent = scan.pageCount + (scan.pageCount === 1 ? ' page' : ' pages') +
        ' · ' + new Date(scan.updated).toLocaleDateString();
      open.append(scan.name, detail);
      open.onclick = () => restore(() => loadScan(scan.id));
      const remove = document.createElement('button');
      remove.textContent = 'Delete';
      remove.setAttribute('aria-label', 'Delete saved scan ' + scan.name);
      remove.onclick = async () => {
        if (busy || !confirm('Delete stored copy of “' + scan.name + '”?')) return;
        try {
          await deleteScan(scan.id);
          await refreshLibrary();
          notice('Saved copy deleted.');
        } catch { notice('Could not delete the saved scan.', true); }
      };
      li.append(open, remove);
      fragment.append(li);
    }
    $('recent').replaceChildren(fragment);
    controls();
  } catch { $('library-empty').textContent = 'Local library unavailable. You can still scan and create PDFs.'; }
}

async function exportPage(page, preset) {
  const [edge, quality] = presets[preset];
  if (preset === 'high' && !page.turns && page.filter === 'original' && !Object.values(page.crop).some(Boolean)) {
    return { width: page.width, height: page.height, jpeg: page.source };
  }
  return withImage(page.source, async image => {
    const canvas = document.createElement('canvas');
    try {
      draw(page, image, canvas, edge);
      return { width: canvas.width, height: canvas.height, jpeg: await canvasBlob(canvas, quality) };
    } finally { release(canvas); }
  });
}
$('save').onclick = async () => {
  if (busy || !pages.length) return;
  working(true);
  invalidate();
  try {
    const pdfPages = [];
    for (const page of pages) {
      notice('Preparing ' + (pdfPages.length + 1) + ' of ' + pages.length + '…', false, 'result');
      pdfPages.push(await exportPage(page, $('quality').value));
    }
    const pdf = await createPdf(pdfPages, $('paper').value);
    const file = new File([pdf], pdfName($('filename').value), { type: pdf.type });
    prepared = { file, url: URL.createObjectURL(file) };
    $('download').href = prepared.url;
    $('download').download = file.name;
    $('share').hidden = true;
    try { $('share').hidden = !(navigator.share && navigator.canShare?.({ files: [file] })); }
    catch { /* The download remains available when the share API is restricted. */ }
    $('size').textContent = file.name + ' · ' + Math.ceil(file.size / 1024) + ' KiB';
    $('save').hidden = true;
    $('ready').hidden = false;
    notice('', false, 'result');
    $('download').focus();
  } catch {
    invalidate();
    notice('Could not create the PDF. Try smaller pages or a lower quality.', true, 'result');
  } finally { working(false); }
};
$('share').onclick = async () => {
  if (!prepared) return;
  try { await navigator.share({ files: [prepared.file] }); }
  catch (error) {
    if (error.name !== 'AbortError') notice('Sharing failed. You can still download the PDF.', true, 'result');
  }
};
if ('serviceWorker' in navigator) {
  navigator.serviceWorker.register('./sw.js').catch(() => notice('Offline setup unavailable. You can still scan in this tab.'));
}
render();
