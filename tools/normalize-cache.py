#!/usr/bin/env python3
"""Two-pass loudness normalization for the music-web cache.

Brings every cached mp3 to about -14 LUFS / -2 dBTP so songs stop jumping
in volume. Files are replaced atomically, so the app keeps serving the old
bytes until the new file is complete. Skips files touched in the last
30 minutes (likely in-flight downloads).
"""

import json
import os
import re
import subprocess
import sys
import time
import urllib.request

FFMPEG = "/home/nourose/tools/ffmpeg/bin/ffmpeg"
MUSIC_DIR = os.path.expanduser("~/coding_projects/music-web/data/music")
STATE_URL = "http://127.0.0.1:8081/api/state"
LOG = os.path.expanduser("~/normalize-cache.log")

TARGET_I = -14.0
TARGET_TP = -2.0
TARGET_LRA = 11.0
SKIP_MTIME_SECONDS = 30 * 60
TOLERANCE = 0.4


def log(message):
    line = time.strftime("%Y-%m-%d %H:%M:%S ") + message
    print(line, flush=True)
    with open(LOG, "a", encoding="utf-8") as handle:
        handle.write(line + "\n")


def measure(path):
    result = subprocess.run(
        [
            FFMPEG, "-hide_banner", "-nostats", "-i", path,
            "-af", f"loudnorm=I={TARGET_I}:TP={TARGET_TP}:LRA={TARGET_LRA}:print_format=json",
            "-f", "null", "-",
        ],
        capture_output=True, text=True,
    )
    match = re.search(r"\{[^{}]*\"input_i\"[\s\S]*?\}", result.stderr)
    if not match:
        raise RuntimeError("no loudnorm output: " + result.stderr[-300:])
    return json.loads(match.group(0))


def normalize(path, stats):
    temp = path + ".norm.mp3"
    filter_arg = (
        f"loudnorm=I={TARGET_I}:TP={TARGET_TP}:LRA={TARGET_LRA}"
        f":measured_I={stats['input_i']}:measured_TP={stats['input_tp']}"
        f":measured_LRA={stats['input_lra']}:measured_thresh={stats['input_thresh']}"
        f":offset={stats['target_offset']}:linear=true:print_format=summary"
    )
    result = subprocess.run(
        [
            FFMPEG, "-hide_banner", "-nostats", "-y", "-i", path,
            "-af", filter_arg, "-ar", "48000",
            "-c:a", "libmp3lame", "-b:a", "192k",
            "-map_metadata", "0", "-id3v2_version", "3",
            temp,
        ],
        capture_output=True, text=True,
    )
    if result.returncode != 0:
        if os.path.exists(temp):
            os.remove(temp)
        raise RuntimeError("encode failed: " + result.stderr[-300:])
    return temp


def protected_ids():
    """Tracks the app is playing or about to play; never swap those files mid-stream."""
    try:
        with urllib.request.urlopen(STATE_URL, timeout=3) as response:
            state = json.load(response)
        ids = set()
        current = state.get("current") or {}
        if current.get("id"):
            ids.add(current["id"])
        for entry in (state.get("queue") or [])[:3]:
            track = entry.get("track") or {}
            if track.get("id"):
                ids.add(track["id"])
        return ids
    except Exception:
        return set()


def main():
    os.nice(19)
    files = sorted(
        (entry for entry in os.scandir(MUSIC_DIR) if entry.name.endswith(".cache")),
        key=lambda entry: entry.stat().st_size,
    )
    log(f"start: {len(files)} files")
    done = skipped = failed = 0
    for index, entry in enumerate(files, 1):
        path = entry.path
        name = entry.name
        track_id = name.split(".", 1)[0]
        age = time.time() - entry.stat().st_mtime
        if age < SKIP_MTIME_SECONDS:
            log(f"[{index}/{len(files)}] skip recent {name} ({age / 60:.0f} min old)")
            skipped += 1
            continue
        if track_id in protected_ids():
            log(f"[{index}/{len(files)}] skip playing/next {name}")
            skipped += 1
            continue
        try:
            stats = measure(path)
            before_i = float(stats["input_i"])
            before_tp = float(stats["input_tp"])
            if abs(before_i - TARGET_I) <= TOLERANCE and before_tp <= TARGET_TP + 1.0:
                log(f"[{index}/{len(files)}] ok {name} I={before_i:.2f} TP={before_tp:.2f}")
                skipped += 1
                continue
            log(f"[{index}/{len(files)}] fixing {name} I={before_i:.2f} TP={before_tp:.2f}")
            temp = normalize(path, stats)
            check = measure(temp)
            after_i = float(check["input_i"])
            after_tp = float(check["input_tp"])
            if abs(after_i - TARGET_I) > 0.8 or after_tp > TARGET_TP + 1.2:
                os.remove(temp)
                log(f"[{index}/{len(files)}] VERIFY FAIL {name} I={after_i:.2f} TP={after_tp:.2f}")
                failed += 1
                continue
            os.replace(temp, path)
            log(f"[{index}/{len(files)}] done {name} {before_i:.2f} -> {after_i:.2f} LUFS, TP {after_tp:.2f}")
            done += 1
        except Exception as error:  # keep going; one bad file must not stop the batch
            for leftover in (path + ".norm.mp3",):
                if os.path.exists(leftover):
                    os.remove(leftover)
            log(f"[{index}/{len(files)}] ERROR {name}: {error}")
            failed += 1
    log(f"finished: normalized={done} skipped={skipped} failed={failed}")


if __name__ == "__main__":
    main()
