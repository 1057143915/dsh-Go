#!/usr/bin/env python3
"""让宠物站在只读条上（不再悬空）。

`app/lib/ui/chat/chat_screen.dart` 是上游文件，改动频繁。fork 在这里把只读条
包一层 PetPerch，每两天同步上游时都会在同一段代码上撞冲突。所以这处改动不
写在源码里，而是由本脚本在**合并后、构建前**注射进去：

- 幂等：已经包过了就直接退出，可以反复跑；
- 锚点取 `if (readOnly) ... const ReadOnlyBar()` 这段，比行号稳定；
- 找不到锚点就报错退出，让 CI 红掉，而不是静默产出一个宠物悬空的包。

PerchKind.composer 的注释就写着「the read-only bar in its place」，正是为
这个位置准备的。
"""

from __future__ import annotations

import pathlib
import sys

TARGET = pathlib.Path("app/lib/ui/chat/chat_screen.dart")

OLD = "const ReadOnlyBar()"
NEW = "const PetPerch(kind: PerchKind.composer, child: ReadOnlyBar())"
# 上游把只读条挪走/改名时，宁可报错也不要静默漏掉；这个标记用来判幂等。
MARK = "const PetPerch(kind: PerchKind.composer, child: ReadOnlyBar())"


def main() -> int:
    if not TARGET.is_file():
        print(f"missing {TARGET}", file=sys.stderr)
        return 1

    text = TARGET.read_text(encoding="utf-8")
    if MARK in text:
        print("readonly perch already present, nothing to do")
        return 0

    # 上游可能已把悬空问题自己修了：如果这行已经包在任意 PetPerch 里，就别重复包。
    head = text.find(OLD)
    if head < 0:
        print(f"anchor not found: {OLD} (upstream may have renamed it)", file=sys.stderr)
        return 1
    line_start = text.rfind("\n", 0, head) + 1
    prev = text[max(0, line_start - 120):line_start]
    if "PetPerch(" in prev.split("\n")[-1]:
        print("readonly bar already perched by upstream, nothing to do")
        return 0

    text = text[:head] + NEW + text[head + len(OLD):]
    TARGET.write_text(text, encoding="utf-8")
    print("readonly perch injected")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
