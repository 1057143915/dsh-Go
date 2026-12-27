#!/usr/bin/env python3
"""把「终端权限」入口注入设置页。

`app/lib/ui/settings/settings_screen.dart` 是上游文件，改动频繁。fork 在这里
加了一个入口，每两天同步上游时都会在同一段代码上撞冲突。所以这个入口不再
写在源码里，而是由本脚本在**合并后、构建前**注射进去：

- 幂等：已经存在就直接退出，可以反复跑；
- 锚点取 `SettingsPageId.webSearch` 那个 tile，它比行号稳定；
- 找不到锚点就报错退出，让 CI 红掉，而不是静默产出一个没有入口的包。
"""

from __future__ import annotations

import pathlib
import sys

TARGET = pathlib.Path("app/lib/ui/settings/settings_screen.dart")

IMPORT_ANCHOR = "import '../phone/phone_control_screen.dart';"
IMPORT_LINE = "import '../phone/shell_permissions_page.dart';"

# 上游设置页里「能力」分组中第一个稳定存在的条目。
TILE_ANCHOR = "icon: AppIcons.webSearch,"

TILE = """            SettingsTile(
              icon: Icons.terminal,
              tint: SettingsHues.abilities,
              title: '终端权限',
              value: Text(switch (phone?.status.shell.mode ?? 'original') {
                'safe' => '安全模式',
                'full' => '高危模式',
                _ => '原版模式',
              }),
              onTap: () => _push(context, const ShellPermissionsPage()),
            ),
"""

MARK = "ShellPermissionsPage"


def main() -> int:
    if not TARGET.is_file():
        print(f"missing {TARGET}", file=sys.stderr)
        return 1

    text = TARGET.read_text(encoding="utf-8")
    if MARK in text:
        print("settings entry already present, nothing to do")
        return 0

    # 1) import
    if IMPORT_LINE not in text:
        if IMPORT_ANCHOR not in text:
            print(f"import anchor not found: {IMPORT_ANCHOR}", file=sys.stderr)
            return 1
        text = text.replace(IMPORT_ANCHOR, IMPORT_ANCHOR + "\n" + IMPORT_LINE, 1)

    # 2) tile：插到 webSearch 那个 SettingsTile 之前
    idx = text.find(TILE_ANCHOR)
    if idx < 0:
        print(f"tile anchor not found: {TILE_ANCHOR}", file=sys.stderr)
        return 1
    head = text.rfind("SettingsTile(", 0, idx)
    if head < 0:
        print("SettingsTile( before the anchor not found", file=sys.stderr)
        return 1
    line_start = text.rfind("\n", 0, head) + 1
    text = text[:line_start] + TILE + text[line_start:]

    TARGET.write_text(text, encoding="utf-8")
    print("settings entry injected")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
