$ErrorActionPreference = "Stop"
Set-StrictMode -Version 2.0
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$Version = ([IO.File]::ReadAllText((Join-Path $PSScriptRoot "../../docs/update-package-version.txt"))).Trim()
if ($Version -ne "2.4.15") { throw "Expected update version 2.4.15, found $Version" }
$BaseVersion = "2.4.14"
$Root = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$ProjectBase = Split-Path -Parent $Root
$Jdk = Join-Path $ProjectBase ".build-tools/jdk8-full-v43"
$Java = Join-Path $Jdk "bin/java.exe"
$Javac = Join-Path $Jdk "bin/javac.exe"
$BaseJar = Join-Path $Root "target/final-v2414-package-verify/install/minion-0.1.0.jar"
$TargetJar = Join-Path $Root "target/minion-0.1.0.jar"
$Stamp = Get-Date -Format "yyyyMMdd"
$Work = Join-Path $Root ("target/v2415-package-" + [guid]::NewGuid().ToString("N").Substring(0, 8))
$PackageDir = Join-Path $Work "package"
$Payload = Join-Path $PackageDir "payload"
$Sources = Join-Path $Work "sources"
$Verify = Join-Path $Work "verify"
$Name = "minion-win7-v2.4.15-small-from-v2.4.14-$Stamp"
$Archive = Join-Path $Work "$Name.zip"
$Delivery = Join-Path $Root "target/updates/v2415"

function Sha256([string]$Path) {
    $stream = [IO.File]::OpenRead($Path)
    try {
        $sha = [Security.Cryptography.SHA256]::Create()
        try { return ([BitConverter]::ToString($sha.ComputeHash($stream))).Replace("-", "").ToLowerInvariant() }
        finally { $sha.Dispose() }
    } finally { $stream.Dispose() }
}

function Sidecar([string]$Path) {
    [IO.File]::WriteAllText("$Path.sha256", (Sha256 $Path) + [Environment]::NewLine, [Text.Encoding]::ASCII)
}

function ManifestMap([string]$Path) {
    $map = New-Object 'System.Collections.Generic.Dictionary[string,string]' ([StringComparer]::Ordinal)
    foreach ($line in [IO.File]::ReadAllLines($Path, [Text.Encoding]::UTF8)) {
        if ($line.Length -lt 66 -or $line[64] -ne [char]9) { throw "Invalid manifest line: $line" }
        $map[$line.Substring(65)] = $line.Substring(0, 64)
    }
    return $map
}

foreach ($required in @($Java, $Javac, $BaseJar, $TargetJar,
                        (Join-Path $PSScriptRoot "JarPatchApplier.java"),
                        (Join-Path $PSScriptRoot "JarEntryVerifier.java"))) {
    if (-not (Test-Path -LiteralPath $required)) { throw "Missing required file: $required" }
}
New-Item -ItemType Directory -Force -Path $PackageDir, $Payload, $Sources, $Verify | Out-Null

Copy-Item -LiteralPath (Join-Path $PSScriptRoot "JarPatchApplier.java") -Destination $Sources
Copy-Item -LiteralPath (Join-Path $PSScriptRoot "JarEntryVerifier.java") -Destination $Sources

$UpdaterJava = @'
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.zip.*;

