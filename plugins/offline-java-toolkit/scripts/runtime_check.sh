#!/usr/bin/env bash
set -u

missing=0

echo "== Java =="
if command -v java >/dev/null 2>&1; then
  java -version 2>&1
else
  echo "未在 PATH 找到 java。内网请使用随包或指定的 JDK 8。"
  missing=1
fi

echo
echo "== Maven =="
if command -v mvn >/dev/null 2>&1; then
  mvn -version 2>&1
else
  echo "未在 PATH 找到 mvn。离线构建前请配置 Maven 和本地依赖仓库。"
  missing=1
fi

echo
echo "== Git =="
if command -v git >/dev/null 2>&1; then
  git --version
else
  echo "未在 PATH 找到 git。"
  missing=1
fi

echo
echo "== Bash =="
echo "${BASH_VERSION:-unknown}"

echo
if [ "$missing" -ne 0 ]; then
  echo "环境检查未通过：先补齐上述运行时，再执行离线构建。"
else
  echo "环境检查完成：Java、Maven、Git 和 Bash 均可用。离线依赖是否齐全需通过实际构建确认。"
fi

exit "$missing"
