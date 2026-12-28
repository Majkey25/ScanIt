import { tryBlood } from './paper.mjs';

const textEncoder = new TextEncoder();
const a4 = [595.28, 841.89];
export const emptyCrop = () => ({ top: 0, right: 0, bottom: 0, left: 0 });
export function moved(items, index, step) {
  const next = index + step;
  if (index < 0 || index >= items.length || next < 0 || next >= items.length) return items;
  const result = items.slice();
  [result[index], result[next]] = [result[next], result[index]];
  return result;
}
export function geometry(width, height, turns, crop, limit) {
  const [fullWidth, fullHeight] = turns % 2 ? [height, width] : [width, height];
  const cw = fullWidth * (1 - (crop.left + crop.right) / 100);
  const ch = fullHeight * (1 - (crop.top + crop.bottom) / 100);
  const scale = Math.min(1, limit / Math.max(cw, ch));
  return { fullWidth, fullHeight, x: fullWidth * crop.left / 100, y: fullHeight * crop.top / 100,
    w: Math.max(1, Math.round(cw * scale)), h: Math.max(1, Math.round(ch * scale)), scale };
}
export function pdfName(value) {
  const cleaned = value.replace(/\.pdf$/i, '').replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').trim().replace(/\.+$/, '');
  return (cleaned || 'ScanGlint') + '.pdf';
}
export async function createPdf(pages, paper = 'a4') {
  if (!['a4', 'letter', 'fit'].includes(paper)) throw new RangeError('Unknown paper size.');
  const sheet = paper === 'letter' ? [612, 792] : a4;
  if (pages.length === 0) throw new RangeError('PDF requires at least one page.');
  const chunks = [];
  let length = 0;
  const offsets = [0];
  const byteLength = chunk => chunk instanceof Blob ? chunk.size : chunk.byteLength;
  const add = value => {
    const bytes = typeof value === 'string' ? textEncoder.encode(value) : value;
    chunks.push(bytes);
    length += byteLength(bytes);
  };
  const object = (number, fn) => {
    offsets[number] = length;
    add(number + ' 0 obj\n');
    fn();
    add('\nendobj\n');
  };
  const stream = (dict, bytes) => {
    add('<< ' + dict + ' /Length ' + byteLength(bytes) + ' >>\nstream\n');
    add(bytes);
    add('\nendstream');
  };
  const scalar = value => value.toFixed(3);
  add('%PDF-1.4\n');
  add(Uint8Array.of(37, 226, 227, 207, 211, 10));
  object(1, () => add('<< /Type /Catalog /Pages 2 0 R >>'));
  object(2, () => add('<< /Type /Pages /Count ' + pages.length + ' /Kids [' +
    pages.map((_, i) => (3 + 3 * i) + ' 0 R').join(' ') + '] >>'));
  for (const [i, { width, height, jpeg }] of pages.entries()) {
    // Keep the encoded page in its Blob. Only its JPEG signature needs a JS buffer.
    const header = jpeg instanceof Blob ? new Uint8Array(await jpeg.slice(0, 2).arrayBuffer()) : null;
    if (!Number.isInteger(width) || !Number.isInteger(height) || width < 1 || height < 1 ||
        !header || header[0] !== 255 || header[1] !== 216) {
      throw new TypeError('Expected a JPEG page and positive pixel dimensions.');
    }
    const id = 3 + 3 * i;
    const [paperW, paperH] = paper === 'fit'
      ? [width * 0.5, height * 0.5]
      : width > height ? [...sheet].reverse() : sheet;
    const scale = paper === 'fit' ? 0.5 : Math.min((paperW - 32) / width, (paperH - 32) / height);
    const w = width * scale, h = height * scale;
    const x = (paperW - w) / 2, y = (paperH - h) / 2;
    object(id, () => add('<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ' + paperW + ' ' + paperH +
      '] /Resources << /XObject << /Im0 ' + (id + 1) + ' 0 R >> >> /Contents ' + (id + 2) + ' 0 R >>'));
    object(id + 1, () => stream('/Type /XObject /Subtype /Image /Width ' + width + ' /Height ' + height +
      ' /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode', jpeg));
    const commands = textEncoder.encode('q\n' + [w, 0, 0, h, x, y].map(scalar).join(' ') + ' cm\n/Im0 Do\nQ\n');
    object(id + 2, () => stream('', commands));
  }
  const start = length;
  add('xref\n0 ' + offsets.length + '\n0000000000 65535 f \n');
  for (const offset of offsets.slice(1)) add(String(offset).padStart(10, '0') + ' 00000 n \n');
  add('trailer\n<< /Size ' + offsets.length + ' /Root 1 0 R >>\nstartxref\n' + start + '\n%%EOF\n');
  return new Blob(chunks, { type: 'application/pdf' });
}

export function cleanPixels(data, mode) {
  if (!tryBlood(data, mode)) cleanPixelsJs(data, mode);
}

export function cleanPixelsJs(data, mode) {
  if (!['clean','mono'].includes(mode)) return;
  let white = 0;
  if (mode === 'clean') {
    const histogram = new Uint32Array(256);
    const threshold = Math.ceil(data.length / 4 * 0.2);
    for (let i=0; i<data.length; i+=4) {
      histogram[(54*data[i]+183*data[i+1]+19*data[i+2]+128) >>> 8]++;
    }
    let count = 0;
    for (white=255; white>=155; white--) {
      count += histogram[white];
      if (count >= threshold) break;
    }
  }
  const table = new Uint8Array(256);
  for (let grey=0; grey<256; grey++) {
    table[grey] = mode === 'mono' ? (grey < 164 ? 0 : 255) :
      Math.min(255, Math.max(0, Math.round(255*(grey-25)/(white-25))));
  }
  for (let i=0; i<data.length; i+=4) {
    const result = table[(54*data[i]+183*data[i+1]+19*data[i+2]+128) >>> 8];
    data[i] = data[i+1] = data[i+2] = result;
  }
}
