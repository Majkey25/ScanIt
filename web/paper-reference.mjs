// The pre-Blood filter from 5126c2a, shared by parity tests and timings.
export function cleanPixels(data, mode) {
  if (!['clean','mono'].includes(mode)) return;
  let white = 0;
  if (mode === 'clean') {
    const histogram = new Uint32Array(256);
    const threshold = Math.ceil(data.length / 4 * 0.2);
    for (let i=0; i<data.length; i+=4) {
      histogram[Math.round((54*data[i]+183*data[i+1]+19*data[i+2])/256)]++;
    }
    let count = 0;
    for (white=255; white>=155; white--) {
      count += histogram[white];
      if (count >= threshold) break;
    }
  }
  for (let i=0; i<data.length; i+=4) {
    const grey = Math.round((54*data[i]+183*data[i+1]+19*data[i+2])/256);
    const result = mode === 'mono' ? (grey < 164 ? 0 : 255) :
      Math.min(255, Math.max(0, Math.round(255*(grey-25)/(white-25))));
    data[i] = data[i+1] = data[i+2] = result;
  }
}
