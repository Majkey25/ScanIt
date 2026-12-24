# SeliaScan Web

A separate static progressive web app for the scan → save workflow. It lives under the existing GitHub Pages `docs/app/` path. Android sources, builds, release automation, and the original site and policy pages are unchanged.

- Take a photo with the device's camera picker, or choose multiple images. Reorder, rotate, crop image edges, clean the paper or use black and white, then export or share one A4 PDF. Choose a compact or higher-quality output.
- All image processing and PDF construction run on the device. No account, telemetry, external runtime dependencies or document uploads. The service worker caches only app assets. Use Save to library to keep editable scans in this browser’s IndexedDB. Unsaved work is session-only. Browser site-data removal, eviction, private browsing, or switching browsers can remove or hide the local library; export important PDFs. The library does not sync.
- Up to 16 browser-readable images of 20 MiB each, downsampled to a maximum 1800-pixel edge. JPEG/PNG are portable; HEIC depends on the system picker and browser. Export is image-only, no OCR, PDF import, perspective correction or native document editor in this version.

## Run locally

From the repository root, serve the dedicated directory: `python3 -m http.server 8210 --directory docs`. Open `http://localhost:8210/app/`. On an iPhone, use an HTTPS preview and Safari → Share → Add to Home Screen; first load it online to install the offline shell. The existing GitHub Pages source serves the app at `https://majkey25.github.io/ScanIt/app/` after publication. If you host it elsewhere, preserve the base path and use HTTPS.

Run unit tests from the repository root: `node --test web/document.test.mjs`. For browser acceptance, import two different photos, swap order, rotate and crop a page, save and open the two-page PDF, then reload with networking disabled. Also check camera picker and Files/share on a physical iPhone before release.

The app icon is derived from the Android project's existing SeliaScan icon. Do not copy the web files into the Android build.
