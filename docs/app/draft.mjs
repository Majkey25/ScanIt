import { emptyCrop } from './document.mjs';

export const maxPages = 16;
export const maxFile = 20 * 1024 * 1024;
const prefix = 'SeliaScan/1\n';
const decoder = new TextDecoder('utf-8', { fatal: true });

function check(valid) {
  if (!valid) throw new TypeError('Invalid SeliaScan draft.');
}

// Only copy recognized settings. Files and legacy records both come from outside this tab.
export function settings({ filter, crop, turns }) {
  check(['original', 'mono', 'clean'].includes(filter));
  check(Number.isInteger(turns) && turns >= 0 && turns <= 3);
  const edges = emptyCrop();
  for (const edge of Object.keys(edges)) {
    check(Number.isInteger(crop[edge]) && crop[edge] >= 0 && crop[edge] <= 40);
    edges[edge] = crop[edge];
  }
  return { turns, crop: edges, filter };
}

export function createDraft(name, quality, paper, pages) {
  check(pages.length > 0 && pages.length <= maxPages);
  const header = JSON.stringify({ name, quality, paper, pages: pages.map(page => ({
    ...settings(page), size: page.source.size
  })) });
  return new Blob([prefix, header, '\n', ...pages.map(page => page.source)], { type: 'application/octet-stream' });
}

export async function readDraft(file) {
  const head = new Uint8Array(await file.slice(0, 16384).arrayBuffer());
  const end = head.indexOf(10, prefix.length);
  check(end > 0 && decoder.decode(head.subarray(0, prefix.length)) === prefix);
  const data = JSON.parse(decoder.decode(head.subarray(prefix.length, end)));
  check(Array.isArray(data.pages) && data.pages.length > 0 && data.pages.length <= maxPages);
  let offset = end + 1;
  check(typeof data.name === 'string' && data.name.length <= 80);
  check(['standard', 'high', 'compact'].includes(data.quality) && ['a4', 'letter', 'fit'].includes(data.paper));
  const pages = data.pages.map(page => {
    check(Number.isInteger(page.size) && page.size > 0 && page.size <= maxFile);
    const source = file.slice(offset, offset + page.size, 'image/jpeg');
    offset += page.size;
    return { ...settings(page), source };
  });
  check(offset === file.size);
  return { name: data.name, quality: data.quality, paper: data.paper, pages };
}
