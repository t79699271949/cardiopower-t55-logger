import re
import sys

path = sys.argv[1]
text = open(path, encoding="utf-8", errors="replace").read()
lines = text.splitlines()

# 1) формирование кадра
for key in ["writePayload", "FITSHOW_PKT_HEADER", "FITSHOW_PKT_FOOTER", "scheduleWrite", "onCharacteristicChanged"]:
    idx = [i for i, l in enumerate(lines) if key in l]
    print(f"\n===== {key}: строки {idx[:6]}")
    for i in idx[:2]:
        lo, hi = max(0, i - 3), min(len(lines), i + 25)
        for n in range(lo, hi):
            print(f"{n+1:5}| {lines[n]}")
        print("   ---")
