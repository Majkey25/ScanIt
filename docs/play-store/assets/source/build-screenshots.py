"""Rebuild the ScanGlint masthead on the phone screenshots and refresh their manifest.

Usage: python build-screenshots.py   (needs Pillow and the Windows Segoe UI fonts)

Only the brand row above the headline is redrawn. The headline, phone frame, and
app capture keep their exact pixels. Running the script again changes nothing.
"""

import hashlib
import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

ASSETS = Path(__file__).resolve().parent.parent
MANIFEST = ASSETS / "screenshots-manifest.json"
SIZE = (1080, 1920)
BRAND_ROW = (0, 40, 1080, 140)
ICON_BOX = (76, 54, 140, 118)
FONT = ImageFont.truetype("C:/Windows/Fonts/seguisb.ttf", 38)


def draw_masthead(image: Image.Image, icon: Image.Image) -> None:
    left, top, right, bottom = BRAND_ROW
    # The backdrop only varies vertically, so its first column restores the row.
    backdrop = image.crop((0, top, 1, bottom)).resize((right - left, bottom - top))
    image.paste(backdrop, (left, top))
    image.paste(icon, ICON_BOX[:2])
    # 14 px is half the cap height, which centers the name on the icon.
    ImageDraw.Draw(image).text(
        (ICON_BOX[2] + 18, (ICON_BOX[1] + ICON_BOX[3]) // 2 + 14),
        "ScanGlint",
        font=FONT,
        fill="#1D1D1B",
        anchor="ls",
    )


def main() -> None:
    icon_size = (ICON_BOX[2] - ICON_BOX[0], ICON_BOX[3] - ICON_BOX[1])
    with Image.open(ASSETS / "icon.png") as source:
        icon = source.convert("RGB").resize(icon_size, Image.Resampling.LANCZOS)

    entries = json.loads(MANIFEST.read_text(encoding="utf-8"))
    for entry in entries:
        path = ASSETS.parents[2] / entry["file"]
        with Image.open(path) as source:
            image = source.copy()
        if image.size != SIZE or image.mode != "RGB":
            raise SystemExit(f"{path}: expected an RGB {SIZE[0]}x{SIZE[1]} image")
        draw_masthead(image, icon)
        image.save(path, optimize=True)
        data = path.read_bytes()
        entry["bytes"] = len(data)
        entry["sha256"] = hashlib.sha256(data).hexdigest().upper()

    text = json.dumps(entries, ensure_ascii=False, indent=2) + "\n"
    MANIFEST.write_text(text, encoding="utf-8", newline="\n")


if __name__ == "__main__":
    main()
