#!/usr/bin/env python3
"""Measure actual presentation times of the OpenRadian video SurfaceView via ADB."""
import argparse
import collections
import json
import re
import shlex
import statistics
import subprocess
import time
from pathlib import Path


def adb(command):
    return subprocess.check_output(
        ["adb", "shell", command], text=True, encoding="utf-8", errors="replace"
    )


def video_layer():
    matches = []
    for layer in adb("dumpsys SurfaceFlinger --list").splitlines():
        if layer.startswith("SurfaceView[") and "com.opendive.app.CameraActivity" in layer:
            matches.append(layer.strip())
    if matches:
        return next((layer for layer in reversed(matches) if "(BLAST)" in layer), matches[-1])
    raise SystemExit("Open a live viewfinder before sampling.")


def snapshot(command):
    rows = [line.split() for line in adb(command).splitlines()
            if re.fullmatch(r"\s*\d+(?:\s+\d+){0,2}\s*", line)]
    periods = [int(row[0]) for row in rows if len(row) == 1]
    if not periods:
        raise SystemExit("This device did not return SurfaceFlinger latency data for the video layer.")
    timestamps = set()
    for row in rows:
        if len(row) == 3:
            present = int(row[1])
            if 0 < present < 2**63 - 1:
                timestamps.add(present)
    return periods[0], timestamps


def measure(seconds):
    command = "dumpsys SurfaceFlinger --latency " + shlex.quote(video_layer())
    period, existing = snapshot(command)
    baseline = max(existing, default=0)
    periods = {period}
    observed = set()
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        time.sleep(min(1.0, max(0, deadline - time.monotonic())))
        period, timestamps = snapshot(command)
        periods.add(period)
        observed.update(present for present in timestamps if present > baseline)
    presents = sorted(observed)
    if len(presents) < 30:
        raise SystemExit("Insufficient presentation data. Keep the viewfinder playing during the sample.")
    gaps = [(later - earlier) / 1e6 for earlier, later in zip(presents, presents[1:])]
    percentiles = statistics.quantiles(gaps, n=100, method="inclusive")
    result = {
        "seconds": round(sum(gaps) / 1_000, 3),
        "frames": len(presents),
        "refresh_hz": sorted(round(1e9 / period, 2) for period in periods if period),
        "present_fps": round(1_000 / statistics.mean(gaps), 3),
        "p50_ms": round(statistics.median(gaps), 3),
        "p95_ms": round(percentiles[94], 3),
        "p99_ms": round(percentiles[98], 3),
        "max_ms": round(max(gaps), 3),
    }
    if len(periods) == 1 and period > 0:
        result["intervals_by_refresh_cycle"] = dict(
            sorted(collections.Counter(round(gap * 1e6 / period) for gap in gaps).items())
        )
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    if args.seconds < 5:
        parser.error("Use at least five seconds.")
    report = json.dumps(measure(args.seconds), indent=2)
    if args.report:
        args.report.write_text(report + "\n", encoding="utf-8")
    print(report)


if __name__ == "__main__":
    main()
