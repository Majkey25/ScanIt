import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { cleanPixels as original } from './paper-reference.mjs';
import { cleanPixelsJs } from '../docs/app/document.mjs';
import { tryBlood } from '../docs/app/paper.mjs';

const filters = [original, cleanPixelsJs, tryBlood];
const orders = [[0, 1, 2], [2, 1, 0], [1, 2, 0], [0, 2, 1], [2, 0, 1], [1, 0, 2]];
const flow = [[99, 140], [495, 700], [1273, 1800]];

function page(w, h) {
  const data = new Uint8ClampedArray(w * h * 4);
  let seed = 137;
  for (let i = 0; i < w * h; i++) {
    const x = i % w, y = Math.floor(i / w);
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    const ink = y % 38 < 15 && x % 19 < 9 && x > w * .08 && x < w * .9;
    const v = (ink ? 30 : 247) - 54 * x / w + 12 * (seed >>> 24) / 255;
    data[4*i] = v;
    data[4*i+1] = v + 3;
    data[4*i+2] = v - 7;
    data[4*i+3] = 255;
  }
  return { input: data, output: filters.map(() => new Uint8ClampedArray(data.length)) };
}

function measure({ input, output }, mode, order) {
  const times = [];
  for (const index of order) {
    const filter = filters[index], data = output[index];
    data.set(input);
    const start = performance.now();
    const ok = filter(data, mode);
    times[index] = performance.now() - start;
    if (filter === tryBlood) assert.equal(ok, true);
  }
  assert.deepEqual(output[0], output[1]);
  assert.deepEqual(output[0], output[2]);
  return times;
}

function report(label, runs) {
  const times = filters.map((_, i) => {
    const values = runs.map(run => run[i]).sort((a, b) => a - b);
    const middle = values.length / 2;
    return ((values[middle - 1] + values[middle]) / 2).toFixed(3);
  });
  const wins = runs.filter(([, js, wasm]) => wasm < js).length;
  console.log(label, times.join(' / '), 'ms, Wasm faster than JS in', wins + '/' + runs.length);
}

if (process.argv[2] === '--cold') {
  const order = orders[Number(process.argv[4])];
  const runs = flow.map(([w, h]) => measure(page(w, h), process.argv[3], order));
  console.log(JSON.stringify(runs));
} else {
  console.log(process.version, 'median original / JS / Wasm, including Wasm copies and clearing');
  for (const mode of ['clean', 'mono']) {
    // One fresh process per permutation. The app renders a thumbnail and preview before export.
    const runs = orders.map((_, i) => JSON.parse(execFileSync(process.execPath,
      [process.argv[1], '--cold', mode, String(i)], { encoding: 'utf8' })));
    report(mode + ' cold thumbnail', runs.map(run => run[0]));
    report(mode + ' cold through export', runs.map(run =>
      filters.map((_, i) => run.reduce((sum, stage) => sum + stage[i], 0))));
    for (const [w, h] of [...flow, [720, 480], [848, 1200], [1800, 1800]]) {
      const input = page(w, h);
      const warm = Array.from({ length: 18 }, (_, i) => measure(input, mode, orders[i % orders.length]));
      report(mode + ' warm ' + w + 'x' + h, warm.slice(6));
    }
  }
}
