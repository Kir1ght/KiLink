#!/usr/bin/env python3
"""Pack provided source frames into KiLink's 5x5 Android atlas. Not run by Gradle.

Usage: python scripts/pack-connection-portrait.py Expression.gif '7207(1).jpg'
Requires Pillow. Frames 0..24 are the original outward morph, not its reverse.
"""
import argparse
from pathlib import Path
from PIL import Image

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("gif", type=Path)
    parser.add_argument("connected_reference", type=Path)
    parser.add_argument("--out", type=Path, default=Path(__file__).resolve().parents[1]
                        / "app/src/main/res/drawable-nodpi/kiri_expression.png")
    args = parser.parse_args()
    size = (320, 320)
    atlas = Image.new("RGB", (1600, 1600))
    with Image.open(args.gif) as seq, Image.open(args.connected_reference) as reference:
        if seq.n_frames < 25 or seq.width != seq.height or reference.width != reference.height:
            raise ValueError("Expected the square owner-supplied expression GIF and matching final reference.")
        for i in range(25):
            seq.seek(i)
            # Convert to L before resampling: frame zero is identical to the previous release.
            gray = seq.convert("L").resize(size, Image.Resampling.LANCZOS).convert("RGB")
            if i == 24:
                frame = reference.convert("RGB").resize(size, Image.Resampling.LANCZOS)
            else:
                rgb = seq.convert("RGB").resize(size, Image.Resampling.LANCZOS)
                frame = Image.blend(gray, rgb, i / 24)
            atlas.paste(frame, (i % 5 * size[0], i // 5 * size[1]))
    atlas.save(args.out, optimize=True)

if __name__ == "__main__":
    main()
