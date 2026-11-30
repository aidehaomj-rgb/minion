$ErrorActionPreference = "Stop"
Set-StrictMode -Version 2.0
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$Version = ([IO.File]::ReadAllText((Join-Path $PSScriptRoot "../../docs/update-package-version.txt"))).Trim()
if ($Version -ne "2.4.13") { throw "Expected update version 2.4.13, found $Version" }
$BaseVersion = "2.4.10"
$Root = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$ProjectBase = Split-Path -Parent $Root
$Jdk = Join-Path $ProjectBase ".build-tools/jdk8-full-v43"
$Java = Join-Path $Jdk "bin/java.exe"
$Javac = Join-Path $Jdk "bin/javac.exe"
$TargetJar = Join-Path $Root "target/minion-0.1.0.jar"
$BaseJar = Join-Path $Root "target/v2410-package-d473bc08/verify/install/minion-0.1.0.jar"
$OldJar = Join-Path $Root "target/baseline-c67008c-28b9e534/target/minion-0.1.0.jar"
$Stamp = Get-Date -Format "yyyyMMdd"
$Work = Join-Path $Root ("target/v2413-compat-package-" + [guid]::NewGuid().ToString("N").Substring(0, 8))
$PackageDir = Join-Path $Work "package"
$Payload = Join-Path $PackageDir "payload"
$Sources = Join-Path $Work "sources"
$Verify = Join-Path $Work "verify"
$Name = "minion-win7-v2.4.13-compat-from-v2.4.10-$Stamp"
$Archive = Join-Path $Work "$Name.zip"
$Delivery = Join-Path $Root "target/updates/v2413-compat"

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

foreach ($required in @($Java, $Javac, $TargetJar, $BaseJar, $OldJar)) {
    if (-not (Test-Path -LiteralPath $required)) { throw "Missing required file: $required" }
}
New-Item -ItemType Directory -Force -Path $PackageDir, $Payload, $Sources, $Verify | Out-Null
Copy-Item -LiteralPath $TargetJar -Destination (Join-Path $Payload "minion-0.1.0.jar")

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

public final class MinionCompatUpdate {
    private static final String VERSION = "2.4.13";
    private static final String BASE_VERSION = "2.4.10";
    private static final String[] PAYLOAD = { "MinionCompatUpdate.class", "minion-0.1.0.jar" };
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
            Path installed = root.resolve("minion-0.1.0.jar");
            Path replacement = payload.resolve("minion-0.1.0.jar");
            if (!Files.isRegularFile(installed)) throw new IOException("No minion-0.1.0.jar in " + root);
            if (hash(installed).equals(hash(replacement))) {
                System.out.println("Already Minion " + VERSION + ". No files changed.");
                return;
            }
            if (!containsVersion(installed, BASE_VERSION)) {
                throw new IOException("This compatibility package only accepts a program whose BuildInfo reports "
                        + BASE_VERSION + ". The selected JAR reports a different version.");
            }
            System.out.println("Detected Minion " + BASE_VERSION + " BuildInfo; ready for compatibility update to "
                    + VERSION + ".");
            if ("check".equals(args[0])) return;
            Path lock = root.resolve(".minion-update.lock");
            FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                FileLock held = channel.tryLock();
                if (held == null) throw new IOException("Another Minion update is running.");
                try { apply(root, installed, replacement); }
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

