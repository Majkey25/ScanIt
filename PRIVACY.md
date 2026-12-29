# Privacy Policy

The canonical ScanGlint Privacy Policy is published at
<https://majkey25.github.io/ScanIt/privacy.html>. Its source is
[`docs/privacy.html`](docs/privacy.html).

Since version 2.0.0, the Google Play and stable GitHub editions have no
ScanGlint account, advertising or consent SDK, Billing SDK, first-party
analytics, maintainer-operated document server, or generative-AI client.
The advertising and purchase details below apply only to older Google Play
versions and the archived Ads + Premium GitHub prerelease. Updating the app
does not automatically cancel an existing Google Play subscription.

Ordinary scanning, OCR, barcode detection, redaction, cleanup, signing, PDF
creation, and image creation run on-device. Google Play services may download
ML Kit scanner or recognition modules before first use and may process the
limited diagnostic and usage telemetry described in
[Google's ML Kit disclosure](https://developers.google.com/ml-kit/android-data-disclosure).
ScanGlint does not send document pages, OCR text, saved files, signatures, or
email content to a maintainer-operated service or advertising SDK.

In these legacy editions, Google's advertising and consent SDKs may process
IP address, product interactions, diagnostics, Android advertising ID, app set
ID, and related device identifiers for advertising, analytics, and fraud
prevention. UMP requests consent where required and exposes Privacy options in
App info. Google states that transmitted SDK data is encrypted in transit.

In legacy editions, Google Play Billing returns product identifiers, purchase state,
acknowledgement state, and purchase tokens needed to buy or restore monthly or
lifetime Premium for the current Google Play account. ScanGlint does not receive
payment-card details, does not log purchase tokens, and does not persist a local
Premium entitlement. A confirmed purchase removes ads and unlocks all features.

With Searchable PDF turned on, the recognized words are stored in the PDF as an
invisible text layer, so anyone who receives that PDF can search and copy them.
The words come from the finished page image. Turn the option off in Settings to
create PDFs without a text layer.

Temporary scan working copies are kept in a bounded app-private cache. Durable
PDFs and images are stored only according to the user's settings and actions.
ScanGlint deletes exact tracked outputs only after explicit Recent-screen
confirmation. Selecting a sharing app never deletes the saved copy. Android backup
and device transfer are disabled for app settings and private data.

When you start a scan in CodaCue and confirm it in the scanner, ScanGlint returns only the new PDF to CodaCue. Android grants temporary read access to that file. This action does not open your recent scans, add a text layer in ScanGlint or save a separate copy to shared storage. ScanGlint removes its temporary transfer copies older than one hour on the next app start or transfer. CodaCue manages its own copy.

Sharing, printing, email, external links, and selected storage providers receive
content only after a user action and apply their own privacy terms.
Cloud-backed folders and Gallery or backup services configured by the user may
upload saved files. ScanGlint's disabled Android backup does not disable those
services or delete external copies.

Reusable signature and stamp templates are stored separately in app-private
storage excluded from Android backup. Delete them with Delete selected in the
signature/stamp editor, or clear app data or uninstall. Deleting a Recent scan
does not delete templates or marks already applied to exported documents.

Optional read-aloud playback passes document text to the Android speech engine
only after you tap Play and confirm the disclosure. The engine or selected voice
may process text online under its own privacy terms. ScanGlint cannot guarantee
offline processing by a third-party speech engine.

For privacy questions, email [majkeylab@gmail.com](mailto:majkeylab@gmail.com).
Do not send private documents or credentials.

The maintainer is Matěj Teplý, publishing as Majkey. For support-data rights,
retention and provider details, use the canonical policy linked above.

## Web scanner

The [web scanner](https://majkey25.github.io/ScanIt/app/) uses local JavaScript to process images, names and edits. It does not upload them or save new scans to site storage. The offline cache contains public interface files. Earlier optional IndexedDB scans share the majkey25.github.io origin. Open or delete them through Find older browser scans. Draft downloads contain uncropped pages without encryption. Selected file providers and sharing apps can keep or sync copies. GitHub Pages logs visitor IP addresses for security. See the [web privacy policy](https://majkey25.github.io/ScanIt/privacy.html#web).

Last updated: 2026-12-29.
