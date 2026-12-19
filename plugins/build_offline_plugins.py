#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build Minion offline plugin archives using only the Python standard library (Python 3.7+)."""

import hashlib
import json
import re
import shutil
import zipfile
from pathlib import Path

PLUGIN_IDS = ("intranet-repo-audit", "offline-java-toolkit", "intranet-office-workflows")
EXCLUDED_INTEGRITY = {".minion-plugin/plugin.json", ".minion-plugin/signature.sig", "signature.sig"}
SEMVER = re.compile(r"^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-[0-9A-Za-z.-]+)?$")
TOOL_NAME = re.compile(r"^[A-Za-z][A-Za-z0-9_]{0,39}$")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while True:
            block = stream.read(1024 * 1024)
            if not block:
                break
            digest.update(block)
    return digest.hexdigest()


def read_json(path):
    with path.open("r", encoding="utf-8") as stream:
        return json.load(stream)


def files_of(plugin_dir):
    files = []
    for path in plugin_dir.rglob("*"):
        relative = path.relative_to(plugin_dir).as_posix()
        if path.is_symlink():
            raise ValueError("插件包含符号链接: " + relative)
        if path.is_dir():
            if path.name == "__pycache__":
                raise ValueError("插件包含 __pycache__: " + relative)
            continue
        if not path.is_file():
            raise ValueError("插件包含非普通文件: " + relative)
        if path.suffix.lower() in (".pyc", ".pyo"):
            raise ValueError("插件包含 Python 字节码缓存: " + relative)
        files.append(path)
    return sorted(files, key=lambda item: item.relative_to(plugin_dir).as_posix())


def check_frontmatter(path, required):
    text = path.read_text(encoding="utf-8")
    if not text.startswith("---") or "\n---" not in text[3:]:
        raise ValueError("frontmatter 不完整: " + str(path))
    for key in required:
        if not re.search(r"(?m)^" + re.escape(key) + r"\s*:", text):
            raise ValueError("frontmatter 缺少 " + key + ": " + str(path))


def validate_plugin(plugin_dir):
    manifest_path = plugin_dir / ".minion-plugin" / "plugin.json"
    manifest = read_json(manifest_path)
    if manifest.get("name") != plugin_dir.name:
        raise ValueError("manifest.name 与目录名不一致: " + plugin_dir.name)
    if not SEMVER.match(str(manifest.get("version", ""))):
        raise ValueError("插件版本不是语义化版本: " + plugin_dir.name)

    tools_dir = plugin_dir / "tools"
    declarations = []
    if tools_dir.is_dir():
        declarations = sorted(tools_dir.glob("*.json"))
    if len(declarations) > 16:
        raise ValueError("脚本工具超过 16 个: " + plugin_dir.name)
    for declaration_path in declarations:
        declaration = read_json(declaration_path)
        name = declaration.get("name", "")
        if not TOOL_NAME.match(name):
            raise ValueError("工具名无效: " + str(declaration_path))
        if declaration.get("runtime") not in ("python", "cmd", "powershell", "bash"):
            raise ValueError("运行时无效: " + str(declaration_path))
        entry = declaration.get("entry", "")
        entry_path = (plugin_dir / entry).resolve()
        if not entry or plugin_dir.resolve() not in entry_path.parents or not entry_path.is_file():
            raise ValueError("脚本入口无效: " + str(declaration_path))
        parameters = declaration.get("parameters", {})
        if parameters.get("type") != "object" or not isinstance(parameters.get("properties"), dict):
            raise ValueError("工具 parameters 不是带 properties 的对象: " + str(declaration_path))
        for required in parameters.get("required", []):
            if required not in parameters["properties"]:
                raise ValueError("required 参数未声明: " + str(declaration_path))
        if declaration.get("readOnly") is False and declaration.get("highRisk") is not True:
            raise ValueError("非只读工具必须 highRisk=true: " + str(declaration_path))

    for skill in (plugin_dir / "skills").rglob("SKILL.md") if (plugin_dir / "skills").is_dir() else []:
        check_frontmatter(skill, ("name", "description"))
    for command in (plugin_dir / "commands").glob("*.md") if (plugin_dir / "commands").is_dir() else []:
        check_frontmatter(command, ("description",))
    for agent in (plugin_dir / "agents").glob("*.md") if (plugin_dir / "agents").is_dir() else []:
        check_frontmatter(agent, ("name", "description"))
    return manifest_path, manifest


def write_integrity(manifest_path, manifest, plugin_dir, files):
    integrity = {}
    for path in files:
        relative = path.relative_to(plugin_dir).as_posix()
        if relative not in EXCLUDED_INTEGRITY:
            integrity[relative] = sha256(path)
    manifest["integrity"] = integrity
    with manifest_path.open("w", encoding="utf-8", newline="\n") as stream:
        json.dump(manifest, stream, ensure_ascii=False, indent=2, sort_keys=False)
        stream.write("\n")


def write_archive(plugin_dir, files, output):
    with zipfile.ZipFile(str(output), "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for path in files:
            relative = path.relative_to(plugin_dir).as_posix()
            info = zipfile.ZipInfo(plugin_dir.name + "/" + relative, date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o100644 << 16
            archive.writestr(info, path.read_bytes())


def main():
    root = Path(__file__).resolve().parent.parent
    output_dir = root / "dist" / "minion-plugins"
    output_dir.mkdir(parents=True, exist_ok=True)
    archives = []
    for plugin_id in PLUGIN_IDS:
        plugin_dir = root / "plugins" / plugin_id
        manifest_path, manifest = validate_plugin(plugin_dir)
        files = files_of(plugin_dir)
        write_integrity(manifest_path, manifest, plugin_dir, files)
        manifest_path, manifest = validate_plugin(plugin_dir)
        files = files_of(plugin_dir)
        version = manifest["version"]
        output = output_dir / (plugin_id + "-" + version + ".zip")
        write_archive(plugin_dir, files, output)
        archives.append(output)
        print("已生成 {}（{} 个文件，{} 个 integrity 条目）".format(
            output.name, len(files), len(manifest["integrity"])))

    shutil.copyfile(str(root / "plugins" / "README.md"), str(output_dir / "README.md"))
    sums = ["{}  {}".format(sha256(path), path.name) for path in archives]
    with (output_dir / "SHA256SUMS.txt").open("w", encoding="utf-8", newline="\n") as stream:
        stream.write("\n".join(sums) + "\n")
    print("输出目录: " + str(output_dir))


if __name__ == "__main__":
    main()
