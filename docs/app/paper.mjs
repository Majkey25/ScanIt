import binary from './paper-bytes.mjs';

let engine;
function load() {
  const bytes = Uint8Array.from(atob(binary), ch => ch.charCodeAt(0));
  const { exports } = new WebAssembly.Instance(new WebAssembly.Module(bytes));
  exports.__wasm_call_ctors?.();
  return exports;
}

// Keep the input untouched until a whole page succeeds. A failed runtime is discarded.
export function tryBlood(data, mode) {
  if (engine === null || (mode !== 'clean' && mode !== 'mono') ||
      !data.length || data.length % 4 || data.length > 1800 * 1800 * 4) return false;
  let committed = false;
  try {
    engine ??= load();
    const n = data.length;
    const p = engine.blood_alloc(n, 16) >>> 0;
    if (!p) return false;
    const scratch = new Uint8Array(engine.memory.buffer, p, n);
    try {
      scratch.set(data);
      if (engine.paper_rgba(p, n, mode === 'mono' ? 1 : 0) !== 1) return false;
      data.set(scratch);
      committed = true;
    } finally {
      scratch.fill(0);
      engine.blood_free(p, n);
    }
    return true;
  } catch {
    engine = null;
    return committed;
  }
}
