#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
npdata.py —— 哔哩NP 数据仓库工具（恢复版壳）

背景：原始 tools/npdata.py 源码在某次外部同步/清理中丢失，但编译产物
      tools/__pycache__/npdata.cpython-312.pyc（92293 字节）仍在。
      本文件只是加载那个 .pyc 并转发 CLI，功能与原来完全一致。

用法（和原来一样）：
    python tools/npdata.py fetch-skins
    python tools/npdata.py fetch-dcards
    python tools/npdata.py build
    python tools/npdata.py fetch-media --what videos --play-version
    python tools/npdata.py verify
    python tools/npdata.py stats

注意：依赖 tools/npdata_impl.pyc（Python 3.12 字节码），不要删。
      如果将来拿到原始 .py 源码，直接覆盖本文件即可。
"""
import importlib.util
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
PYC = HERE / "npdata_impl.pyc"

if not PYC.exists():
    sys.stderr.write(
        "缺少 tools/npdata_impl.pyc，无法运行。\n"
        "请从备份恢复 npdata.cpython-312.pyc 并复制为 tools/npdata_impl.pyc\n"
    )
    sys.exit(2)

spec = importlib.util.spec_from_file_location("npdata_impl", PYC)
mod = importlib.util.module_from_spec(spec)
sys.modules["npdata_impl"] = mod
spec.loader.exec_module(mod)

if __name__ == "__main__":
    mod.main()
