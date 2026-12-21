$ErrorActionPreference = "Stop"
Set-StrictMode -Version 2.0
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$Version = ([IO.File]::ReadAllText((Join-Path $PSScriptRoot "../../docs/update-package-version.txt"))).Trim()
if ($Version -ne "2.4.32") { throw "Expected update version 2.4.32, found $Version" }
$BaseVersions = @("2.4.14", "2.4.15", "2.4.16", "2.4.17", "2.4.18", "2.4.19", "2.4.20", "2.4.21", "2.4.22", "2.4.23", "2.4.24", "2.4.25", "2.4.26", "2.4.27", "2.4.28", "2.4.29", "2.4.30", "2.4.31")
$BaseVersion = "2.4.14-2.4.31"
$Root = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$ProjectBase = Split-Path -Parent $Root
$Jdk = Join-Path $ProjectBase ".build-tools/jdk8-full-v43"
$Java = Join-Path $Jdk "bin/java.exe"
$Javac = Join-Path $Jdk "bin/javac.exe"
$TargetJar = Join-Path $Root "target/minion-0.1.0.jar"
$BaseJar = Join-Path $Root "target/final-v2414-package-verify/install/minion-0.1.0.jar"
$PreviousJar = Join-Path $Root "target/final-v2415-package-verify/install/minion-0.1.0.jar"
$Baseline2426 = Join-Path $Root "target/final-v2426-package-verify/install/minion-0.1.0.jar"
$Baseline2427 = Join-Path $Root "target/final-v2427-package-verify/install/minion-0.1.0.jar"
$Baseline2428 = Join-Path $Root "target/final-v2428-package-verify/install/minion-0.1.0.jar"
$Baseline2429 = Join-Path $Root "target/final-v2429-package-verify/install/minion-0.1.0.jar"
$Baseline2430 = Join-Path $Root "target/final-v2430-package-verify/install/minion-0.1.0.jar"
$Baseline2431 = Join-Path $Root "target/final-v2431-package-verify/install/minion-0.1.0.jar"
$Stamp = Get-Date -Format "yyyyMMdd"
$Work = Join-Path $Root ("target/v2432-compat-package-" + [guid]::NewGuid().ToString("N").Substring(0, 8))
$PackageDir = Join-Path $Work "package"
$Payload = Join-Path $PackageDir "payload"
$Sources = Join-Path $Work "sources"
$Verify = Join-Path $Work "verify"
$Name = "minion-win7-v2.4.32-compat-from-v2.4.14-31-$Stamp"
$Archive = Join-Path $Work "$Name.zip"
$Delivery = Join-Path $Root "target/updates/v2432-compat"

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

function IsAppEntry([string]$Name) {
    return $Name.StartsWith("com/minion/", [StringComparison]::Ordinal) `
        -or $Name.StartsWith("app/", [StringComparison]::Ordinal) `
        -or $Name.StartsWith("theme/", [StringComparison]::Ordinal) `
        -or $Name.StartsWith("workflows/", [StringComparison]::Ordinal) `
        -or ($Name.IndexOf('/') -lt 0 -and $Name.EndsWith(".properties", [StringComparison]::Ordinal))
}

function AddZipEntryFromZip($SourceZip, $Destination, [string]$Name) {
    $entry = $SourceZip.GetEntry($Name)
    if ($null -eq $entry) { throw "Target entry missing: $Name" }
    $copy = $Destination.CreateEntry($Name, [IO.Compression.CompressionLevel]::Optimal)
    $input = $entry.Open()
    $output = $copy.Open()
    try { $input.CopyTo($output) } finally { $output.Dispose(); $input.Dispose() }
}