public final class MinionSmallUpdate {
    private static final String VERSION = "2.4.15";
    private static final String BASE_VERSION = "2.4.14";
    private static final String[] PAYLOAD = {
        "JarPatchApplier.class", "JarEntryVerifier.class", "MinionSmallUpdate.class",
        "entries-patch.zip", "v2414-entries.tsv", "v2415-entries.tsv"
    };
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static void main(String[] args) {
        try {
            if (args.length < 2 || !Arrays.asList("verify", "check", "apply").contains(args[0]))
                throw new IOException("Usage: verify <payload> | check/apply <payload> <installation>");
            Path payload = Paths.get(args[1]).toRealPath();
            verifyPayload(payload);
            if ("verify".equals(args[0])) {
                System.out.println("Package SHA-256 checks passed; no installed files changed.");
                return;
            }
            if (args.length != 3) throw new IOException("Installation directory is required.");
            Path root = Paths.get(args[2]).toRealPath();
            Path jar = root.resolve("minion-0.1.0.jar");
            if (!Files.isRegularFile(jar)) throw new IOException("No minion-0.1.0.jar in " + root);
            Map<String,String> actual = entries(jar);
            Map<String,String> base = manifest(payload.resolve("v2414-entries.tsv"));
            Map<String,String> target = manifest(payload.resolve("v2415-entries.tsv"));
            if (actual.equals(target)) {
                System.out.println("Already Minion " + VERSION + ". No files changed.");
                return;
            }
            if (!actual.equals(base)) {
                throw new IOException("This package only accepts the exact Minion " + BASE_VERSION
                        + " JAR. The selected JAR content does not match that baseline.");
            }
            System.out.println("Detected exact Minion " + BASE_VERSION + " JAR; ready to update to " + VERSION + ".");
            if ("check".equals(args[0])) return;
            Path lock = root.resolve(".minion-update.lock");
            FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                FileLock held = channel.tryLock();
                if (held == null) throw new IOException("Another Minion update is running.");
                try { apply(payload, root, jar, target); }
                finally { held.release(); }
            } finally {
                channel.close();
                Files.deleteIfExists(lock);
            }
        } catch (Exception failed) {
            System.err.println("UPDATE FAILED: " + failed.getMessage());
            System.exit(1);
        }
    }

    private static void apply(Path payload, Path root, Path jar, Map<String,String> target) throws Exception {
        String before = hash(jar);
        Path backupDir = root.resolve("backup");
        Files.createDirectories(backupDir);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        Path backup = backupDir.resolve("minion-0.1.0.jar.pre-v" + VERSION + "-" + stamp
                + "-" + UUID.randomUUID().toString().substring(0, 8) + ".bak");
        Files.copy(jar, backup);
        if (!before.equals(hash(backup))) throw new IOException("Backup validation failed.");

        Path staged = Files.createTempFile(root, ".minion-v2415-", ".new");
        boolean replaced = false;
        try {
            JarPatchApplier.main(new String[] {jar.toString(),
                    payload.resolve("entries-patch.zip").toString(), staged.toString(),
                    payload.resolve("v2415-entries.tsv").toString()});
            verifyExact(staged, target);
            if (!before.equals(hash(jar))) throw new IOException("Installed JAR changed during update.");
            move(staged, jar);
            replaced = true;
            verifyExact(jar, target);
            System.out.println("Minion " + VERSION + " update completed successfully.");
            System.out.println("Previous JAR backup: " + backup);
        } catch (Exception failed) {
            boolean intact = false;
            try { intact = before.equals(hash(jar)); } catch (Exception ignored) { }
            if (!replaced && intact) {
                throw new IOException("Could not replace minion-0.1.0.jar. Close every Minion process and retry; "
                        + "the original JAR is unchanged. Cause: " + failed.getMessage(), failed);
            }
            if (replaced || !intact) {
                Path restore = Files.createTempFile(root, ".minion-restore-", ".new");
                try {
                    Files.copy(backup, restore, StandardCopyOption.REPLACE_EXISTING);
                    move(restore, jar);
                    if (!before.equals(hash(jar))) throw new IOException("Restored JAR hash differs.");
                    System.err.println("Previous JAR restored from backup.");
                } catch (Exception restoreFailed) {
                    throw new IOException(failed.getMessage() + "; automatic restore failed. Backup: " + backup,
                            restoreFailed);
                } finally { Files.deleteIfExists(restore); }
            }
            throw failed;
        } finally { Files.deleteIfExists(staged); }
    }

    private static void move(Path source, Path target) throws IOException {
        try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void verifyPayload(Path payload) throws Exception {
        for (String name : PAYLOAD) {
            Path file = payload.resolve(name), sidecar = payload.resolve(name + ".sha256");
            if (!Files.isRegularFile(file) || !Files.isRegularFile(sidecar))
                throw new IOException("Incomplete payload: " + name);
            String expected = new String(Files.readAllBytes(sidecar), StandardCharsets.US_ASCII).trim();
            if (!expected.matches("[0-9a-fA-F]{64}") || !expected.equalsIgnoreCase(hash(file)))
                throw new IOException("Payload hash mismatch: " + name);
        }
    }

    private static void verifyExact(Path jar, Map<String,String> expected) throws Exception {
        if (!entries(jar).equals(expected)) throw new IOException("Updated JAR content validation failed.");
    }

    private static Map<String,String> manifest(Path path) throws IOException {
        Map<String,String> out = new TreeMap<String,String>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.length() < 66 || line.charAt(64) != '\t') throw new IOException("Invalid manifest.");
            out.put(line.substring(65), line.substring(0, 64));
        }
        return out;
    }

    private static Map<String,String> entries(Path path) throws Exception {
        Map<String,String> out = new TreeMap<String,String>();
        ZipFile zip = new ZipFile(path.toFile());
        try {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                InputStream in = zip.getInputStream(entry);
                try {
                    if (out.put(entry.getName(), hash(in)) != null) throw new IOException("Duplicate JAR entry.");
                } finally { in.close(); }
            }
        } finally { zip.close(); }
        return out;
    }

    private static String hash(Path path) throws Exception {
        InputStream in = Files.newInputStream(path);
        try { return hash(in); } finally { in.close(); }
    }

    private static String hash(InputStream in) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        int count;
        while ((count = in.read(buffer)) != -1) if (count > 0) digest.update(buffer, 0, count);
        byte[] bytes = digest.digest();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            out[i * 2] = HEX[(bytes[i] & 255) >>> 4];
            out[i * 2 + 1] = HEX[bytes[i] & 15];
        }
        return new String(out);
    }
}
'@
[IO.File]::WriteAllText((Join-Path $Sources "MinionSmallUpdate.java"), $UpdaterJava, ([Text.UTF8Encoding]::new($false)))

