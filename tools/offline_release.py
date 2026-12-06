#!/usr/bin/env python3
"""Build and verify a fully offline Minion JAR update package.

Uses only the Python standard library and local files. It never resolves or downloads
Maven metadata. Direct dependencies are matched to artifacts already in the local repo.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile

JAR_NAME = "minion-0.1.0.jar"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest().upper()


def property_value(value, properties):
    if value is None:
        return ""
    result = value.strip()
    for _ in range(10):
        changed = False
        for key, replacement in properties.items():
            token = "${" + key + "}"
            if token in result:
                result = result.replace(token, replacement)
                changed = True
        if not changed:
            break
    return result


def direct_dependencies(pom_path, repository):
    root = ET.parse(str(pom_path)).getroot()
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    properties = {}
    for element in root.findall("m:properties/*", ns):
        properties[element.tag.split("}")[-1]] = (element.text or "").strip()
    components = []
    missing = []
    for dependency in root.findall("m:dependencies/m:dependency", ns):
        def field(name):
            element = dependency.find("m:" + name, ns)
            return property_value(element.text if element is not None else "", properties)
        group, artifact, version = field("groupId"), field("artifactId"), field("version")
        scope = field("scope") or "compile"
        coordinate = "%s:%s:%s" % (group, artifact, version)
        item = {
            "type": "library",
            "name": artifact,
            "group": group,
            "version": version,
            "scope": scope,
            "purl": "pkg:maven/%s/%s@%s" % (group, artifact, version),
        }
        if scope == "system":
            item["scope"] = "system"
            item["description"] = "JDK-provided system dependency; not bundled"
        elif scope != "test":
            relative = Path(*group.split(".")) / artifact / version / (artifact + "-" + version + ".jar")
            artifact_path = repository / relative
            if not artifact_path.is_file():
                missing.append(coordinate)
                item["hashes"] = []
            else:
                item["hashes"] = [{"alg": "SHA-256", "content": sha256(artifact_path)}]
                item["repositoryPath"] = PurePosixPath(relative).as_posix()
        components.append(item)
    if missing:
        raise RuntimeError("Missing local direct dependency artifacts: " + ", ".join(missing))
    return components


def verify_jar(path):
    with zipfile.ZipFile(str(path)) as archive:
        damaged = archive.testzip()
        if damaged:
            raise RuntimeError("Damaged JAR entry: " + damaged)
        classes = 0
        for info in archive.infolist():
            if not info.filename.endswith(".class") or info.filename.startswith("META-INF/versions/"):
                continue
            classes += 1
            with archive.open(info) as source:
                header = source.read(8)
            if len(header) != 8 or header[:4] != b"\xca\xfe\xba\xbe":
                raise RuntimeError("Invalid class header: " + info.filename)
            major = int.from_bytes(header[6:8], "big")
            if major > 52:
                raise RuntimeError("Class requires newer than JDK 8 (major %d): %s" % (major, info.filename))
        if classes == 0:
            raise RuntimeError("No class files in JAR")


def verification_source():
    return '''#!/usr/bin/env python3
import hashlib
from pathlib import Path, PurePosixPath
import sys
import zipfile

root = Path(__file__).resolve().parent

def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest().upper()

errors = []
for line in (root / "SHA256SUMS.txt").read_text(encoding="utf-8").splitlines():
    if not line.strip():
        continue
    expected, relative = line.split("  ", 1)
    path = root.joinpath(*PurePosixPath(relative).parts)
    if not path.is_file():
        errors.append("missing: " + relative)
    elif sha256(path) != expected:
        errors.append("hash mismatch: " + relative)
jar = root / "payload" / "minion-0.1.0.jar"
if jar.is_file():
    with zipfile.ZipFile(str(jar)) as archive:
        damaged = archive.testzip()
        if damaged:
            errors.append("damaged JAR entry: " + damaged)
        for info in archive.infolist():
            if info.filename.endswith(".class") and not info.filename.startswith("META-INF/versions/"):
                with archive.open(info) as source:
                    header = source.read(8)
                if len(header) == 8 and int.from_bytes(header[6:8], "big") > 52:
                    errors.append("class newer than JDK8: " + info.filename)
                    break
if errors:
    print("OFFLINE PACKAGE VERIFICATION FAILED")
    for error in errors:
        print(error)
    sys.exit(1)
print("OFFLINE PACKAGE VERIFICATION OK")
print("SHA-256 manifests, ZIP/JAR CRC and JDK 8 bytecode are valid.")
'''


MIGRATION = """Minion P2 offline update
========================

