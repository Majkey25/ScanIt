<h1 align="center">ScanGlint</h1>

<p align="center"><img src="docs/play-store/assets/icon.png" width="112" height="112" alt="ScanGlint document scanner icon"></p>

ScanGlint scans documents to PDF on Android and the web. Both Android editions keep their package names, and the repository URLs stay the same.

<p align="center">
  <strong>Scan → save → share.</strong><br>
  A deliberately simple Android document scanner for people who do not want to manage files.
</p>

<p align="center">
  <a href="https://github.com/Majkey25/ScanIt/actions/workflows/android-ci.yml"><img alt="Android CI" src="https://github.com/Majkey25/ScanIt/actions/workflows/android-ci.yml/badge.svg"></a>
  <a href="https://github.com/Majkey25/ScanIt/releases/latest"><img alt="Latest stable release" src="https://img.shields.io/github/v/release/Majkey25/ScanIt"></a>
  <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B-111111">
  <a href="LICENSE"><img alt="MIT License" src="https://img.shields.io/badge/License-MIT-111111"></a>
</p>

New here? [Contribute to ScanGlint](CONTRIBUTING.md).

<p align="center">
  <a href="https://github.com/Majkey25/ScanIt/releases/latest"><img src="docs/play-store/assets/feature-graphic.png" width="100%" alt="ScanGlint document scanner."></a>
</p>

## Choose a document workflow

**Keep the original PDF** if you need its links, interactive fields or digital signatures. Editing an imported PDF starts with page images. A signature you draw in the editor becomes a visual mark.

```mermaid
flowchart TD
    Camera["Scan paper or choose gallery images"] --> Review["Scanner review"]
    Review --> Result["Result"]
    Result -->|Edit| Editor["Annotate page images"]
    PDF["Document tools → Open PDF"] --> Editor
    Editor -->|Save copy| Copy["New flattened document"]
    Result -->|Save| File["PDF or gallery images"]
```

| Goal | Start here |
| --- | --- |
| Keep a scan after temporary files are cleared | Save it from Result to a folder or Gallery |
| Add handwriting to an existing PDF | Recent scans → Document tools → Open PDF |
| Extract images or combine them into a PDF | Convert → PDF to images or Images to PDF |
| Attach a new scan to CodaCue | Start the scan in CodaCue and confirm it in ScanGlint |

[PDF import](app/src/main/java/com/majkeylab/scanit/PdfImport.kt) prepares the pages. The [editor canvas](app/src/main/java/com/majkeylab/scanit/DocumentEditorCanvas.kt) handles marks on top of them.

## v3.1.0 Recent scans and page navigation

In **Recent scans**, search by the recorded PDF or image name or by the original scan ID.
Sort by date, name or PDF size. Tap the share icon beside a scan to choose PDF or images.
You can also choose the format from **Share** on the result screen.
In **File details**, tap the download icon beside **PDF** or **Images** to save that format.
Once the file is saved, use **Location** to change its folder.
The list shows the last recorded exports. Files moved or deleted outside ScanGlint
can have a different status. Recent previews are still temporary.

On a multi-page scan, choose **All pages** under the preview to jump to a page.
Open **File details** to inspect image dimensions.

From a compatible version of CodaCue, start a scan and confirm it to attach the new
PDF. This shortcut uses the scanner's PDF directly. It skips ScanGlint's own text layer,
automatic saving and history. Cancel to return without an attachment.

## v3.0.0 Searchable PDFs, faster processing

Scans are now searchable. ScanGlint reads each page on your device and adds the
words to the PDF as an invisible layer, so any PDF viewer can find and copy
them. Recognition can miss accents and handwriting, so check important text.
Redacted copies are read again after the black areas are burned in, and covered
words are not included. **Settings → General → Searchable PDF** turns this off.

PDF size goals first lower image quality and only then resolution. Smart cleanup
stores black-and-white pages without JPEG artifacts in a much smaller file.

