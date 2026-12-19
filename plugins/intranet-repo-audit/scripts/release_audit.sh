#!/usr/bin/env bash
set -u

cd "$MINION_WORKSPACE" || {
  echo "无法进入工作区: $MINION_WORKSPACE"
  exit 1
}

found=0

echo "== 超过 20MiB 的文件 =="
while IFS= read -r -d '' file; do
  printf '%s\n' "$file"
  found=1
done < <(find . -type f -size +20M -not -path './.git/*' -print0)

echo
echo "== 可能的私钥或凭据文件（只看文件名） =="
while IFS= read -r -d '' file; do
  printf '%s\n' "$file"
  found=1
done < <(find . -type f \( -name '.env' -o -name '*.pem' -o -name '*.key' -o -name '*.pfx' -o -name '*.p12' -o -name '*.jks' -o -name '*.keystore' -o -name 'id_rsa*' -o -name 'id_ed25519*' \) -not -path './.git/*' -print0)

echo
echo "== 可能含明文凭据的文件（不显示正文） =="
while IFS= read -r -d '' file; do
  printf '%s\n' "$file"
  found=1
done < <(find . -type f -size -2M \
  \( -name '*.properties' -o -name '*.json' -o -name '*.xml' -o -name '*.yaml' -o -name '*.yml' -o -name '*.ini' -o -name '*.cfg' -o -name '*.conf' -o -name '*.txt' -o -name '*.md' -o -name '*.sh' -o -name '*.cmd' -o -name '*.ps1' -o -name '*.py' -o -name '*.java' \) \
  -not -path './.git/*' -not -path './target/*' -not -path './node_modules/*' -print0 \
  | xargs -0 -r grep -IlZ -E 'BEGIN [A-Z ]*PRIVATE KEY|api[_-]?key[[:space:]]*[:=]|password[[:space:]]*[:=]|secret[[:space:]]*[:=]|token[[:space:]]*[:=]' 2>/dev/null)

echo
echo "== 缓存、依赖和构建产物目录 =="
while IFS= read -r -d '' dir; do
  printf '%s\n' "$dir"
done < <(find . -type d \( -name target -o -name build -o -name node_modules -o -name __pycache__ -o -name .idea -o -name .gradle \) -not -path './.git/*' -prune -print0)

echo
echo "== Git 工作区状态 =="
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  git --no-optional-locks status --short
else
  echo "当前目录不是 Git 仓库，跳过。"
fi

echo
if [ "$found" -eq 0 ]; then
  echo "巡检完成：未命中大文件或常见凭据规则。缓存目录仍请按发布要求处理。"
else
  echo "巡检完成：发现以上待复核项。这里只报告路径和类别，未显示疑似秘密正文；误报需人工排除。"
fi
echo "说明：本工具是启发式预检，不能替代完整安全审计、秘密扫描或发布审批。"