    private static void apply(Path root, Path installed, Path replacement) throws Exception {
        String before = hash(installed), expected = hash(replacement);
        Path backupDir = root.resolve("backup");
        Files.createDirectories(backupDir);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        Path backup = backupDir.resolve("minion-0.1.0.jar.pre-v" + VERSION + "-compat-" + stamp
                + "-" + UUID.randomUUID().toString().substring(0, 8) + ".bak");
        Files.copy(installed, backup);
        if (!before.equals(hash(backup))) throw new IOException("Backup validation failed.");
        Path staged = Files.createTempFile(root, ".minion-v2413-compat-", ".new");
        boolean replaced = false;
        try {
            Files.copy(replacement, staged, StandardCopyOption.REPLACE_EXISTING);
            if (!expected.equals(hash(staged))) throw new IOException("Staged JAR hash differs from package.");
            if (!before.equals(hash(installed))) throw new IOException("Installed JAR changed during update.");
            move(staged, installed);
            replaced = true;
            if (!expected.equals(hash(installed))) throw new IOException("Installed JAR hash differs after replacement.");
            if (!containsVersion(installed, VERSION))
                throw new IOException("Updated JAR does not report version " + VERSION + ".");
            System.out.println("Minion " + VERSION + " compatibility update completed successfully.");
            System.out.println("Previous JAR backup: " + backup);
        } catch (Exception failed) {
            boolean intact = false;
            try { intact = before.equals(hash(installed)); } catch (Exception ignored) { }
            if (!replaced && intact) {
                throw new IOException("Could not replace minion-0.1.0.jar. Close every Minion process and retry; "
                        + "the original JAR is unchanged. Cause: " + failed.getMessage(), failed);
            }
            if (replaced || !intact) {
                Path restore = Files.createTempFile(root, ".minion-restore-", ".new");
                try {
                    Files.copy(backup, restore, StandardCopyOption.REPLACE_EXISTING);
                    move(restore, installed);
                    if (!before.equals(hash(installed))) throw new IOException("Restored JAR hash differs.");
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
        try {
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
        } finally { in.close(); }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[65536];
        int count;
        while ((count = in.read(buffer)) != -1) if (count > 0) out.write(buffer, 0, count);
    }
}
'@
[IO.File]::WriteAllText((Join-Path $Sources "MinionCompatUpdate.java"), $UpdaterJava,
    ([Text.UTF8Encoding]::new($false)))
& $Javac -encoding UTF-8 -source 8 -target 8 -d $Payload (Join-Path $Sources "MinionCompatUpdate.java")
if ($LASTEXITCODE -ne 0) { throw "Compatibility updater compilation failed." }
foreach ($file in Get-ChildItem -LiteralPath $Payload -File | Where-Object { $_.Name -notlike "*.sha256" }) {
    Sidecar $file.FullName
}

$CmdText = @'
@echo off
setlocal EnableExtensions DisableDelayedExpansion
cd /d "%~dp0"
title Minion V2.4.13 compatibility update
set "PAYLOAD=%~dp0payload"
echo Minion V2.4.13 compatibility update from V2.4.10
echo.
for %%F in (MinionCompatUpdate.class minion-0.1.0.jar) do (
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
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionCompatUpdate check "%PAYLOAD%" "%TARGET_DIR%"
if errorlevel 1 goto :failed
choice /C YN /N /M "Start full-JAR compatibility update? [Y/N]: "
if errorlevel 2 goto :cancelled
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionCompatUpdate apply "%PAYLOAD%" "%TARGET_DIR%"
if errorlevel 1 goto :failed
echo.
echo V2.4.13 compatibility update completed successfully.
pause
exit /b 0
:verify
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%PAYLOAD%" MinionCompatUpdate verify "%PAYLOAD%"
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
[IO.File]::WriteAllText((Join-Path $PackageDir "Update-Minion-V2.4.13-Compat.cmd"),
    $CmdText, [Text.Encoding]::ASCII)

$Readme = @"
Minion 2.4.13 兼容更新包（适用于版本显示为 2.4.10 的 Windows 安装）

为什么提供这个包：
原 2.4.13 小更新包要求来源 JAR 与公开发布的 2.4.10 条目清单逐项完全一致。
内网安装可能来自不同时间打包、已有覆盖文件或重新构建的 2.4.10，因此小更新器会拒绝。

本兼容包：
- 只校验原 minion-0.1.0.jar 内的 BuildInfo 确实报告 2.4.10，不要求逐项文件哈希。
- 用一个完整的新 JAR 替换旧 JAR，避免基线差异导致补丁失败。
- 更新前把旧 JAR 备份到安装目录 backup，文件名包含 pre-v2.4.13-compat。
- 复制、替换或版本复核失败时自动尝试恢复旧 JAR。
- 不覆盖 model.json、workspace.json、config.properties、项目、会话、知识库、Java 或 Python。

安装：
1. 退出所有 Minion 窗口，建议备份整个安装目录。
2. 解压本 ZIP 到普通本地目录。
3. 双击 Update-Minion-V2.4.13-Compat.cmd。
4. 输入包含 minion-0.1.0.jar 的安装目录。
5. 检查提示显示的来源版本后按 Y；看到 compatibility update completed successfully 即成功。
6. 从原快捷方式启动，设置 → 关于应显示 2.4.13。

如果程序版本不是 2.4.10，更新器会拒绝；不要绕过版本检查。
只校验包完整性可运行 Update-Minion-V2.4.13-Compat.cmd /verify。
"@
[IO.File]::WriteAllText((Join-Path $PackageDir "安装说明.txt"), $Readme,
    ([Text.UTF8Encoding]::new($true)))
Copy-Item -LiteralPath (Join-Path $Root "docs/V2.4.13-更新说明.md") -Destination $PackageDir

$Info = [ordered]@{
    version = $Version
    baseVersion = $BaseVersion
    mode = "full-jar-compatibility"
    date = $Stamp
    applicationCommit = (& git -C $Root rev-parse HEAD).Trim()
    targetJarSha256 = (Sha256 $TargetJar)
    sourceCheck = "BuildInfo class contains 2.4.10"
}
[IO.File]::WriteAllText((Join-Path $PackageDir "更新信息.json"),
    ($Info | ConvertTo-Json), ([Text.UTF8Encoding]::new($false)))

$Install = Join-Path $Verify "install"
New-Item -ItemType Directory -Force -Path $Install | Out-Null
Copy-Item -LiteralPath $BaseJar -Destination (Join-Path $Install "minion-0.1.0.jar")
Set-Content -LiteralPath (Join-Path $Install "user-marker.txt") -Value "preserve" -Encoding UTF8
$MarkerHash = Sha256 (Join-Path $Install "user-marker.txt")
& $Java -cp $Payload MinionCompatUpdate apply $Payload $Install
if ($LASTEXITCODE -ne 0) { throw "Compatibility simulation failed on 2.4.10 baseline." }
if ((Sha256 (Join-Path $Install "minion-0.1.0.jar")) -ne (Sha256 $TargetJar)) {
    throw "Compatibility simulation did not install the exact target JAR."
}
if ((Sha256 (Join-Path $Install "user-marker.txt")) -ne $MarkerHash) {
    throw "Compatibility simulation changed unrelated user data."
}
& $Java -cp $Payload MinionCompatUpdate apply $Payload $Install | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Repeated compatibility update should be a verified no-op." }

$Unknown = Join-Path $Verify "unknown"
New-Item -ItemType Directory -Force -Path $Unknown | Out-Null
Copy-Item -LiteralPath $OldJar -Destination (Join-Path $Unknown "minion-0.1.0.jar")
$UnknownHash = Sha256 (Join-Path $Unknown "minion-0.1.0.jar")
& $Java -cp $Payload MinionCompatUpdate apply $Payload $Unknown 2>$null | Out-Null
if ($LASTEXITCODE -eq 0) { throw "Non-2.4.10 source JAR was not rejected." }
if ((Sha256 (Join-Path $Unknown "minion-0.1.0.jar")) -ne $UnknownHash) {
    throw "Rejected source JAR was modified."
}

$Sums = Get-ChildItem -LiteralPath $PackageDir -Recurse -File |
    Sort-Object FullName |
    ForEach-Object { (Sha256 $_.FullName).ToUpperInvariant() + "  " + $_.FullName.Substring($PackageDir.Length + 1).Replace("\", "/") }
[IO.File]::WriteAllText((Join-Path $PackageDir "SHA256SUMS.txt"),
    ($Sums -join [Environment]::NewLine) + [Environment]::NewLine, ([Text.UTF8Encoding]::new($false)))

[IO.Compression.ZipFile]::CreateFromDirectory($PackageDir, $Archive,
    [IO.Compression.CompressionLevel]::Optimal, $false)
[IO.File]::WriteAllText("$Archive.sha256", (Sha256 $Archive) + [Environment]::NewLine,
    [Text.Encoding]::ASCII)

$Extracted = Join-Path $Verify "final-extracted"
[IO.Compression.ZipFile]::ExtractToDirectory($Archive, $Extracted)
& $Java -cp (Join-Path $Extracted "payload") MinionCompatUpdate verify (Join-Path $Extracted "payload")
if ($LASTEXITCODE -ne 0) { throw "Final extracted package verification failed." }
$FinalInstall = Join-Path $Verify "final-install"
New-Item -ItemType Directory -Force -Path $FinalInstall | Out-Null
Copy-Item -LiteralPath $BaseJar -Destination (Join-Path $FinalInstall "minion-0.1.0.jar")
& $Java -cp (Join-Path $Extracted "payload") MinionCompatUpdate apply (Join-Path $Extracted "payload") $FinalInstall
if ($LASTEXITCODE -ne 0) { throw "Final extracted compatibility apply failed." }
if ((Sha256 (Join-Path $FinalInstall "minion-0.1.0.jar")) -ne (Sha256 $TargetJar)) {
    throw "Final extracted update did not produce the target JAR."
}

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
    Version = $Version
    BaseVersion = $BaseVersion
    Mode = "full JAR compatibility"
    SizeMiB = [math]::Round((Get-Item $DeliveredZip).Length / 1MB, 2)
    Sha256 = (Get-Content -Raw $DeliveredHash).Trim()
} | Format-List
