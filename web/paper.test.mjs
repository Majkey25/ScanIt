import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { cleanPixels, cleanPixelsJs } from '../docs/app/document.mjs';
import { tryBlood } from '../docs/app/paper.mjs';
import binary from '../docs/app/paper-bytes.mjs';

// Keep the original arithmetic as an independent oracle for both optimized paths.
function reference(input, mode) {
  const output = input.slice();
  const luma = i => Math.round((54 * input[i] + 183 * input[i + 1] + 19 * input[i + 2]) / 256);
  const histogram = new Uint32Array(256);
  for (let i = 0; i < input.length; i += 4) histogram[luma(i)]++;
  let white = 255, count = 0;
  for (; white >= 155; white--) {
    count += histogram[white];
    if (count >= Math.ceil(input.length / 4 * .2)) break;
  }
  for (let i = 0; i < input.length; i += 4) {
    const gray = luma(i);
    const result = mode === 'mono' ? (gray < 164 ? 0 : 255) :
      Math.round(255 * (gray - 25) / (white - 25));
    output[i] = output[i + 1] = output[i + 2] = result;
  }
  return output;
}

function compare(input, mode) {
  const expected = reference(input, mode);
  const wasm = input.slice(), js = input.slice();
  assert.equal(tryBlood(wasm, mode), true);
  cleanPixelsJs(js, mode);
  assert.deepEqual(wasm, expected);
  assert.deepEqual(js, expected);
}

test('the shipped module has no imports and both engines match every white point', () => {
  const module = new WebAssembly.Module(Buffer.from(binary, 'base64'));
  assert.deepEqual(WebAssembly.Module.imports(module), []);
  const page = new Uint8ClampedArray(1281 * 4);
  for (let i = 0; i < 256; i++) page.fill(i, i * 4, i * 4 + 4);
  for (let white = 0; white <= 255; white++) {
    page.fill(white, 256 * 4);
    compare(page, 'clean');
  }
  compare(page, 'mono');
});

test('partial alpha and odd page sizes match as the Wasm heap grows', () => {
  let seed = 42;
  for (const n of [1, 2, 5, 6, 331, 495 * 700, 1273 * 1800, 7]) {
    const data = new Uint8ClampedArray(n * 4);
    for (let i = 0; i < data.length; i++) {
      seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
      data[i] = seed >>> 24;
    }
    for (const mode of ['clean', 'mono']) compare(data, mode);
    const original = data.slice();
    cleanPixels(data, 'original');
    assert.deepEqual(data, original);
  }
});

test('no WebAssembly support still allows local filtering', () => {
  const app = new URL('../docs/app/document.mjs', import.meta.url);
  execFileSync(process.execPath, ['--input-type=module', '-e', `
    globalThis.WebAssembly = undefined;
    const { cleanPixels } = await import(${JSON.stringify(app.href)});
    const a = new Uint8ClampedArray([68, 68, 68, 82]);
    cleanPixels(a, 'clean');
    if (a.toString() !== '85,85,85,82') process.exit(1);
  `]);
});