function ReplaceBuildInfoVersion([string]$Jar,[string]$From,[string]$To) {
    $zip = [IO.Compression.ZipFile]::Open($Jar, [IO.Compression.ZipArchiveMode]::Update)
    try {
        $entry = $zip.GetEntry("com/minion/core/BuildInfo.class")
        if ($null -eq $entry) { throw "BuildInfo.class missing from $Jar" }
        $encoding = [Text.Encoding]::GetEncoding(28591)
        $stream = $entry.Open()
        $memory = New-Object IO.MemoryStream
        try { $stream.CopyTo($memory) } finally { $stream.Dispose() }
        $text = $encoding.GetString($memory.ToArray())
        if (-not $text.Contains($From)) { throw "BuildInfo does not contain $From" }
        $updated = $encoding.GetBytes($text.Replace($From, $To))
        $entry.Delete()
        $replacement = $zip.CreateEntry("com/minion/core/BuildInfo.class")
        $out = $replacement.Open()
        try { $out.Write($updated, 0, $updated.Length) } finally { $out.Dispose() }
    } finally { $zip.Dispose() }
}

foreach ($required in @($Java, $Javac, $TargetJar, $BaseJar, $PreviousJar,
                        (Join-Path $PSScriptRoot "JarPatchApplier.java"),
                        (Join-Path $PSScriptRoot "JarEntryVerifier.java"))) {
    if (-not (Test-Path -LiteralPath $required)) { throw "Missing required file: $required" }
}
New-Item -ItemType Directory -Force -Path $PackageDir, $Payload, $Sources, $Verify | Out-Null

Copy-Item -LiteralPath (Join-Path $PSScriptRoot "JarPatchApplier.java") -Destination $Sources
Copy-Item -LiteralPath (Join-Path $PSScriptRoot "JarEntryVerifier.java") -Destination $Sources

& $Javac -encoding UTF-8 -source 8 -target 8 -d $Payload (Join-Path $Sources "JarEntryVerifier.java")
if ($LASTEXITCODE -ne 0) { throw "JarEntryVerifier compilation failed." }
$AllManifestPath = Join-Path $Work "target-all-entries.tsv"
$AppManifestPath = Join-Path $Payload "app-entries.tsv"
& $Java -cp $Payload JarEntryVerifier write $TargetJar $AllManifestPath
if ($LASTEXITCODE -ne 0) { throw "Target manifest generation failed." }
$AppLines = @()
foreach ($line in [IO.File]::ReadAllLines($AllManifestPath, [Text.Encoding]::UTF8)) {
    if ($line.Length -ge 66 -and (IsAppEntry $line.Substring(65))) { $AppLines += $line }
}
if ($AppLines.Count -lt 1000) { throw "Too few app entries: $($AppLines.Count)" }
[IO.File]::WriteAllLines($AppManifestPath, $AppLines, [Text.UTF8Encoding]::new($false))

$OverlayPath = Join-Path $Payload "app-overlay.zip"
$SourceZip = [IO.Compression.ZipFile]::OpenRead($TargetJar)
$OverlayStream = [IO.File]::Open($OverlayPath, [IO.FileMode]::Create)
$OverlayZip = New-Object IO.Compression.ZipArchive($OverlayStream, [IO.Compression.ZipArchiveMode]::Create, $false)
try {
    foreach ($line in $AppLines) {
        AddZipEntryFromZip $SourceZip $OverlayZip $line.Substring(65)
    }
} finally {
    $OverlayZip.Dispose()
    $OverlayStream.Dispose()
    $SourceZip.Dispose()
}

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

