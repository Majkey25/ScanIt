import test from 'node:test';
import assert from 'node:assert/strict';
import { cleanPixels, createPdf, emptyCrop, geometry, moved, pdfName } from '../docs/app/document.mjs';

test('move and rotation/crop leave the expected page bounds', () => {
  const pages = ['first', 'second', 'third'];
  assert.equal(moved(pages, 0, -1), pages);
  assert.deepEqual(moved(pages, 2, -1), ['first', 'third', 'second']);
  assert.deepEqual(pages, ['first', 'second', 'third']);
  assert.deepEqual(geometry(120, 80, 1, { ...emptyCrop(), left: 25 }, 180), {
    fullWidth: 80, fullHeight: 120, x: 20, y: 0, w: 60, h: 120, scale: 1
  });
  assert.equal(geometry(4200, 2400, 0, emptyCrop(), 1800).w, 1800);
});
test('filename sanitation preserves readable Unicode and one extension', () => {
  assert.equal(pdfName('Příloha/Účet.PDF'), 'Příloha_Účet.pdf');
  assert.equal(pdfName('...'), 'ScanGlint.pdf');
});
test('PDF emits ordered image pages and byte offsets that resolve independently', async () => {
  const jpeg = new Blob([Uint8Array.of(255, 216, 0, 188, 255, 217)]);
  const pdf = await createPdf([{ width: 100, height: 200, jpeg }, { width: 200, height: 100, jpeg }]);
  assert.equal(pdf.type, 'application/pdf');
  const body = Buffer.from(await pdf.arrayBuffer()).toString('latin1');
  assert.match(body, /\/Count 2 \/Kids \[3 0 R 6 0 R\]/);
  assert.match(body, /\/MediaBox \[0 0 595.28 841.89\]/);
  assert.match(body, /\/MediaBox \[0 0 841.89 595.28\]/);
  const start = Number(body.match(/startxref\n(\d+)/)[1]);
  assert.equal(body.slice(start, start + 4), 'xref');
  const entries = body.slice(start).split('\n').slice(3, 11);
  for (const [i, entry] of entries.entries()) {
    const offset = Number(entry.slice(0, 10));
    assert.equal(body.slice(offset, offset + 7), (i + 1) + ' 0 obj');
  }
  await assert.rejects(createPdf([]), RangeError);
  await assert.rejects(createPdf([{ width: 0, height: 1, jpeg }]), TypeError);
});

test('PDF checks only the JPEG prefix and preserves each binary stream', async () => {
  class Page extends Blob {
    arrayBuffer() { assert.fail('Full page read'); }
    slice(start, end) {
      assert.deepEqual([start, end], [0, 2]);
      return super.slice(start, end);
    }
  }
  const bytes = Uint8Array.of(255, 216, 0, 188, 255, 217);
  const page = { width: 100, height: 200, jpeg: new Page([bytes]) };
  const pdf = await createPdf([page]);
  const body = Buffer.from(await pdf.arrayBuffer());
  assert.ok(body.includes(Buffer.concat([Buffer.from('/Length 6 >>\nstream\n'), bytes, Buffer.from('\nendstream')])));
  for (const invalid of [[], [255], [255, 218]]) {
    const jpeg = new Page([Uint8Array.from(invalid)], { type: 'image/jpeg' });
    await assert.rejects(createPdf([{ ...page, jpeg }]), TypeError);
  }
});

test('cleanup tones boost light paper and keep dark marks; original is unchanged', () => {
  const data = new Uint8ClampedArray([6,6,6,255,200,200,200,155,219,219,219,255,255,255,255,255]);
  const original = data.slice();
  cleanPixels(data,'original');
  assert.deepEqual(data,original);
  cleanPixels(data,'mono');
  assert.deepEqual([...data],[0,0,0,255,255,255,255,155,255,255,255,255,255,255,255,255]);
  cleanPixels(original,'clean');
  assert.equal(original[0],0);
  assert.ok(original[4] < original[8] && original[8] < original[12]);
  assert.equal(original[7],155);
});
