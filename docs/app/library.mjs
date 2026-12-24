const database = 'seliascan-local-documents';
let connection;
function open() {
  connection ??= new Promise((resolve, reject) => {
    const request = indexedDB.open(database, 1);
    request.onupgradeneeded = () => request.result.createObjectStore('scans', { keyPath: 'id' });
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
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
export const saveScan = scan => operation('readwrite', store => store.put(scan));
export const loadScan = id => operation('readonly', store => store.get(id));
export const deleteScan = id => operation('readwrite', store => store.delete(id));
export async function recentScans() {
  const db = await open();
  return new Promise((resolve, reject) => {
    const entries = [];
    const transaction = db.transaction('scans', 'readonly');
    const request = transaction.objectStore('scans').openCursor();
    request.onsuccess = () => {
      const cursor = request.result;
      if (!cursor) return;
      const { id, name, updated, pages } = cursor.value;
      entries.push({ id, name, updated, pageCount: pages.length });
      cursor.continue();
    };
    transaction.oncomplete = () => resolve(entries.sort((a,b) => b.updated - a.updated));
    transaction.onabort = () => reject(transaction.error);
    transaction.onerror = () => reject(transaction.error);
  });
}
