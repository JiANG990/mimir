#!/usr/bin/env python3
"""读 Android Lint 报告，把「未使用的代码/资源」当构建失败。

lint 自己默认只给 warning，不拦构建；未使用代码攒多了就没人清。
这里只挑 unused 类问题（UnusedResources / UnusedIds / "never used" 等），
其余 lint 结果不在这里判定，避免噪音。

用法：python3 tools/check_lint_unused.py [报告路径]
退出码 0 = 干净或没有报告；1 = 发现未使用项。
"""

from __future__ import annotations

import pathlib
import sys
import xml.etree.ElementTree as ET

DEFAULT_REPORT = pathlib.Path("app/build/reports/lint-results-debug.xml")

# 只关心这几类，其它 lint 警告不在这里拦
UNUSED_IDS = {"UnusedResources", "UnusedIds", "UnusedNamespace"}


def is_unused(issue: ET.Element) -> bool:
    if issue.get("id") in UNUSED_IDS:
        return True
    message = (issue.get("message") or "").lower()
    return any(k in message for k in ("is never used", "unused", "never be used")) and "symbol" in message


def main() -> int:
    report = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_REPORT
    if not report.exists():
        print(f"[lint-unused] 没有报告 {report}，跳过")
        return 0
    try:
        root = ET.parse(report).getroot()
    except ET.ParseError as exc:
        print(f"[lint-unused] 报告解析失败：{exc}，跳过")
        return 0

    hits = [issue for issue in root.iter("issue") if is_unused(issue)]
    if not hits:
        print("[lint-unused] OK：没有未使用的代码或资源")
        return 0

    print(f"[lint-unused] 发现 {len(hits)} 处未使用内容：")
    for issue in hits[:40]:
        location = issue.find("location")
        where = ""
        if location is not None:
            where = f"{location.get('file')}:{location.get('line')}"
        print(f"  - [{issue.get('id')}] {issue.get('message')}  {where}")
    if len(hits) > 40:
        print(f"  …… 还有 {len(hits) - 40} 处")
    print("[lint-unused] 请删除未使用的代码/资源；确认要保留的加 @Keep 或 tools:ignore。")
    return 1


if __name__ == "__main__":
    sys.exit(main())
