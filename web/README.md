# SeliaScan Web

Open [the scanner](https://majkey25.github.io/ScanIt/app/) in Safari or a modern browser. Take a photo or choose images. Reorder, rotate, crop and filter them. Choose A4, US Letter or Fit image (144 pixels per inch). Create the PDF, then download it or use the system share sheet. Safari can add the scanner to the Home Screen.

Use up to 16 browser-readable images of 20 MiB each. JPEG and PNG are portable. HEIC depends on the system picker and browser. The long edge is limited to 1800 pixels. Output is image-only. OCR, perspective correction and PDF import are Android features.

Files are processed in the tab without uploads. Save work before leaving. An optional .seliascan download contains a version line, a UTF-8 JSON header and normalized JPEG pages in order. Drafts are unencrypted and include uncropped images. Do not share a draft as a redacted document. No new scans are saved to site storage. Other sites on the same origin can access its storage. Older browser scans remain available on demand for export or deletion. See [web privacy](https://majkey25.github.io/ScanIt/privacy.html#web).

## Verification

The Clean paper and B&W filters run locally in a Blood WebAssembly module.
The static shell includes its bytes so the page keeps `connect-src 'none'`.
Browsers that cannot compile Wasm use the JavaScript implementation.
To change the filters, install Blood 0.0.23 and Clang with `wasm-ld` and run
`node web/blood/build.mjs` from the repository root. Commit the generated
`docs/app/paper-bytes.mjs` with its Blood sources. The web tests compare both
implementations with the original formula, including partially transparent
pixels and the darkest valid white point.

Run `node web/bench-paper.mjs` to compare the original JavaScript, optimized
JavaScript and shipped Wasm on synthetic pages. The cold run starts a new
process for each order and measures filtering a thumbnail, preview and full
page in sequence. The warm run rotates the order for six warmups and twelve
timed rounds. Every round checks exact pixel equality. Timings include Wasm
copies and scratch clearing. Canvas rendering and PDF encoding are excluded.

Run `node --test web/*.test.mjs` with Node 22 or later. Serve the static directory locally with `python3 -m http.server 8210 --bind 127.0.0.1 --directory docs`. Open `http://127.0.0.1:8210/app/`. Use HTTPS for mobile devices. No third-party scripts or build step are needed. Bump the service worker cache version whenever the shell changes.

Check two different images, swap them, rotate and crop one, apply a filter to both and reopen a downloaded draft. Verify that a corrupt file does not discard existing pages. Check PDF orientation, size and download. Reload offline after the service worker activates. Verify that no document requests or new scan records appear. Check camera capture, Files and sharing separately on physical Apple hardware when available.