& $Javac -encoding UTF-8 -source 8 -target 8 -d $Payload `
    (Join-Path $Sources "JarEntryVerifier.java") `
    (Join-Path $Sources "JarPatchApplier.java") `
    (Join-Path $Sources "MinionSmallUpdate.java")
if ($LASTEXITCODE -ne 0) { throw "Updater compilation failed." }

$BaseManifestPath = Join-Path $Payload "v2414-entries.tsv"
$TargetManifestPath = Join-Path $Payload "v2415-entries.tsv"
& $Java -cp $Payload JarEntryVerifier write $BaseJar $BaseManifestPath
if ($LASTEXITCODE -ne 0) { throw "Base manifest generation failed." }
& $Java -cp $Payload JarEntryVerifier write $TargetJar $TargetManifestPath
if ($LASTEXITCODE -ne 0) { throw "Target manifest generation failed." }

$BaseManifest = ManifestMap $BaseManifestPath
$TargetManifest = ManifestMap $TargetManifestPath
$RemovedCount = @($BaseManifest.Keys | Where-Object { -not $TargetManifest.ContainsKey($_) }).Count
$Changed = New-Object 'System.Collections.Generic.List[string]'
foreach ($name in $TargetManifest.Keys) {
    if (-not $BaseManifest.ContainsKey($name) -or $BaseManifest[$name] -ne $TargetManifest[$name]) {
        $Changed.Add($name)
    }
}
$Changed = @($Changed | Sort-Object)
if ($Changed.Count -eq 0) { throw "No changes between 2.4.14 and 2.4.15." }

$PatchPath = Join-Path $Payload "entries-patch.zip"
$SourceZip = [IO.Compression.ZipFile]::OpenRead($TargetJar)
$PatchStream = [IO.File]::Open($PatchPath, [IO.FileMode]::Create)
$PatchZip = New-Object IO.Compression.ZipArchive($PatchStream, [IO.Compression.ZipArchiveMode]::Create, $false)
try {
    foreach ($name in $Changed) {
        $entry = $SourceZip.GetEntry($name)
        if ($null -eq $entry) { throw "Target entry missing: $name" }
        $destination = $PatchZip.CreateEntry($name, [IO.Compression.CompressionLevel]::Optimal)
        $input = $entry.Open()
        $output = $destination.Open()
        try { $input.CopyTo($output) } finally { $output.Dispose(); $input.Dispose() }
    }
} finally {
    $PatchZip.Dispose(); $PatchStream.Dispose(); $SourceZip.Dispose()
}
foreach ($file in Get-ChildItem -LiteralPath $Payload -File | Where-Object { $_.Name -notlike "*.sha256" }) {
    Sidecar $file.FullName
}

$Display = "V$Version"
$CmdText = @'
@echo off
setlocal EnableExtensions DisableDelayedExpansion
cd /d "%~dp0"
title Minion __DISPLAY__ small update
set "PAYLOAD=%~dp0payload"
echo Minion __DISPLAY__ small update from V__BASE__
echo.
for %%F in (JarPatchApplier.class JarEntryVerifier.class MinionSmallUpdate.class entries-patch.zip v2414-entries.tsv v2415-entries.tsv) do (
  if not exist "%PAYLOAD%\%%F" goto :incomplete
  if not exist "%PAYLOAD%\%%F.sha256" goto :incomplete
)
if /I "%~1"=="/verify" goto :verify
set "TARGET_DIR=%~1"
:select
if defined TARGET_DIR if exist "%TARGET_DIR%\minion-0.1.0.jar" goto :target
echo Enter the Minion installation directory containing minion-0.1.0.jar.
echo Leave empty to cancel.
set "TARGET_DIR="
set /p "TARGET_DIR=Installation directory: "
if not defined TARGET_DIR goto :cancelled
set "TARGET_DIR=%TARGET_DIR:"=%"
goto :select
:target
for %%I in ("%TARGET_DIR%") do set "TARGET_DIR=%%~fI"
set "JAVA_EXE=%TARGET_DIR%\jdk8\bin\java.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=%TARGET_DIR%\jre\bin\java.exe"
if not exist "%JAVA_EXE%" if defined MINION_JAVA if exist "%MINION_JAVA%" set "JAVA_EXE=%MINION_JAVA%"
if not exist "%JAVA_EXE%" if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=java.exe"
"%JAVA_EXE%" -version >nul 2>nul
if errorlevel 1 goto :no_java
set "RUNNING="
for /f "usebackq delims=" %%P in (`powershell.exe -NoProfile -Command "Get-WmiObject Win32_Process | Where-Object { (@('java.exe','javaw.exe') -contains $_.Name) -and ($_.CommandLine -like '*minion-0.1.0.jar*') } | ForEach-Object { $_.ProcessId }" 2^>nul`) do set "RUNNING=%%P"
if defined RUNNING goto :running
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionSmallUpdate check "%PAYLOAD%" "%TARGET_DIR%"
if errorlevel 1 goto :failed
choice /C YN /N /M "Start update? [Y/N]: "
if errorlevel 2 goto :cancelled
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionSmallUpdate apply "%PAYLOAD%" "%TARGET_DIR%"
if errorlevel 1 goto :failed
echo.
echo __DISPLAY__ update completed successfully.
pause
exit /b 0
:verify
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionSmallUpdate verify "%PAYLOAD%"
if errorlevel 1 goto :failed
pause
exit /b 0
:incomplete
echo ERROR: Package files are missing. Extract the complete ZIP first.
pause
exit /b 1
:running
echo ERROR: Minion is still running. Close every Minion window and retry.
pause
exit /b 1
:no_java
echo ERROR: Java 8 runtime was not found. Set JAVA_HOME or MINION_JAVA.
pause
exit /b 1
:failed
echo ERROR: Update failed. Read the message above.
pause
exit /b 1
:cancelled
echo Cancelled. No files changed.
pause
exit /b 2
'@
$CmdText = $CmdText.Replace("__DISPLAY__", $Display).Replace("__BASE__", $BaseVersion)
$CmdPath = Join-Path $PackageDir "Update-Minion-V2.4.15-Small.cmd"
[IO.File]::WriteAllText($CmdPath, $CmdText, [Text.Encoding]::ASCII)

$Readme = @"
Minion 2.4.15 小更新包（仅适用于原始 2.4.14 JAR）

适用：已经安装 Minion 2.4.14，安装目录中存在 minion-0.1.0.jar。
本包只替换 JAR 内发生变化的程序条目，不包含完整 JAR、Java、Python 或依赖安装包。

安装：
1. 退出所有 Minion 窗口，建议先备份整个安装目录。
2. 将 ZIP 完整解压到普通本地目录，不要在压缩包内直接运行。
3. 双击 Update-Minion-V2.4.15-Small.cmd。
4. 输入包含 minion-0.1.0.jar 的原安装目录。
5. 程序会先校验来源必须是 2.4.14，再显示确认提示；按 Y 开始更新。
6. 看到 2.4.15 update completed successfully 后，从原快捷方式启动。

安全与回退：
- 安装器强制校验来源 JAR 的 2.4.14 条目清单；其他版本或手工改过的 JAR 会拒绝。
- 更新只替换 minion-0.1.0.jar，不覆盖 model.json、workspace.json、config.properties、项目、会话、知识库、Java 或 Python。
- 原 JAR 备份到安装目录 backup，文件名包含 pre-v2.4.15；替换或复核失败会自动尝试恢复。
- 已是相同内容的 2.4.15 时重复运行不会再次替换，也不会重复备份。

本包内容：
- V2.5 长任务控制、多 Agent 等待/取消、重新派发和 Team 生命周期修复。
- 稳定请求前缀、缓存打破检测、会话记忆压缩、Token 校准和跨会话情景记忆。
- 右侧工作区文件、预览、变更、运行页签；源码 `#L` 定位、Git 还原和后台任务停止。
- `acceptEdits` 安全白名单、非隔离子 Agent fail-closed、classic UI 隔离和最终审计回归修复。