public final class MinionCompatOverlayUpdate {
    private static final String VERSION = "2.4.32";
    private static final String[] BASE_VERSIONS = {
        "2.4.14", "2.4.15", "2.4.16", "2.4.17", "2.4.18", "2.4.19", "2.4.20", "2.4.21", "2.4.22", "2.4.23", "2.4.24", "2.4.25", "2.4.26", "2.4.27", "2.4.28", "2.4.29", "2.4.30", "2.4.31"
    };
    private static final String[] PAYLOAD = {
        "JarPatchApplier.class", "JarEntryVerifier.class", "MinionCompatOverlayUpdate.class",
        "app-overlay.zip", "app-entries.tsv"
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
            if (containsVersion(jar, VERSION)) {
                System.out.println("Already Minion " + VERSION + ". No files changed.");
                return;
            }
            String sourceVersion = sourceVersion(jar);
            if (sourceVersion == null)
                throw new IOException("This compatibility package only accepts BuildInfo 2.4.14 through 2.4.31"
                        + "; the selected JAR reports a different version.");
            System.out.println("Detected Minion " + sourceVersion
                    + " BuildInfo; applying application overlay to " + VERSION + ".");
            if ("check".equals(args[0])) return;
            Path lock = root.resolve(".minion-update.lock");
            FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                FileLock held = channel.tryLock();
                if (held == null) throw new IOException("Another Minion update is running.");
                try { apply(payload, root, jar); } finally { held.release(); }
            } finally {
                channel.close();
                Files.deleteIfExists(lock);
            }
        } catch (Exception failed) {
            System.err.println("UPDATE FAILED: " + failed.getMessage());
            System.exit(1);
        }
    }

    private static void apply(Path payload, Path root, Path jar) throws Exception {
        String before = hash(jar);
        Path backupDir = root.resolve("backup");
        Files.createDirectories(backupDir);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        Path backup = backupDir.resolve("minion-0.1.0.jar.pre-v" + VERSION + "-compat-"
                + stamp + "-" + UUID.randomUUID().toString().substring(0, 8) + ".bak");
        Files.copy(jar, backup);
        if (!before.equals(hash(backup))) throw new IOException("Backup validation failed.");
        Path staged = Files.createTempFile(root, ".minion-v2432-compat-", ".new");
        boolean replaced = false;
        try {
            JarPatchApplier.main(new String[] { jar.toString(),
                    payload.resolve("app-overlay.zip").toString(), staged.toString() });
            verifyAppEntries(staged, payload.resolve("app-entries.tsv"));
            if (!containsVersion(staged, VERSION))
                throw new IOException("Patched JAR does not report version " + VERSION + ".");
            if (!before.equals(hash(jar))) throw new IOException("Installed JAR changed during update.");
            move(staged, jar);
            replaced = true;
            verifyAppEntries(jar, payload.resolve("app-entries.tsv"));
            if (!containsVersion(jar, VERSION))
                throw new IOException("Installed JAR version verification failed.");
            System.out.println("Minion " + VERSION + " compatibility update completed successfully.");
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

    private static boolean containsVersion(Path jar, String version) throws Exception {
        ZipFile zip = new ZipFile(jar.toFile());
        try {
            ZipEntry entry = zip.getEntry("com/minion/core/BuildInfo.class");
            if (entry == null) return false;
            InputStream in = zip.getInputStream(entry);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try { copy(in, bytes); } finally { in.close(); }
            String constantPool = new String(bytes.toByteArray(), StandardCharsets.ISO_8859_1);
            return constantPool.contains(version);
        } finally { zip.close(); }
    }

    private static String sourceVersion(Path jar) throws Exception {
        for (String version : BASE_VERSIONS) if (containsVersion(jar, version)) return version;
        return null;
    }

    private static void verifyAppEntries(Path jar, Path manifest) throws Exception {
        Map<String,String> expected = manifest(manifest);
        ZipFile zip = new ZipFile(jar.toFile());
        try {
            for (Map.Entry<String,String> item : expected.entrySet()) {
                ZipEntry entry = zip.getEntry(item.getKey());
                if (entry == null) throw new IOException("Patched JAR missing app entry: " + item.getKey());
                InputStream in = zip.getInputStream(entry);
                try {
                    if (!item.getValue().equals(hash(in)))
                        throw new IOException("Patched JAR app entry differs: " + item.getKey());
                } finally { in.close(); }
            }
        } finally { zip.close(); }
    }

    private static Map<String,String> manifest(Path path) throws IOException {
        Map<String,String> out = new TreeMap<String,String>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.length() < 66 || line.charAt(64) != '\t') throw new IOException("Invalid app manifest.");
            out.put(line.substring(65), line.substring(0, 64));
        }
        if (out.size() < 1000) throw new IOException("App manifest is unexpectedly small.");
        return out;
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

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[65536];
        int count;
        while ((count = in.read(buffer)) != -1) if (count > 0) out.write(buffer, 0, count);
    }
}
'@
[IO.File]::WriteAllText((Join-Path $Sources "MinionCompatOverlayUpdate.java"), $UpdaterJava,
    ([Text.UTF8Encoding]::new($false)))

