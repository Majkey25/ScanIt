# Scan review checklist

Use this checklist when testing a ScanGlint change or reporting a scanning problem. Start with a synthetic document. Never scan a private document for a test.

## Capture

- Record the device, Android version, and app version.
- Note lighting, page size, and whether the page was flat or curved.
- Check edge detection on all four sides of the page.
- Confirm that text near the edges is not cut off.

## Cleanup and pages

- Check rotation, crop, contrast, and page order.
- Confirm that blank or duplicate pages can be removed.
- Test a multi-page scan as well as a single page.
- Note any filter that makes faint text harder to read.

## PDF and image output

- Open the saved PDF and check page size and orientation.
- Confirm that text remains sharp when zoomed in.
- Check the file name and storage location.
- Note the file size for a long document.
- Export a page as JPEG and PNG. Check the image format, dimensions, and orientation.

## Sharing and privacy

- Confirm that the share sheet sends only the selected PDF or images.
- [Redact screenshots and logs](https://github.com/Majkey25/ScanIt/blob/main/CONTRIBUTING.md#L57-L60) before sharing them. Remove file paths, content URIs, device identifiers, and credentials.
