#!/usr/bin/env bash
set -u

cd "$MINION_WORKSPACE" || {
  echo "无法进入工作区: $MINION_WORKSPACE"
  exit 1
}

if ! git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  echo "当前工作区不是 Git 仓库: $MINION_WORKSPACE"
  exit 0
fi

echo "== 分支与工作区状态 =="
git --no-optional-locks status --short --branch

echo
echo "== 最近提交 =="
git --no-optional-locks log -1 --pretty=format:'%h %ad %s' --date=short || true
echo

echo
echo "== 未暂存变更统计 =="
git --no-optional-locks diff --stat

echo
echo "== 未暂存文件 =="
git --no-optional-locks diff --name-status

echo
echo "== 已暂存变更统计 =="
git --no-optional-locks diff --cached --stat

echo
echo "== 已暂存文件 =="
git --no-optional-locks diff --cached --name-status

echo
echo "说明：以上均为只读结果；未执行 fetch、pull、push、commit、checkout 或 reset。"