详细开发说明见包内 V2.4.15-更新说明.md。
"@
[IO.File]::WriteAllText((Join-Path $PackageDir "安装说明.txt"), $Readme, ([Text.UTF8Encoding]::new($true)))
Copy-Item -LiteralPath (Join-Path $Root "docs/V2.4.15-更新说明.md") -Destination $PackageDir

$Info = [ordered]@{
    version = $Version
    baseVersion = $BaseVersion
    date = $Stamp
    gitCommit = (& git -C $Root rev-parse HEAD).Trim()
    baseJarSha256 = (Sha256 $BaseJar)
    targetJarSha256 = (Sha256 $TargetJar)
    changedEntries = $Changed.Count
    removedEntries = $RemovedCount
    sourceRestriction = "exact minion 2.4.14 entry manifest"
}
[IO.File]::WriteAllText((Join-Path $PackageDir "更新信息.json"),
    ($Info | ConvertTo-Json), ([Text.UTF8Encoding]::new($false)))

$Install = Join-Path $Verify "install"
New-Item -ItemType Directory -Force -Path $Install | Out-Null
Copy-Item -LiteralPath $BaseJar -Destination (Join-Path $Install "minion-0.1.0.jar")
[IO.File]::WriteAllText((Join-Path $Install "user-marker.txt"), "must remain unchanged", [Text.Encoding]::UTF8)
$MarkerHash = Sha256 (Join-Path $Install "user-marker.txt")
& $Java -cp $Payload MinionSmallUpdate apply $Payload $Install
if ($LASTEXITCODE -ne 0) { throw "Simulated 2.4.14 installation failed." }
& $Java -cp $Payload JarEntryVerifier verify (Join-Path $Install "minion-0.1.0.jar") $TargetManifestPath
if ($LASTEXITCODE -ne 0) { throw "Patched JAR does not match target manifest." }
if ((Sha256 (Join-Path $Install "user-marker.txt")) -ne $MarkerHash) { throw "Simulation changed unrelated user data." }
& $Java -cp $Payload MinionSmallUpdate apply $Payload $Install | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Repeated update should be a verified no-op." }

