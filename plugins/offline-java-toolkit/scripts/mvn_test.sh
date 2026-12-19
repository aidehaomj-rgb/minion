#!/usr/bin/env bash
set -u

cd "$MINION_WORKSPACE" || {
  echo "无法进入工作区: $MINION_WORKSPACE"
  exit 1
}
if [ ! -f pom.xml ]; then
  echo "当前工作区没有 pom.xml: $MINION_WORKSPACE"
  exit 1
fi
if ! command -v mvn >/dev/null 2>&1; then
  echo "未在 PATH 找到 mvn，无法离线测试。"
  exit 1
fi

echo "执行固定命令: mvn -o -q test（不跳过测试）"
mvn -o -q test
