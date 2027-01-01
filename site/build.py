"""Builds the GitHub Pages site into _site/: the page in site/, the privacy policy and the images it shows.

Images, the ad and the policy are taken from docs/, so the repository keeps one copy of each.
Run from the repository root: python site/build.py  (needs: pip install markdown)
To look at it before the policy is filled in: python site/build.py --preview
"""
import hashlib
import html
import re
import shutil
import subprocess
import sys
from pathlib import Path

import markdown

ROOT = Path(__file__).resolve().parent.parent
SITE = ROOT / "site"
OUT = ROOT / "_site"

ASSETS = [
    "docs/store/icon-512.png",
    "docs/screenshots/01-home.png",
    "docs/screenshots/03-answer.png",
    "docs/screenshots/04-viewer.png",
    "docs/promo/navmemo-ad-forget.mp4",
    "docs/launch/gallery-1.jpg",
]

# Words the policy template still holds until the developer fills them in.
PLACEHOLDERS = ["CONTACT NAME", "CONTACT EMAIL", "DATE OF PUBLICATION"]


def css_version() -> str:
    """A short hash of the stylesheet, added to its links so browsers load a changed one instead of a cached copy."""
    return hashlib.sha256((SITE / "style.css").read_bytes()).hexdigest()[:10]


def privacy_page() -> str:
    text = (ROOT / "docs/privacy_policy.md").read_text(encoding="utf-8")
    missing = [p for p in PLACEHOLDERS if p in text]
    if missing and "--preview" not in sys.argv:
        sys.exit(f"docs/privacy_policy.md still says {', '.join(missing)}: fill them in before publishing the site.")
    body = markdown.markdown(text)
    title = html.escape(re.search(r"^# (.+)$", text, re.M).group(1))
    return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{title}</title>
<link rel="icon" href="assets/icon-512.png">
<link rel="stylesheet" href="style.css?v={css_version()}">
</head>
<body>
<header class="wrap top"><a class="brand" href="./"><img src="assets/icon-512.png" alt="" width="48" height="48">NavMemo</a></header>
<main class="wrap policy">
{body}
</main>
</body>
</html>
"""


def poster(video: Path, out: Path) -> None:
    """A frame of the ad, showing an answer, for the video poster when ffmpeg is there; without it the browser shows the video."""
    if shutil.which("ffmpeg"):
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-ss", "8.5", "-i", str(video), "-frames:v", "1", "-q:v", "3", str(out)], check=True)


def main() -> None:
    if OUT.exists():
        shutil.rmtree(OUT)
    (OUT / "assets").mkdir(parents=True)
    shutil.copy2(SITE / "style.css", OUT / "style.css")
    page = (SITE / "index.html").read_text(encoding="utf-8")
    page = page.replace('href="style.css"', f'href="style.css?v={css_version()}"')
    (OUT / "index.html").write_text(page, encoding="utf-8", newline="")
    for asset in ASSETS:
        shutil.copy2(ROOT / asset, OUT / "assets" / Path(asset).name)
    poster(ROOT / "docs/promo/navmemo-ad-forget.mp4", OUT / "assets/poster.jpg")
    (OUT / "privacy.html").write_text(privacy_page(), encoding="utf-8")
    (OUT / ".nojekyll").write_text("", encoding="utf-8")
    print(f"Built {OUT}")


if __name__ == "__main__":
    main()
