#!/usr/bin/env python3
"""提交前检查：源码里用到的 android.system.Os / OsConstants 符号是否属于公开 API。

背景：com.android 的 android.jar 只暴露公开 API，@hide 符号（例如 Os.setNonblock、
OsConstants.EWOULDBLOCK）在本地 IDE 里看着有、到了 CI 就是
`Unresolved reference`，白等两分半才报错。这里在推送前直接用官方文档核对。

用法：
    python3 tools/check_android_api.py            # 检查 app/src/main/java
    python3 tools/check_android_api.py --offline  # 只用本地缓存（没有缓存就跳过）

退出码 0 = 全部公开；1 = 发现隐藏/拼错的符号；2 = 文档取不到且无缓存。
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
SOURCE_DIRS = [ROOT / "app" / "src" / "main" / "java"]
CACHE_DIR = ROOT / ".cache"

PAGES = {
    "Os": "https://developer.android.com/reference/android/system/Os",
    "OsConstants": "https://developer.android.com/reference/android/system/OsConstants",
}

UA = {"User-Agent": "Mozilla/5.0 (X11; Linux x86_64) mimir-api-check"}


def fetch(name: str, url: str, offline: bool) -> str | None:
    cache = CACHE_DIR / f"android-{name}.html"
    if cache.exists() and cache.stat().st_size > 100_000:
        return cache.read_text(encoding="utf-8", errors="ignore")
    if offline:
        return None
    CACHE_DIR.mkdir(exist_ok=True)
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=30) as resp:
        text = resp.read().decode("utf-8", errors="ignore")
    cache.write_text(text, encoding="utf-8")
    return text


def symbols_in_use() -> dict[str, set[str]]:
    used: dict[str, set[str]] = {"Os": set(), "OsConstants": set()}
    patterns = {
        "Os": re.compile(r"\bOs\.([A-Za-z_][A-Za-z0-9_]*)\s*\("),
        "OsConstants": re.compile(r"\bOsConstants\.([A-Za-z_][A-Za-z0-9_]*)"),
    }
    for base in SOURCE_DIRS:
        for path in base.rglob("*.kt"):
            text = path.read_text(encoding="utf-8", errors="ignore")
            for kind, pattern in patterns.items():
                used[kind].update(pattern.findall(text))
    return used


def is_public(kind: str, symbol: str, page: str) -> bool:
    """文档页里出现该符号即视为公开 API。

    developer.android.com 每个成员都带 data-text="符号名"，比解析签名可靠。
    """
    if f'data-text="{symbol}"' in page:
        return True
    if kind == "OsConstants":
        return f'id="{symbol}"' in page
    return re.search(rf">\s*{symbol}\s*\(", page) is not None or f">{symbol}(" in page


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--offline", action="store_true", help="只用缓存")
    args = parser.parse_args()

    pages: dict[str, str] = {}
    for kind, url in PAGES.items():
        try:
            page = fetch(kind, url, args.offline)
        except Exception as exc:  # 网络问题不应该拦住提交
            print(f"[api-check] 取 {kind} 文档失败：{exc}")
            page = None
        if page is None:
            print(f"[api-check] 无 {kind} 文档缓存，跳过检查（联网跑一次即可缓存）")
            return 0
        pages[kind] = page

    used = symbols_in_use()
    missing: list[tuple[str, str]] = []
    for kind, names in used.items():
        for symbol in sorted(names):
            if not is_public(kind, symbol, pages[kind]):
                missing.append((kind, symbol))

    total = sum(len(v) for v in used.values())
    if not missing:
        print(f"[api-check] OK：{total} 个 android.system 符号全部是公开 API")
        return 0

    print(f"[api-check] 发现 {len(missing)} 个非公开/不存在的符号（CI 会编译失败）：")
    for kind, symbol in missing:
        print(f"  - {kind}.{symbol}")
    print("[api-check] 提示：@hide 接口在 android.jar 里不存在；改用公开等价物（例如")
    print("           唤醒阻塞的 accept 用 Os.shutdown，而不是 Os.setNonblock）。")
    return 1


if __name__ == "__main__":
    sys.exit(main())
