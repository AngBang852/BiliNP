#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Kotlin 大文件守卫（2026-12-31 防回涨）。

背景：2026-12-30 审核修复之后做了八轮拆分（FrameBlender / AdblockSites / UiRenderer /
SponsorUi / HostSettingsEntry / PendantLayer / NativeHostLiquidDock），大文件从 2120 压到 ~1320。
这个脚本防止以后又悄悄长回去。

规则（只扫 app/src/main/kotlin 下的 *.kt）：
  * 行数 > WARN（默认 800）  → WARN
  * 行数 > ERROR（默认 1200）→ ERROR，除非文件头 40 行内有一行理由标记：
        size-ok: <为什么可以这么大>
    （注释里的 `size-ok:` 也算；例如 `// size-ok: 键/模式数据表，按主题不再硬拆`）

退出码：0 = 没有 ERROR（有 WARN 也算通过）；1 = 有未说明的超大文件。
CI / 本地用法：
  python tools/check_file_size.py
  python tools/check_file_size.py --warn 800 --error 1200 --top 15
  python tools/check_file_size.py --all      # 列出全部 WARN 文件
"""
import argparse
import io
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "app", "src", "main", "kotlin")
MARKER = re.compile(r"size-ok\s*[:：]\s*(\S.*)")


def scan(warn: int, error: int, top: int, show_all: bool) -> int:
    files = []
    for dirpath, _dirs, names in os.walk(SRC):
        for n in names:
            if n.endswith(".kt"):
                files.append(os.path.join(dirpath, n))
    if not files:
        print("check_file_size: no .kt under", SRC)
        return 2
    stats = []
    for f in files:
        lines = io.open(f, encoding="utf-8", errors="replace").read().splitlines()
        reason = ""
        for l in lines[:40]:
            m = MARKER.search(l)
            if m:
                reason = m.group(1).strip()
                break
        rel = os.path.relpath(f, ROOT).replace("\\", "/")
        stats.append((len(lines), rel, reason))
    stats.sort(reverse=True)

    warns = [(n, r) for n, r, _ in stats if warn < n <= error]
    errors = [(n, r) for n, r, why in stats if n > error and not why]
    oks = [(n, r, why) for n, r, why in stats if n > error and why]

    print("check_file_size: %d files, thresholds warn>%d error>%d" % (len(files), warn, error))
    print("top %d:" % min(top, len(stats)))
    for n, r, why in stats[:top]:
        tag = "OK" if n > error and why else ("WARN" if n > warn else "")
        print("  %5d  %-64s %s" % (n, r, tag))
    if oks:
        print("over %d but size-ok (理由已写):" % error)
        for n, r, why in oks:
            print("  %5d  %s\n         size-ok: %s" % (n, r, why))
    if warns:
        print("WARN (>%d): %d 个" % (warn, len(warns)))
        for n, r in (warns if show_all else warns[:top]):
            print("  %5d  %s" % (n, r))
        if not show_all and len(warns) > top:
            print("  …（--all 看全部）")
    if errors:
        print("ERROR (>%d 且没写 size-ok 理由): %d 个" % (error, len(errors)))
        for n, r in errors:
            print("  %5d  %s" % (n, r))
        print("  修法：拆文件，或在文件头 40 行内加一行 `// size-ok: <为什么可以这么大>`")
        return 1
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description="Kotlin file-size guard")
    ap.add_argument("--warn", type=int, default=800)
    ap.add_argument("--error", type=int, default=1200)
    ap.add_argument("--top", type=int, default=10)
    ap.add_argument("--all", action="store_true", help="list all WARN files")
    a = ap.parse_args()
    return scan(a.warn, a.error, a.top, a.all)


if __name__ == "__main__":
    sys.exit(main())