$Unknown = Join-Path $Verify "unknown"
New-Item -ItemType Directory -Force -Path $Unknown | Out-Null
Copy-Item -LiteralPath $BaseJar -Destination (Join-Path $Unknown "minion-0.1.0.jar")
$UnknownJar = Join-Path $Unknown "minion-0.1.0.jar"
$UnknownZip = [IO.Compression.ZipFile]::Open($UnknownJar, [IO.Compression.ZipArchiveMode]::Update)
try {
    $entry = $UnknownZip.CreateEntry("custom-marker.txt")
    $writer = New-Object IO.StreamWriter($entry.Open(), [Text.Encoding]::UTF8)
    try { $writer.Write("unsupported custom build") } finally { $writer.Dispose() }
} finally { $UnknownZip.Dispose() }
$UnknownHash = Sha256 $UnknownJar
& $Java -cp $Payload MinionSmallUpdate apply $Payload $Unknown 2>$null | Out-Null
if ($LASTEXITCODE -eq 0) { throw "Unknown source JAR was not rejected." }
if ((Sha256 $UnknownJar) -ne $UnknownHash) { throw "Rejected unknown JAR was modified." }

$PayloadFiles = Get-ChildItem -LiteralPath $Payload -File
foreach ($file in $PayloadFiles) {
    if ($file.Name -notlike "*.sha256") {
        $expected = ([IO.File]::ReadAllText($file.FullName + ".sha256")).Trim()
        if ($expected -ne (Sha256 $file.FullName)) { throw "Payload sidecar mismatch: $($file.Name)" }
    }
}
[IO.Compression.ZipFile]::CreateFromDirectory($PackageDir, $Archive,
    [IO.Compression.CompressionLevel]::Optimal, $false)
