#!/usr/bin/env python3
"""The slowest steps of the last `gradlew --profile`, for the log of the workflow."""
import glob, os, re

root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
reports = sorted(glob.glob(root + "/build/reports/profile/*.html"), key=os.path.getmtime)
rows = {}
for name, time in re.findall(r'<td[^>]*>([^<]{3,120})</td>\s*<td class="numeric">([^<]+)</td>', open(reports[-1]).read() if reports else ""):
    units = {"h": 3600, "m": 60, "s": 1}
    rows[name.strip()] = sum(float(n) * units[u] for n, u in re.findall(r"([\d.]+)([hms])(?![a-z])", time))
for name, s in sorted(rows.items(), key=lambda r: -r[1])[:20]:
    print(f"{s:7.1f} s  {name}")
