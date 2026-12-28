import test from 'node:test';
import assert from 'node:assert/strict';
import { createDraft, readDraft, settings } from '../docs/app/draft.mjs';
import { createPdf, emptyCrop } from '../docs/app/document.mjs';

const draftPrefix = 'SeliaScan/1\n';
const page = { source: new Blob([Uint8Array.of(255, 216, 10, 0, 255, 217)]),
  filter: 'mono', turns: 3, crop: { ...emptyCrop(), top: 20 } };

test('portable draft preserves edits, ordered binary pages and Unicode names', async () => {
  const other = { ...page, source: new Blob(['other']), filter: 'original' };
  const draft = createDraft('Účet\n123', 'high', 'letter', [page, other]);
  assert.equal(await draft.slice(0, draftPrefix.length).text(), draftPrefix);
  const scan = await readDraft(draft);
  assert.equal(scan.name, 'Účet\n123');
  assert.equal(scan.quality, 'high');
  assert.equal(scan.paper, 'letter');
  assert.deepEqual(settings(scan.pages[0]), settings(page));
  assert.deepEqual(await scan.pages[0].source.bytes(), await page.source.bytes());
  assert.equal(await scan.pages[1].source.text(), 'other');
  await assert.rejects(readDraft(draft.slice(0, -1)));
  await assert.rejects(readDraft(new Blob([draft, 'extra'])));
});

test('reject invalid drafts before decoding images', async () => {
  const raw = header => new Blob([draftPrefix, JSON.stringify({name:'Note', quality:'high', paper:'a4', ...header}), '\nx']);
  await assert.rejects(readDraft(raw({ pages: [{ ...page, size: -1 }] })));
  await assert.rejects(readDraft(raw({ pages: [{ ...page, size: 1 }], quality: { toString: null } })));
  await assert.rejects(readDraft(new Blob(['not a draft'])));
  await assert.rejects(readDraft(raw({ pages: Array(17).fill({ ...page, size: 1 }) })));
  for (const edit of [{ turns: -1 }, { filter: 'unknown' }, { crop: { ...emptyCrop(), top: 80 } }]) {
    assert.throws(() => settings({ ...page, ...edit }));
  }
});

test('paper choice preserves orientation and fits images without letterboxing', async () => {
  const pages = [{ width: 900, height: 600, jpeg: new Blob([Uint8Array.of(255,216,255,217)]) }];
  const letter = await createPdf(pages, 'letter');
  const fit = await createPdf(pages, 'fit');
  assert.match(await letter.text(), /\/MediaBox \[0 0 792 612\]/);
  assert.match(await fit.text(), /\/MediaBox \[0 0 450 300\]/);
  await assert.rejects(createPdf(pages, 'unknown'));
});
