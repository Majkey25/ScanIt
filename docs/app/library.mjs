const database = 'seliascan-local-documents';
let connection;
function open() {
  connection ??= new Promise((resolve, reject) => {
    const request = indexedDB.open(database, 1);
    // A missing library is normal. Do not create a new database.
    let absent = false;
    request.onupgradeneeded = () => {
      absent = true;
      request.transaction.abort();
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => absent ? resolve(null) : reject(request.error);
  });
  return connection;
}
async function operation(mode, command) {
  const db = await open();
  return new Promise((resolve, reject) => {
    const transaction = db.transaction('scans', mode);
    const request = command(transaction.objectStore('scans'));
    transaction.oncomplete = () => resolve(request.result);
    transaction.onabort = () => reject(transaction.error);
    transaction.onerror = () => reject(transaction.error);
  });
}
export const loadScan = id => operation('readonly', store => store.get(id));
export const deleteScan = id => operation('readwrite', store => store.delete(id));
export async function recentScans() {
  if (indexedDB.databases && !(await indexedDB.databases()).some(db => db.name === database)) return [];
  const db = await open();
  if (!db) return [];
  return new Promise((resolve, reject) => {
    const entries = [];
    const transaction = db.transaction('scans', 'readonly');
    const request = transaction.objectStore('scans').openCursor();
    request.onsuccess = () => {
      const cursor = request.result;
      if (!cursor) return;
      const { id, name, updated, pages } = cursor.value ?? {};
      if (typeof id === 'string' && typeof name === 'string' && Array.isArray(pages) &&
          Number.isFinite(updated) && Math.abs(updated) <= 8.64e15) {
        entries.push({ id, name: name.slice(0, 80), updated, pageCount: pages.length });
      }
      cursor.continue();
    };
    transaction.oncomplete = () => resolve(entries.sort((a,b) => b.updated - a.updated));
    transaction.onabort = () => reject(transaction.error);
    transaction.onerror = () => reject(transaction.error);
  });
}
