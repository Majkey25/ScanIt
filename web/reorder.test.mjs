import test from 'node:test';
import assert from 'node:assert/strict';
import { setImmediate } from 'node:timers/promises';

test('moving a page reuses only a successfully drawn preview', async t => {
  // Exercise the app's click handlers without a browser or an image codec.
  const elements = new Map();
  function get(id) {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
  }
  class Element extends EventTarget {
    classList = { toggle() {} };
    children = [];
    draws = 0;
    append(canvas, label) { this.firstChild = canvas; this.lastChild = label; }
    insertBefore(child, next) {
      this.children = this.children.filter(item => item !== child);
      this.children.splice(next ? this.children.indexOf(next) : this.children.length, 0, child);
    }
    getBoundingClientRect() { return { left: 0 }; }
    setAttribute() {}
    removeAttribute() {}
    focus() {}
    toBlob(done) { done(new Blob(['page'], { type: 'image/jpeg' })); }
    getContext() { return this; }
    fillRect() {}
    scale() {}
    translate() {}
    rotate() {}
    drawImage() { this.draws++; }
    getImageData() { return { data: new Uint8ClampedArray(this.width * this.height * 4) }; }
    putImageData() {}
  }
  const mono = Object.assign(new Element(), { dataset: { filter: 'mono' } });
  globalThis.document = {
    body: new Element(), getElementById: get, createElement: () => new Element(),
    querySelectorAll: selector => selector === '[data-filter]' ? [mono] : []
  };
  globalThis.Image = class extends Element {
    naturalWidth = 12;
    naturalHeight = 8;
    set src(value) { this.onload(); }
  };
  t.after(() => { delete globalThis.document; delete globalThis.Image; });
  await import('../docs/app/app.mjs');
  const file = new Blob(['photo'], { type: 'image/png' });
  get('files').onchange({ target: { files: [file, file] } });
  await setImmediate();

  const [first, second] = get('pages').children;
  const preview = get('large');
  first.onclick();
  const reads = t.mock.method(preview, 'getImageData');
  mono.onclick();
  assert.equal(reads.mock.callCount(), 1);
  const initial = preview.draws;
  get('down').onclick();
  assert.equal(get('pages').children[1], first);
  get('up').onclick();
  assert.equal(get('pages').children[0], first);
  assert.equal(preview.draws, initial);
  assert.equal(reads.mock.callCount(), 1);

  for (const [canvas, move] of [[preview, 'down'], [first.firstChild, 'up']]) {
    const failure = t.mock.method(canvas, 'putImageData', () => { throw new Error('draw failed'); });
    assert.throws(() => get('rotate').onclick(), /draw failed/);
    failure.mock.restore();
    const before = preview.draws;
    get(move).onclick();
    assert.equal(preview.draws, before + 1);
  }
  const before = preview.draws;
  second.onclick();
  assert.equal(preview.draws, before + 1);
});