Filters use all processor cores and give exactly the same pixels as before. The
result opens as soon as the document is ready, while automatic saving finishes.
See the [measurements](CHANGELOG.md#measured-on-300).

## v2.1.0 Document editor

Add notes and drawings to scans and imported PDF copies.

Choose **Recent scans → Document tools → Open PDF** to open a page-image copy
in the editor without saving it to shared storage. For a scan already open,
choose **Result → Edit**. **Convert** separately offers **PDF to images** and
**Images to PDF**.

Use **Pen**, **Highlight** and **Text** to add strokes or notes; drag text to
move it. **Erase** removes whole added strokes or notes, never the scanned
page. **Undo** and **Redo** change pending annotations. Two fingers pan and zoom.
**Sign** opens the signature/stamp tools: choose or create a mark, position it
and apply it together with any pending annotations.

**Save copy** creates a new document with edits flattened into page images.
The original stays unchanged. PDF import loses links, form fields and digital
signatures. Since 3.0.0 the edited copy gets a new recognized text layer. Added signatures and stamps are visual marks
only, not digital signatures or proof of identity or document integrity.

Both editions remain free, with all tools unlocked and no ads or Premium.
Only GitHub includes optional Coffee support; Google Play has no donation link.

## v2.0.3 PDF tools

Use **Recent scans → Document tools → Convert** for **PDF to images**, which
saves each page as an image, or **Images to PDF**, which combines selected
images into a PDF. **Open PDF** opens a copy in the editor. On Result,
**Open in PDF viewer** opens the current scan in an external viewer.

Original files stay unchanged. Imported PDFs become flattened scan pages, so
selectable text, links and digital signatures are not retained. Imports support
up to 20 pages, 128 MiB per file and 512 MiB per selection. Password-protected
PDFs must be unlocked before import. Both editions remain free, without ads or
Premium locks. Only the GitHub edition has the optional Coffee link.

## v2.0.2 Signature gestures

Place signatures and stamps directly on the scan: drag with one finger, then
pinch and turn with two fingers. The document stays visible, Apply stays at the
bottom, and Reset restores the starting position. Screen readers have equivalent
movement, size and rotation actions.

Gallery scanning keeps crop and filters without Google's automatic ML cleanup;
local cleanup remains in Actions. Signature PNGs handle tinted paper and faint
ink more accurately, with one fewer large pixel copy. Sharing keeps renamed file
names, and a revoked PDF folder grant falls back to Downloads.

The app remains free, without ads or Premium locks. Paper removal assumes plain
paper with a blank margin. OCR can miss accents; check extracted text before use.

## v2.0.1 Lower verification memory

JPEG output checks now decode a bounded preview while validating the full image
header and dimensions. Saved resolution is unchanged. The
[2.0.1 GitHub release](https://github.com/Majkey25/ScanIt/releases/tag/v2.0.1)
is public. Google Play production, closed Alpha and internal testing now all
distribute version code 59. See [release details](docs/play-store/PLAY_CONSOLE.md).

## v2.0.0 Unlocked, without ads

Version 2.0.0 was published on GitHub and Google Play.

Both 2.0.0 builds have no ads, no Premium purchases, and all document tools
unlocked. The Google Play edition has no donation link. The GitHub edition keeps
an optional Buy Me a Coffee link, which does not unlock anything.

Save multiple signatures and stamps in Settings, draw them, import an image, or
scan them on paper. Paper removal runs on the device and saves transparent ink.
Check the preview before use, especially for shadows or textured paper.
Text-entry dialogs now scroll above the keyboard.

If you previously bought a monthly subscription, updating the app does not
automatically cancel it. Manage it in Google Play under Payments and subscriptions.

The old monetized edition is preserved as the labelled
[Ads + Premium prerelease archive](https://github.com/Majkey25/ScanIt/releases/tag/v1.9.9-ads),
including its source ZIP. It is separate from the current stable release and is
not recommended for new installations.

## v1.9.8 Bounded document cache

Imports and document edits share one cache write limit, including temporary
copies. Large operations fail cleanly while protected history and recovery data
remain intact. PDF size preferences remain soft targets.

## v1.9.7 Safer file imports

Scanner pages and signature imports use bounded private copies before decoding.
Cancelled reads release their temporary files, and startup removes unfinished
imports left by a crash. Signing files and downloaded release tools have stricter
filesystem boundaries.

## v1.9.6 Calendar QR compatibility

Calendar QR codes without clock values retain their dates. Wi-Fi QR actions open
the standard system settings page. The GitHub edition remains fully unlocked and
ad-free; Google Play retains the separate Ads + Premium edition.

## v1.9.5 Document reliability

Manual cleanup preserves nearby text and leaves unedited pages unchanged. PDF
export avoids reducing page resolution twice. Fast consecutive scans get unique
names, and storage recovery never deletes an unverified external file. Restored
scans, signatures, redaction and fullscreen navigation have regression fixes.
The stable GitHub edition is fully unlocked without ads or Premium; the labelled
Ads + Premium archive backs up the separate Google Play edition.

## v1.9.4 Reliability and memory fixes

Cancelled edits clean up their own temporary working copies. Printing reports
write failures instead of treating incomplete output as successful. Large-image
processing remains bounded, cleanup reuses pixel buffers, and large-text layouts
and theme contrast are improved. Camera and Gallery still open together inside
Google's scanner. The stable GitHub edition remains fully unlocked and ad-free;
the separately labelled Ads + Premium archive is for the Play edition.

## v1.9.3 Gallery inside the scanner

New scan opens the camera directly. Gallery import is back inside Google's
scanner, next to the shutter, alongside automatic and manual capture. The extra
source menu is gone; imported pages use Google's crop/review editor. The Recent
partial-deletion and saved-file security fixes from 1.9.2 remain. The stable
GitHub edition stays fully unlocked and ad-free.

## v1.9.1 Settings and action icons

Appearance sits directly below General. Settings and document controls use
matching icons with their existing text labels. Theme selection feedback stays
inside the circular preview. The stable edition is still fully unlocked and ad-free.

## Choose your edition

| Edition | Features | Where to get it |
| --- | --- | --- |
| GitHub Full | All tools unlocked. No ads or Premium. Optional Coffee support only. | [Latest stable release](https://github.com/Majkey25/ScanIt/releases/latest) |
| Google Play Full | Available in production. All tools unlocked; no ads, Premium or donation link. | [Google Play listing](https://play.google.com/store/apps/details?id=com.majkeylab.scanit) |
| Legacy Ads + Premium | Archived 1.9.9 source and binaries. Not the current stable version. | [Labelled prerelease archive](https://github.com/Majkey25/ScanIt/releases/tag/v1.9.9-ads) |

The old `-ads` releases remain **prerelease archives**, never Latest.
The released Google Play and GitHub builds use this fully unlocked
source. The archived monetized source is supplied as a separate ZIP in the 1.9.9 archive.

## v1.9.0 update

Open **Settings → Appearance** to choose light and dark themes separately. Themes
include Classic, Forest, Ocean, Amber, Lavender, Paper, Custom, and Material You
on Android 12 or newer. Custom colors have light/dark previews and automatic
text contrast. Font, text size, rounded corners, and pure-black dark backgrounds
are saved on your device. **Reset appearance** restores the original defaults.

The combined manual-save button now says **Save both** and still saves the PDF
and images. Czech uses **Uložit oboje**, with matching updates in other languages.

## v1.8.5 update

The combined Recent scans deletion button now says **Delete both**. It still
deletes the selected scan's saved PDF and images. Other deletion choices are unchanged.

Receipt and contact extraction now handle supported numbers split across adjacent
OCR words. Protection suggestions keep tight bounds around those words. Read aloud
also reports asynchronous speech-engine failures instead of silently ignoring them.

## v1.8.4 update

Fixed OCR text export on Android cache-path aliases. The system save picker now
opens and saves the recognized UTF-8 text. Feature access is unchanged.

## v1.8.3 update

New document-and-scan icon, with adaptive launcher sizing and themed-icon support.
Scanning, saving, sharing, and edition features are unchanged.

## v1.8.2 update

This patch adds linked legal policies and clearer storage and speech-service
disclosures. Public functionality is unchanged from 1.8.0; the Play-only purchase
controls are not part of this app.

The current GitHub source is available under the MIT License. It has no
ads, consent flow, Billing, Premium tier, paywall, or feature locks. Every scan,
signing, file-editing, cleanup, OCR, redaction, and Document Action feature is
available immediately. Buy Me a Coffee remains an optional donation and does
not change app functionality.

This release accepts high-resolution scanner pages in OCR, barcode detection,
Safe Share, and orientation analysis while keeping decoded bitmaps bounded. It
also reduces Manual cleanup memory use, preserves selected-folder automatic PDF
saving, hardens durable settings checkpoints, improves large-text accessibility,
and updates the Android build toolchain.

Manual redaction now defaults to a professional straight-line tool and keeps the
freehand brush as an option. Both share adjustable thickness, undo, redo, clear,
and permanent rasterization into a protected child revision.

Document Actions now recognize Latin text, including Czech, or Chinese text.
Read all pages can use Auto, Czech, English, German, Spanish, or Chinese speech.
Settings are grouped into collapsible General, Saving, Scanning, Sharing, and
Advanced sections; action-language controls live under Advanced.

Manual redaction now works like a black marker: draw directly over text, adjust
the brush thickness, and use undo, redo, or clear. Applying the redaction burns
the black strokes into a protected child revision, so the covered pixels cannot
be moved or removed from that result.

The current stable release keeps the full Google scan editor with page previews,
crop and rotate, and Google's filter gallery, then continues directly to the
ScanGlint Result and sharing actions. The redundant intensity/shadow screen
has been removed. The APK also includes the Recent scans dashboard, reusable
visual signatures and stamps, measured and custom PDF size targets, and six
selectable language modes. Settings now include a localized Buy Me a Coffee
button; support remains optional and does not unlock features. Settings now save
after each change and survive navigation and updates. Shared files stay saved;
delete exact copies explicitly from Recent scans. Visual signatures and stamps
can be moved directly on a larger preview, resized and rotated with gestures, or
fine-tuned from the collapsed Manual position panel.
ScanGlint supports Android 10 and newer while keeping the same Google scanner,
sharing, saving, and verified cleanup behavior.

ScanGlint corrects page orientation only when recognized text provides reliable
line-angle evidence. Ambiguous and textless pages keep the scanner orientation. Document Actions
also contain local Smart cleanup and Manual cleanup. Smart cleanup improves paper
contrast and removes likely edge fingers; Manual cleanup replaces user-drawn spots
with the surrounding paper color. Both create reversible child revisions.

The Result screen now keeps the document preview prominent and opens a
full-screen zoomable viewer when tapped. File details can change a document's
PDF name, size, and folder, and can change its image name, size, format, and folder. Image
exports support exact Original files, high-quality JPEG, and lossless PNG. A
Recent scan opens directly when tapped. The stable Actions panel extracts
Latin-script text from all pages, exports it through Android's file picker, or
detects QR codes and barcodes on the current page using on-device ML Kit models
delivered by Google Play services. The recognition model may download
before its first use; Actions report that state and can be retried afterward.

Result pages now swipe horizontally and reveal the edge of the next page.
Rescan, Sign / stamp, and Actions are compact accessible buttons, while File details groups
PDF and image changes into compact Size, Format, and Location controls.
Externally deleted PDF and image outputs are shown as Deleted and can be recreated
directly with Save without reusing stale provider locations.
After a full app restart, ScanGlint opens a fresh scanner session instead of reopening
the previously viewed Result; completed scans remain available from Recent.

[Download SeliaScan v1.9.0](https://github.com/Majkey25/ScanIt/releases/tag/v1.9.0)
or read the [full changelog](CHANGELOG.md).

<p align="center">
  <img src="docs/play-store/assets/en-US/phone/03-result.png" width="31%" alt="ScanGlint result with rescan, signature, document actions, sharing, printing, and file details.">
  <img src="docs/play-store/assets/en-US/phone/04-file-details.png" width="31%" alt="Expanded PDF and image details with inline renaming, size, format, and location controls.">
  <img src="docs/play-store/assets/en-US/phone/05-recent.png" width="31%" alt="Recent scans dashboard with previews and direct opening.">
</p>

<p align="center">
  <img src="docs/play-store/assets/en-US/phone/06-sign-stamp.png" width="31%" alt="Signature and stamp editor with direct drag, pinch, and rotation controls.">
  <img src="docs/play-store/assets/en-US/phone/07-actions.png" width="31%" alt="On-device text extraction and QR or barcode document actions.">
  <img src="docs/play-store/assets/en-US/phone/08-pdf-size.png" width="31%" alt="Measured PDF size choices from 200 KB through custom targets.">
</p>

[See all English and Czech screenshots](docs/play-store/assets/).

## Why ScanGlint exists

Sending a scanned document should not require understanding folders, file
managers, or export dialogs. Open ScanGlint and the scanner starts. Capture one or
more pages, check the result, then share the PDF or images through Android.

The interface is monochrome and follows the system language by default. English,
Czech, German, Spanish, Simplified Chinese, and Traditional Chinese can also be selected from one
compact language picker in Settings.

ScanGlint was built with AI-assisted coding and design. The maintainer reviews the
source, release artifacts, and real-device workflows.

## Features

- Opens Google ML Kit Document Scanner directly when it is ready. Otherwise, ScanGlint opens Recent scans. Choose **New scan** to try the camera, **Open PDF** to edit a document or **Convert** to work with images.
- Automatic capture, edge detection, crop, rotation, filters, shadow removal, and cleanup through the ML Kit scanner flow.
- Single-page and multi-page PDF/JPEG output.
- Gallery import directly inside the scanner, with Google's crop/review editor.
- Lazy page thumbnails for browsing multi-page results without decoding every page at once.
- Google's review editor provides page previews, crop and rotate, and Original, Auto, Color, Grayscale, Black and white, and Shadows filters before ScanGlint creates the result.
- Automatic orientation correction from reliable text-line angles; ambiguous pages keep the scanner orientation.
- Searchable PDFs with an invisible, on-device recognized text layer that can be turned off.
- Measured PDF size goals of Original, 200 KB, 500 KB, 1 MB, 5 MB, 10 MB, 20 MB, or a custom 1 KB–500 MB target; ScanGlint reports the actual size when a readable result cannot meet the selected goal.
- Recent scans dashboard for up to eight bounded temporary working copies.
- Automatic PDF and Gallery saving, each configurable in Settings.
- Manual PDF, image, or combined saving from File details.
- Per-document PDF size and folder changes without changing saved defaults.
- Per-document image size, format, and folder changes with exact Original, high-quality JPEG, and lossless PNG export.
- Full-screen zoom and multipage browsing from the Result preview.
- On-device Latin-script text extraction across all pages, explicit text export, and selected-page QR/barcode detection with selectable results.
- Local Smart cleanup and lasso-based Manual cleanup with a preserved parent revision.
- Optional PDF destination selected with Android's Storage Access Framework.
- PDF/image sharing with configurable email subject and message.
- Exact deletion of saved PDFs or Gallery images from Recent scans after explicit confirmation.
- Reusable drawn, imported, or scanned signatures and stamps, dragged directly into place on a selected page. These are image annotations, not digital or cryptographic signatures.
- Android system printing with page-range support.
- Monochrome light/dark UI with system, English, Czech, German, Spanish, Simplified Chinese, and Traditional Chinese language selection.
- Stable variants have no ScanGlint account, subscription, first-party analytics, advertising SDK, or cloud document library.
- No broad storage, camera, contacts, location, account, or notification permission requested by ScanGlint.

## Install

ScanGlint supports Android 10 and newer. Open the [latest stable release](https://github.com/Majkey25/ScanIt/releases/latest)
and download the file ending in `-GITHUB-FULL.apk`. Check the download against
`SHA256SUMS.txt`, then open the APK on your phone to install it. The
`-PLAY-FULL.aab` bundle is for Google Play distribution.

Google Play services may download the scanner and recognition modules before
their first use. This repository builds the full GitHub and Google Play editions.
Neither requests app-owned Internet access. Only GitHub includes optional Coffee support.

Requirements for the current public code:

- Android 10 or newer (`minSdk 29`, `targetSdk 36`).
- At least 1.7 GB total device RAM, required by ML Kit Document Scanner.
- Google Play services for the scanner module.
- A connection when Google Play services needs to download or update a scanner or recognition module.

## How it works

```mermaid
flowchart LR
    A["Open ScanGlint"] --> B["ML Kit scanner"]
    B --> C["Bounded local working copy"]
    C --> D["PDF / Gallery"]
    C --> E["Share / Print"]
    C --> F["Recent scans"]
    C --> G["Local cleanup"]
```

The scanner processes document content on-device. ScanGlint keeps at most eight
temporary scan directories for Result and Recent scans. Android may clear these
working copies. PDFs saved to Downloads or a selected folder and images saved to
Gallery remain until the user deletes them.

## Privacy and security

- Ordinary scanning, OCR, barcode detection, redaction, and file creation remain on-device.
- Smart cleanup and Manual cleanup process document pixels locally and preserve the parent revision.
- Google Play services and ML Kit may process diagnostic and usage telemetry; scanned input remains on-device according to Google's ML Kit documentation.
- ScanGlint does not send scanned content to a maintainer-operated server.
- File sharing uses scoped content URIs with read access granted to the selected receiving app.
- Saved-output changes are verified before activation and remove only the exact previously tracked output.
- Copied OCR and barcode results are marked as sensitive; detected payloads never open automatically.
- Android backup and device transfer are disabled for ScanGlint app data.
- Sharing and printing hand a user-selected document to another app or service under that recipient's terms.
- Optional speech playback passes text to the Android speech engine after confirmation. The engine may process text online.

Read the published [privacy policy](https://majkey25.github.io/ScanIt/privacy.html),
[terms and conditions](https://majkey25.github.io/ScanIt/terms.html),
[refund policy](https://majkey25.github.io/ScanIt/refunds.html), and
[cookie policy](https://majkey25.github.io/ScanIt/cookies.html).
Also see the [security policy](SECURITY.md) and [third-party notices](THIRD_PARTY_NOTICES.md).

## Build

Use JDK 17, Android SDK 37.1, NDK 28.2.13676358, Python 3 and
[Blood 0.0.23](https://github.com/anomalyco/blood/releases/tag/v0.0.23).
Put `blood` and Python on PATH. Gradle builds the ARM64 pixel filters from
[`blood/`](blood/) and links the JNI adapter with the NDK. Other architectures
use the Kotlin filters. Both implementations process up to 64 rows per band.

Run `blood check`, `blood lint` and `blood test` in `blood/`. On an ARM64 Android
device, `BloodPixelsDeviceTest` verifies native execution, compares each mode
with the reference filters and logs timings for the same synthetic page.
See [web verification](web/README.md#verification) for the browser filters.

```powershell
.\gradlew.bat :app:testInternalDebugUnitTest :app:lintInternalDebug :app:assembleInternalDebug
.\gradlew.bat :app:lintGithubRelease :app:assembleGithubRelease :app:bundleGithubRelease
.\gradlew.bat :app:lintPlayRelease :app:assemblePlayRelease :app:bundlePlayRelease
```

The public distributions share the same app features:

| Distribution | Application ID | Artifact |
|---|---|---|
| GitHub | `com.majkeylab.scanit.github` | APK |
| Google Play | `com.majkeylab.scanit` | AAB |

The separate internal debug flavor is not a public release artifact. Release
signing reads `~/.android/scanit/keystore.properties`, or an absolute external path
set with `-PseliaScanKeystoreProperties=...`. Relative `storeFile` paths resolve
beside that properties file. Both files must stay outside the checkout and any
synchronized project directory, with user-only filesystem access. Gradle rejects
paths that resolve inside the checkout, including through symbolic links. Signing
keys and passwords must never enter Git.
The release verifier requires PowerShell 7.3 or newer to create private temporary
directories for downloaded tools. On Windows, automatic downloads require a
temporary path whose directory tree cannot be modified by other users. Shared or
redirected temporary paths fail closed; use `-BundletoolPath` with a trusted local
JAR instead.

## Technical choices

| Area | Choice |
|---|---|
| UI | One launcher, Jetpack Compose, Material 3 |
| Scanner | Google ML Kit Document Scanner |
| Storage | MediaStore, Storage Access Framework, bounded app cache |
| PDF | Bounded JPEG/bitonal writers + Android `PrintedPdfDocument` for printing |
| Sharing | Android Sharesheet + scoped `FileProvider` |
| Settings | `SharedPreferences` |

## Known limits

- Android decides which compatible apps appear in the Sharesheet.
- Recent scans are temporary working copies, not a permanent document library.
- Automatic orientation changes require reliable text-line evidence; use the Google review editor for ambiguous pages.
- Android 17 has no `maxSdk` restriction but has not yet been device-tested.
- Visual marks do not verify identity, authorization, or document integrity.
- The repository does not contain production signing material.

## Contributing and feedback

See the [Android FAQ](docs/FAQ.md), [scan review checklist](docs/scan-review-checklist.md),
and [accessibility checks](docs/accessibility.md).

Contributions are welcome from anyone, including first-time Android developers.
Send a focused fix from a fork, improve a translation, or help us reproduce a
bug with a synthetic document. [Start with the contributor guide](CONTRIBUTING.md)
for the debug build, tests, and when to discuss an idea before coding.

For suggestions or reproducible bugs, use [GitHub Issues](https://github.com/Majkey25/ScanIt/issues)
or [majkeylab@gmail.com](mailto:majkeylab@gmail.com). Never send private documents,
credentials, or device identifiers. Report vulnerabilities [privately](SECURITY.md).

## License

The current ScanGlint source is available under the [MIT License](LICENSE). Third-party components retain their own terms. See [third-party notices](THIRD_PARTY_NOTICES.md). For older releases, check the license shipped with each version.

## Support

ScanGlint is free to use. If it saves you time, an optional tip helps fund future
maintenance. It does not unlock features or change support priority.

<p>
  <a href="https://www.buymeacoffee.com/majkey">Buy Me a Coffee</a><br>
  <a href="https://www.buymeacoffee.com/majkey"><img src="docs/assets/bmc_qr.png" width="112" height="112" alt="QR code for the Majkey Buy Me a Coffee page"></a>
</p>
