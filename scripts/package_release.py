"""Builds `dist/cmf-vox-spiderling-bundle.zip` for GitHub Releases."""
from __future__ import annotations

import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"


def main() -> None:
    DIST.mkdir(parents=True, exist_ok=True)
    bundle = DIST / "cmf-vox-spiderling-bundle.zip"
    with zipfile.ZipFile(bundle, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.write(ROOT / "spiderling.json", "spiderling.json")
        zf.write(ROOT / "README.md", "README.md")
        for py in (ROOT / "service").rglob("*.py"):
            zf.write(py, py.relative_to(ROOT).as_posix())
    print(f"Created {bundle} ({bundle.stat().st_size:,} B)")


if __name__ == "__main__":
    main()