1. Close other programs that may lock the Minion JAR.
2. Run Verify-Package.py with a local Python 3 if available. This step is optional;
   Update-Minion.cmd independently verifies the payload SHA-256 with Windows certutil.
3. Run Update-Minion.cmd and select the existing installation directory when asked.
4. The updater backs up the old JAR before replacement. Models, config.properties,
   sessions, workspaces, attachments and local metrics are not deleted or reset.

Configuration migration
-----------------------
No destructive migration is required. The following optional keys default to an empty
value, meaning inherit the current session / parent Agent model:
  model.tier.fast=
  model.tier.strong=
  model.tier.vision=
  model.role.title=
  model.role.compaction=
  model.role.review=

Set these values to an existing model display name in Settings -> Models. Role clients
are created lazily. Missing or invalid role models fall back to the primary model.

Local diagnostics
-----------------
/logs metrics shows local structured aggregates.
/logs metrics-export [workspace-relative-path] exports a redacted JSON summary.
No prompt, model output, tool argument, URL or credential is included in metrics export.

Offline boundary
----------------
This package performs no downloads. Cloud PR services and public-cloud remote tasks are
not part of the update. A real intranet model endpoint and real Windows 7 GUI still need
site acceptance testing; package verification alone does not prove those integrations.
"""


def build(args):
    jar = args.jar.resolve()
    if not jar.is_file():
        raise RuntimeError("JAR not found: " + str(jar))
    verify_jar(jar)
    output = args.output.resolve()
    if output.exists() and not args.force:
        raise RuntimeError("Refusing to overwrite existing package without --force: " + str(output))
    output.parent.mkdir(parents=True, exist_ok=True)
    repository = args.maven_repo.resolve()
    dependencies = direct_dependencies(args.pom.resolve(), repository)
    with tempfile.TemporaryDirectory(prefix="minion-offline-", dir=str(output.parent)) as temporary:
        stage = Path(temporary) / "minion-offline-update"
        payload = stage / "payload"
        payload.mkdir(parents=True)
        target_jar = payload / JAR_NAME
        shutil.copy2(str(jar), str(target_jar))
        jar_hash = sha256(target_jar)
        (payload / (JAR_NAME + ".sha256")).write_text(jar_hash + "  " + JAR_NAME + "\n", encoding="ascii")
        shutil.copy2(str(args.updater.resolve()), str(stage / "Update-Minion.cmd"))
        (stage / "Verify-Package.py").write_text(verification_source(), encoding="utf-8")
        (stage / "UPGRADE-AND-MIGRATION.txt").write_text(MIGRATION, encoding="utf-8")
        sbom = {
            "bomFormat": "CycloneDX",
            "specVersion": "1.4",
            "version": 1,
            "metadata": {
                "component": {"type": "application", "name": "minion", "version": "0.1.0"},
                "properties": [{"name": "resolution", "value": "offline-local-repository-only"}],
            },
            "components": dependencies,
        }
        (stage / "sbom-direct-dependencies.json").write_text(
            json.dumps(sbom, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        files = sorted(path for path in stage.rglob("*") if path.is_file())
        manifest = "".join(sha256(path) + "  " + PurePosixPath(path.relative_to(stage)).as_posix() + "\n"
                           for path in files)
        (stage / "SHA256SUMS.txt").write_text(manifest, encoding="utf-8")
        with zipfile.ZipFile(str(output), "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
            for path in sorted(stage.rglob("*")):
                if path.is_file():
                    archive.write(str(path), PurePosixPath(path.relative_to(stage)).as_posix())
        with zipfile.ZipFile(str(output)) as archive:
            damaged = archive.testzip()
            if damaged:
                raise RuntimeError("Damaged output ZIP entry: " + damaged)
    package_hash = sha256(output)
    output.with_name(output.name + ".sha256").write_text(package_hash + "  " + output.name + "\n", encoding="ascii")
    print("PACKAGE=" + str(output))
    print("JAR_SHA256=" + jar_hash)
    print("ZIP_SHA256=" + package_hash)
    print("DIRECT_DEPENDENCIES=" + str(len(dependencies)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--pom", type=Path, default=Path("pom.xml"))
    parser.add_argument("--maven-repo", type=Path, required=True)
    parser.add_argument("--updater", type=Path, default=Path("tools/win7-updater/Update-Minion.cmd"))
    parser.add_argument("--force", action="store_true")
    args = parser.parse_args()
    try:
        build(args)
    except Exception as error:
        print("ERROR: " + str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