& $Javac -encoding UTF-8 -source 8 -target 8 -d $Payload `
    (Join-Path $Sources "JarEntryVerifier.java") `
    (Join-Path $Sources "JarPatchApplier.java") `
    (Join-Path $Sources "MinionCompatOverlayUpdate.java")
if ($LASTEXITCODE -ne 0) { throw "Compatibility updater compilation failed." }
foreach ($file in Get-ChildItem -LiteralPath $Payload -File | Where-Object { $_.Name -notlike "*.sha256" }) {
    Sidecar $file.FullName
}

$CmdText = @'
@echo off
setlocal EnableExtensions DisableDelayedExpansion
cd /d "%~dp0"
title Minion V2.4.32 compatibility update
set "PAYLOAD=%~dp0payload"
echo Minion V2.4.32 compatibility update from V2.4.14 through V2.4.31
echo.
for %%F in (JarPatchApplier.class JarEntryVerifier.class MinionCompatOverlayUpdate.class app-overlay.zip app-entries.tsv) do (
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
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionCompatOverlayUpdate check "%PAYLOAD%" "%TARGET_DIR%"
if errorlevel 1 goto :failed
choice /C YN /N /M "Start application-overlay compatibility update? [Y/N]: "
if errorlevel 2 goto :cancelled
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionCompatOverlayUpdate apply "%PAYLOAD%" "%TARGET_DIR%"
if errorlevel 1 goto :failed
echo.
echo V2.4.32 compatibility update completed successfully.
pause
exit /b 0
:verify
set "VERIFY_JAVA="
if defined MINION_JAVA if exist "%MINION_JAVA%" set "VERIFY_JAVA=%MINION_JAVA%"
if not defined VERIFY_JAVA if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "VERIFY_JAVA=%JAVA_HOME%\bin\java.exe"
if not defined VERIFY_JAVA set "VERIFY_JAVA=java.exe"
"%VERIFY_JAVA%" -version >nul 2>nul
if errorlevel 1 goto :no_java
"%VERIFY_JAVA%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionCompatOverlayUpdate verify "%PAYLOAD%"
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
$CmdText = $CmdText -replace "`r?`n", "`r`n"
[IO.File]::WriteAllText((Join-Path $PackageDir "Update-Minion-V2.4.32-Compat.cmd"),
    $CmdText, [Text.Encoding]::ASCII)

$Readme = @"
    Minion 2.4.32 兼容更新包（适用于版本显示为 2.4.14～2.4.31 的安装）

为什么提供这个包：
标准小更新包要求来源 JAR 与某一公开发布构建的条目清单逐项完全一致。
内网安装可能来自不同时间打包、差分更新链或重新构建的 2.4.14～2.4.31，因此标准小更新器会拒绝。

本兼容包：
- 只校验原 minion-0.1.0.jar 内的 BuildInfo 确实报告 2.4.14～2.4.31，不要求整份条目哈希一致。
- 覆盖 com/minion 应用类、图标、主题、工作流和内置配置文件，保留第三方依赖与用户数据。
- 更新前把旧 JAR 备份到安装目录 backup，文件名包含 pre-v2.4.32-compat。
- 替换后逐项校验全部应用条目并确认 BuildInfo 为 2.4.32；失败自动恢复旧 JAR。
- 不覆盖 model.json、workspace.json、config.properties、项目、会话、知识库、Java 或 Python。

安装：
1. 退出所有 Minion 窗口，建议备份整个安装目录。
2. 完整解压本 ZIP 到普通本地目录。
3. 双击 Update-Minion-V2.4.32-Compat.cmd。
4. 输入包含 minion-0.1.0.jar 的 2.4.14～2.4.31 安装目录。
5. 检查来源版本提示后按 Y；看到 compatibility update completed successfully 即成功。
6. 从原快捷方式启动，设置 → 关于应显示 2.4.32。

只校验包完整性可运行 Update-Minion-V2.4.32-Compat.cmd /verify。
"@
[IO.File]::WriteAllText((Join-Path $PackageDir "安装说明.txt"), $Readme,
    ([Text.UTF8Encoding]::new($true)))
Copy-Item -LiteralPath (Join-Path $Root "docs/V2.4.32-更新说明.md") -Destination $PackageDir

$Info = [ordered]@{
    version = $Version
    baseVersion = $BaseVersion
    baseVersions = $BaseVersions
    mode = "app-overlay-compatibility"
    date = $Stamp
    applicationCommit = (& git -C $Root rev-parse HEAD).Trim()
    targetJarSha256 = (Sha256 $TargetJar)
    appEntries = $AppLines.Count
    sourceCheck = "BuildInfo class contains 2.4.14 through 2.4.31"
}
[IO.File]::WriteAllText((Join-Path $PackageDir "更新信息.json"),
    ($Info | ConvertTo-Json), ([Text.UTF8Encoding]::new($false)))

$Install = Join-Path $Verify "install"
New-Item -ItemType Directory -Force -Path $Install | Out-Null
Copy-Item -LiteralPath $BaseJar -Destination (Join-Path $Install "minion-0.1.0.jar")
[IO.File]::WriteAllText((Join-Path $Install "user-marker.txt"), "must remain unchanged", [Text.Encoding]::UTF8)
$MarkerHash = Sha256 (Join-Path $Install "user-marker.txt")
& $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install
if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.14 baseline." }
if ((Sha256 (Join-Path $Install "user-marker.txt")) -ne $MarkerHash) {
    throw "Compatibility simulation changed unrelated user data."
}
& $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Repeated compatibility update should be a verified no-op." }

$Install2415 = Join-Path $Verify "install-2415"
New-Item -ItemType Directory -Force -Path $Install2415 | Out-Null
Copy-Item -LiteralPath $PreviousJar -Destination (Join-Path $Install2415 "minion-0.1.0.jar")
& $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2415
if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.15 baseline." }
& $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2415 | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Repeated 2.4.15 compatibility update should be a no-op." }

# Real 2.4.26 install (target/final-v2426-package-verify) when it has been prepared.
if (Test-Path -LiteralPath $Baseline2426) {
    $Install2426 = Join-Path $Verify "install-2426"
    New-Item -ItemType Directory -Force -Path $Install2426 | Out-Null
    Copy-Item -LiteralPath $Baseline2426 -Destination (Join-Path $Install2426 "minion-0.1.0.jar")
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2426
    if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.26 baseline." }
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2426 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Repeated 2.4.26 compatibility update should be a no-op." }
    Write-Host "Real 2.4.26 baseline simulated."
}

# Real 2.4.27 install (target/final-v2427-package-verify) when it has been prepared.
if (Test-Path -LiteralPath $Baseline2427) {
    $Install2427 = Join-Path $Verify "install-2427"
    New-Item -ItemType Directory -Force -Path $Install2427 | Out-Null
    Copy-Item -LiteralPath $Baseline2427 -Destination (Join-Path $Install2427 "minion-0.1.0.jar")
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2427
    if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.27 baseline." }
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2427 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Repeated 2.4.27 compatibility update should be a no-op." }
    Write-Host "Real 2.4.27 baseline simulated."
}

# Real 2.4.28 install (target/final-v2428-package-verify) when it has been prepared.
if (Test-Path -LiteralPath $Baseline2428) {
    $Install2428 = Join-Path $Verify "install-2428"
    New-Item -ItemType Directory -Force -Path $Install2428 | Out-Null
    Copy-Item -LiteralPath $Baseline2428 -Destination (Join-Path $Install2428 "minion-0.1.0.jar")
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2428
    if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.28 baseline." }
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2428 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Repeated 2.4.28 compatibility update should be a no-op." }
    Write-Host "Real 2.4.28 baseline simulated."
}

# Real 2.4.29 install (target/final-v2429-package-verify) when it has been prepared.
if (Test-Path -LiteralPath $Baseline2429) {
    $Install2429 = Join-Path $Verify "install-2429"
    New-Item -ItemType Directory -Force -Path $Install2429 | Out-Null
    Copy-Item -LiteralPath $Baseline2429 -Destination (Join-Path $Install2429 "minion-0.1.0.jar")
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2429
    if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.29 baseline." }
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2429 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Repeated 2.4.29 compatibility update should be a no-op." }
    Write-Host "Real 2.4.29 baseline simulated."
}

# Real 2.4.30 install (target/final-v2430-package-verify) when it has been prepared.
if (Test-Path -LiteralPath $Baseline2430) {
    $Install2430 = Join-Path $Verify "install-2430"
    New-Item -ItemType Directory -Force -Path $Install2430 | Out-Null
    Copy-Item -LiteralPath $Baseline2430 -Destination (Join-Path $Install2430 "minion-0.1.0.jar")
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2430
    if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.30 baseline." }
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2430 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Repeated 2.4.30 compatibility update should be a no-op." }
    Write-Host "Real 2.4.30 baseline simulated."
}

# Real 2.4.31 install (target/final-v2431-package-verify) when it has been prepared.
if (Test-Path -LiteralPath $Baseline2431) {
    $Install2431 = Join-Path $Verify "install-2431"
    New-Item -ItemType Directory -Force -Path $Install2431 | Out-Null
    Copy-Item -LiteralPath $Baseline2431 -Destination (Join-Path $Install2431 "minion-0.1.0.jar")
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2431
    if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.31 baseline." }
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Install2431 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Repeated 2.4.31 compatibility update should be a no-op." }
    Write-Host "Real 2.4.31 baseline simulated."
}

foreach ($sourceVersion in @("2.4.16", "2.4.17", "2.4.18", "2.4.19", "2.4.20", "2.4.21", "2.4.22", "2.4.23", "2.4.24", "2.4.25", "2.4.26", "2.4.27", "2.4.28", "2.4.29", "2.4.30", "2.4.31")) {
    $synthetic = Join-Path $Verify ("synthetic-" + $sourceVersion.Replace(".", ""))
    New-Item -ItemType Directory -Force -Path $synthetic | Out-Null
    $syntheticJar = Join-Path $synthetic "minion-0.1.0.jar"
    Copy-Item -LiteralPath $TargetJar -Destination $syntheticJar
    ReplaceBuildInfoVersion $syntheticJar "2.4.32" $sourceVersion
    $markerZip = [IO.Compression.ZipFile]::Open($syntheticJar, [IO.Compression.ZipArchiveMode]::Update)
    try {
        $entry = $markerZip.CreateEntry("source-version-marker.txt")
        $writer = New-Object IO.StreamWriter($entry.Open(), [Text.Encoding]::UTF8)
        try { $writer.Write($sourceVersion) } finally { $writer.Dispose() }
    } finally { $markerZip.Dispose() }
    & $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $synthetic
    if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on $sourceVersion BuildInfo." }
    $check = [IO.Compression.ZipFile]::OpenRead($syntheticJar)
    try {
        if ($null -eq $check.GetEntry("source-version-marker.txt")) {
            throw "Compatibility update removed the $sourceVersion source marker."
        }
    } finally { $check.Dispose() }
}

$Different = Join-Path $Verify "different-2414"
New-Item -ItemType Directory -Force -Path $Different | Out-Null
Copy-Item -LiteralPath $BaseJar -Destination (Join-Path $Different "minion-0.1.0.jar")
$DifferentJar = Join-Path $Different "minion-0.1.0.jar"
$DifferentZip = [IO.Compression.ZipFile]::Open($DifferentJar, [IO.Compression.ZipArchiveMode]::Update)
try {
    $entry = $DifferentZip.CreateEntry("different-build-marker.txt")
    $writer = New-Object IO.StreamWriter($entry.Open(), [Text.Encoding]::UTF8)
    try { $writer.Write("same BuildInfo, different JAR content") } finally { $writer.Dispose() }
} finally { $DifferentZip.Dispose() }
& $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Different
if ($LASTEXITCODE -ne 0) { throw "Different 2.4.14 build was not accepted by compatibility mode." }
$CheckZip = [IO.Compression.ZipFile]::OpenRead($DifferentJar)
try {
    if ($null -eq $CheckZip.GetEntry("different-build-marker.txt")) {
        throw "Compatibility update removed an unrelated existing entry."
    }
} finally { $CheckZip.Dispose() }

$Unknown = Join-Path $Verify "unknown"
New-Item -ItemType Directory -Force -Path $Unknown | Out-Null
Copy-Item -LiteralPath $TargetJar -Destination (Join-Path $Unknown "minion-0.1.0.jar")
$UnknownHash = Sha256 (Join-Path $Unknown "minion-0.1.0.jar")
& $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Unknown 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw "Already-current target JAR should be accepted as a verified no-op."
}
if ((Sha256 (Join-Path $Unknown "minion-0.1.0.jar")) -ne $UnknownHash) {
    throw "Already-current source JAR was modified."
}

$Unsupported = Join-Path $Verify "unsupported"
New-Item -ItemType Directory -Force -Path $Unsupported | Out-Null
Copy-Item -LiteralPath $BaseJar -Destination (Join-Path $Unsupported "minion-0.1.0.jar")
$NonJar = Join-Path $Unsupported "minion-0.1.0.jar"
$NonZip = [IO.Compression.ZipFile]::Open($NonJar, [IO.Compression.ZipArchiveMode]::Update)
try {
    $old = $NonZip.GetEntry("com/minion/core/BuildInfo.class")
    $old.Delete()
    $entry = $NonZip.CreateEntry("com/minion/core/BuildInfo.class")
    $writer = New-Object IO.StreamWriter($entry.Open(), [Text.Encoding]::ASCII)
    try { $writer.Write("not-a-class-2.4.13") } finally { $writer.Dispose() }
} finally { $NonZip.Dispose() }
$NonHash = Sha256 $NonJar
# PowerShell 5.1 turns the native command's expected stderr into a terminating error while preference is Stop
$ErrorActionPreference = "Continue"
& $Java -cp $Payload MinionCompatOverlayUpdate apply $Payload $Unsupported 2>$null | Out-Null
$Rejected = ($LASTEXITCODE -ne 0)
$ErrorActionPreference = "Stop"
if (-not $Rejected) { throw "Unsupported source JAR was not rejected." }
if ((Sha256 $NonJar) -ne $NonHash) { throw "Rejected source JAR was modified." }

$Checks = Get-ChildItem -LiteralPath $Payload -File | Where-Object { $_.Name -notlike "*.sha256" }
foreach ($file in $Checks) {
    $expected = ([IO.File]::ReadAllText($file.FullName + ".sha256")).Trim()
    if ($expected -ne (Sha256 $file.FullName)) { throw "Payload sidecar mismatch: $($file.Name)" }
}
[IO.Compression.ZipFile]::CreateFromDirectory($PackageDir, $Archive,
    [IO.Compression.CompressionLevel]::Optimal, $false)
[IO.File]::WriteAllText("$Archive.sha256", (Sha256 $Archive) + [Environment]::NewLine,
    [Text.Encoding]::ASCII)

$Packed = [IO.Compression.ZipFile]::OpenRead($Archive)
try {
    if ($null -ne ($Packed.Entries | Where-Object { $_.FullName.EndsWith(".jar") })) {
        throw "Compatibility package unexpectedly contains a full JAR."
    }
} finally { $Packed.Dispose() }

New-Item -ItemType Directory -Force -Path $Delivery | Out-Null
$DeliveredZip = Join-Path $Delivery (Split-Path $Archive -Leaf)
$DeliveredHash = "$DeliveredZip.sha256"
if ((Test-Path -LiteralPath $DeliveredZip) -or (Test-Path -LiteralPath $DeliveredHash)) {
    throw "Compatibility delivery already exists."
}
Copy-Item -LiteralPath $Archive -Destination $DeliveredZip
Copy-Item -LiteralPath "$Archive.sha256" -Destination $DeliveredHash

[pscustomobject]@{
    Package = $DeliveredZip
    BaseVersion = $BaseVersion
    Version = $Version
    Mode = "application overlay compatibility"
    AppEntries = $AppLines.Count
    SizeMiB = [math]::Round((Get-Item $DeliveredZip).Length / 1MB, 2)
    Sha256 = (Get-Content -Raw $DeliveredHash).Trim()
} | Format-List
