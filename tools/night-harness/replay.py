#!/usr/bin/env python3
"""Repeats a Night photo on the desktop from a phone's "Save Night test data" zip.

    replay.py night_20261224_201500.zip [out folder] [key=value ...]

Prints what the phone wrote (info.txt), runs the frames through the app's native code as it is in
this checkout and saves replay.png next to the phone's own photo.jpg. key=value overrides one of
the replay.* values, e.g. max_gain=8 or zoom=1; frames=0-5 uses only those. Needs
Pillow and the night_replay program (built by run.sh).

    replay.py night_20261224_201500.zip --series

only ranks the test pictures taken after the photo (other lens positions, noise reduction, edge
enhancement, exposure time) by sharpness and names what makes the photo soft (series.py, needs NumPy);
a replay prints the same report first when the zip has them. Their crops are saved as series_*.png.
"""
import io
import os
import re
import subprocess
import sys
import zipfile
import zlib

from PIL import Image


def jpeg_to_i420(data, width, height):
    image = Image.open(io.BytesIO(data))
    image.draft("YCbCr", None)
    y, u, v = image.convert("YCbCr").split()
    half = (width // 2, height // 2)
    return y.tobytes() + u.resize(half, Image.BOX).tobytes() + v.resize(half, Image.BOX).tobytes()


def report_series(z, info, out):
    if not re.search(r"^replay\.series\.", info, re.M):
        print("No test pictures in this zip.\n")
        return
    try:
        import series
    except ImportError as e:
        print(f"No report on the test pictures: {e}\n")
        return
    shots = series.read(z, info)
    for i, shot in enumerate(shots):
        for crop, picture in shot["pictures"].items():
            Image.fromarray(picture.astype("uint8")).save(os.path.join(out, f"series_{i:02}_{shot['label']}_{crop}.png"))
    series.report(shots)
    print()


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    path = sys.argv[1]
    rest = sys.argv[2:]
    overrides = dict(a.split("=", 1) for a in rest if "=" in a)
    only_series = "--series" in rest
    folders = [a for a in rest if "=" not in a and not a.startswith("--")]
    out = folders[0] if folders else os.path.splitext(path)[0]
    os.makedirs(out, exist_ok=True)
    with zipfile.ZipFile(path) as z:
        info = z.read("info.txt").decode()
        print(info, "-" * 40, sep="\n")
        values = dict(re.findall(r"^replay\.(\w+)=(.*)$", info, re.M))
        values.update(overrides)
        report_series(z, info, out)
        if only_series:
            return
        width, height = int(values["width"]), int(values["height"])
        first, last = (int(n) for n in values.get("frames", "0-99").split("-"))
        frames = []
        for name in sorted(z.namelist()):
            match = re.match(r"frame_(\d+)\.(i420d|jpg)$", name)
            if not match or not first <= int(match[1]) <= last:
                continue
            lossless = match[2] == "i420d"
            data = zlib.decompress(z.read(name)) if lossless else jpeg_to_i420(z.read(name), width, height)
            frames.append(os.path.join(out, f"frame_{match[1]}." + ("res" if lossless else "i420")))
            with open(frames[-1], "wb") as f:
                f.write(data)
        if "photo.jpg" in z.namelist():
            z.extract("photo.jpg", out)
    raw = os.path.join(out, "replay.rgb")
    keys = ("width", "height", "full_range", "zoom", "min_gain", "max_gain", "rotation")
    try:
        # The app has no ceiling (Float.MAX_VALUE) when the camera can't be exposed by hand.
        subprocess.run([os.path.join(here, "build", "night_replay"), *(values[k] for k in keys), raw, *frames], check=True)
        size = (height, width) if int(values["rotation"]) % 180 else (width, height)
        with open(raw, "rb") as f:
            Image.frombytes("RGB", size, f.read()).save(os.path.join(out, "replay.png"))
    finally:
        for f in [raw, *frames]:
            if os.path.exists(f):
                os.remove(f)
    print("saved", os.path.join(out, "replay.png"))


if __name__ == "__main__":
    main()