[IO.File]::WriteAllText("$Archive.sha256", (Sha256 $Archive) + [Environment]::NewLine, [Text.Encoding]::ASCII)

$Packed = [IO.Compression.ZipFile]::OpenRead($Archive)
try {
    if ($null -ne ($Packed.Entries | Where-Object { $_.FullName.EndsWith(".jar") })) {
        throw "Small update unexpectedly contains a JAR."
    }
} finally { $Packed.Dispose() }

New-Item -ItemType Directory -Force -Path $Delivery | Out-Null
$DeliveredZip = Join-Path $Delivery (Split-Path $Archive -Leaf)
$DeliveredHash = "$DeliveredZip.sha256"
if ((Test-Path -LiteralPath $DeliveredZip) -or (Test-Path -LiteralPath $DeliveredHash)) {
    throw "Delivery already exists; do not overwrite a released update package."
}
Copy-Item -LiteralPath $Archive -Destination $DeliveredZip
Copy-Item -LiteralPath "$Archive.sha256" -Destination $DeliveredHash

[pscustomobject]@{
    Package = $DeliveredZip
    BaseVersion = $BaseVersion
    Version = $Version
    ChangedEntries = $Changed.Count
    SizeMiB = [math]::Round((Get-Item $DeliveredZip).Length / 1MB, 2)
    Sha256 = (Get-Content -Raw $DeliveredHash).Trim()
} | Format-List
