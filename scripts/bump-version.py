#!/usr/bin/env python3
"""version.properties 的唯一修改入口。

用法:
    scripts/bump-version.py patch|minor|major|none   升版本并打印结果
    scripts/bump-version.py show                      只打印当前版本（X.Y.Z）

规则（与 AGENTS.md 一致）:
  - 默认每次构建只升 patch；minor / major 只在明确要求时才升
  - code（Android versionCode）每次改动都 +1，永不随版本号回落，
    否则覆盖安装会被系统拒绝（INSTALL_FAILED_VERSION_DOWNGRADE）
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
PROPS = ROOT / "version.properties"


def load():
    text = PROPS.read_text(encoding="utf-8")
    vals = {k: int(v) for k, v in re.findall(r"^(major|minor|patch|code)=(\d+)$", text, re.M)}
    missing = {"major", "minor", "patch", "code"} - vals.keys()
    if missing:
        sys.exit(f"version.properties 缺少字段: {', '.join(sorted(missing))}")
    return text, vals


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    mode = sys.argv[1]

    text, vals = load()

    if mode == "show":
        print(f"{vals['major']}.{vals['minor']}.{vals['patch']}")
        return

    if mode not in ("major", "minor", "patch", "none"):
        sys.exit("用法: scripts/bump-version.py patch|minor|major|none|show")

    if mode == "major":
        vals["major"] += 1
        vals["minor"] = 0
        vals["patch"] = 0
    elif mode == "minor":
        vals["minor"] += 1
        vals["patch"] = 0
    elif mode == "patch":
        vals["patch"] += 1

    if mode != "none":
        vals["code"] += 1

    new = re.sub(
        r"^(major|minor|patch|code)=\d+$",
        lambda m: f"{m.group(1)}={vals[m.group(1)]}",
        text,
        flags=re.M,
    )
    PROPS.write_text(new, encoding="utf-8")
    print(f"版本: {vals['major']}.{vals['minor']}.{vals['patch']}  (versionCode={vals['code']})")


if __name__ == "__main__":
    main()
