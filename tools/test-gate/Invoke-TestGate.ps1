#requires -Version 5.1
<#
.SYNOPSIS
  Minion 分级回归门禁：L0 / L1 / L3 定向测试，L2 独占全量，离线 Maven。
.DESCRIPTION
  纯 PowerShell，脚本自身不访问网络。参数、默认值、退出码和例子见脚本自带的说明：加 -Help 运行即可打印。
  分层规则见仓库根 CLAUDE.md「分层测试规则（L0/L1/L2/L3）」。
.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File tools/test-gate/Invoke-TestGate.ps1 -Help
.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File tools/test-gate/Invoke-TestGate.ps1 -Level L0 -TestClasses AboutOfflineTest
#>
[CmdletBinding()]
param(
    [string]$Level = '',

    [string[]]$TestClasses = @(),

    [string]$WorkDir = '',

    [string]$JdkHome = '',

    [string]$MavenCmd = '',

    [string]$MavenRepo = '',

    [string[]]$ExtraArgs = @(),

    [int]$TimeoutMinutes = 0,

    [double]$LockTimeoutMinutes = 0,

    [switch]$SkipLock,

    [int]$MinExpectedL2Classes = 800,

    [switch]$Help
)

$ErrorActionPreference = 'Stop'

if ($PSVersionTable.PSVersion.Major -lt 6) {
    $scriptBytes = [System.IO.File]::ReadAllBytes($PSCommandPath)
    if ($scriptBytes.Length -lt 3 -or $scriptBytes[0] -ne 0xEF -or $scriptBytes[1] -ne 0xBB -or $scriptBytes[2] -ne 0xBF) {
        Write-Host '[TestGate] Invoke-TestGate.ps1 has lost its UTF-8 BOM. Windows PowerShell 5.1 cannot read this Chinese script correctly (text garbles, a comment can swallow the next line). Re-save tools/test-gate/Invoke-TestGate.ps1 as UTF-8 with BOM. Maven was not run.'
        exit 1
    }
}
# 上面是 BOM 自检：这份脚本带中文，Windows PowerShell 5.1 读无 BOM 的 UTF-8 会按 ANSI 代码页解码，不只文案乱，
# 注释行还可能把下一行并进去。所以它排在所有中文之前、提示语只用 ASCII，说明也写在它后面。

$BuiltinToolsRoot = 'C:\Users\zhangminjie\Documents\kimi\tasks\2026-12-06\06-29-53-16eee7dd\.tools'

# L1 固定名单：脚本自己并进执行列表，调用方只传本批变更类也不会漏跑核心门禁
$L1FixedTestClasses = @(
    'PermissionEngineTest', 'RestrictedPolicyTest', 'CrashDiagnosticsTest', 'AgentLoopTest',
    'ParentResumeDispatchTest', 'BrowserMirrorTest', 'AgentActionRecoveryV27Test', 'AgentHttpActionRecoveryV27Test'
)

# L2 的 -ExtraArgs 白名单：只放行不影响「跑哪些用例」的环境和运行参数。-q 不在列，它会压掉 Maven 总汇总，L2 就没法对账。
$L2ExtraArgWhitelist = @('-Dfile.encoding=', '-Duser.language=', '-Duser.country=', '-Dminion.browser.chrome=')
$L2ExtraFlagWhitelist = @('-B', '--batch-mode', '-ntp', '--no-transfer-progress')

# mvn.cmd 启动时会在调用 java 之前、退出之后各执行一次 %USERPROFILE% 下的启动脚本（.bat 和 .cmd 两种后缀都找），
# 它们能改 MAVEN_OPTS / MAVEN_ARGS，所以和安全闸的其它来源一样要扫
$MavenRcScriptNames = @('mavenrc_pre.bat', 'mavenrc_pre.cmd', 'mavenrc_post.bat', 'mavenrc_post.cmd')

# L2 新报告类数的硬下限：-MinExpectedL2Classes 调得再低也不能低于它
$MinExpectedL2ClassesFloor = 600

$UsageText = @"
Minion 分级回归门禁（L0 / L1 / L3 定向测试，L2 独占全量；离线 Maven，增量编译不 clean）

用法
  powershell -NoProfile -ExecutionPolicy Bypass -File tools/test-gate/Invoke-TestGate.ps1 -Level <L0|L1|L2|L3> [-TestClasses <类列表>] [选项]

参数
  -Level L0|L1|L2|L3           必填。L0 / L1 / L3 是定向测试；L2 是全量，不接受 -TestClasses。
  -TestClasses <类列表>         测试类，数组或逗号分隔字符串；简名（在 src/test/java 下须唯一）或全限定名。
                                L0 / L3 必填。L1 会自动并入固定 8 类（见下），不传就只跑固定 8 类。
  -WorkDir <目录>               仓库根（须含 pom.xml）。默认：脚本所在目录向上两级。
  -JdkHome <目录>               JDK8。默认：环境变量 MINION_TESTGATE_JAVA_HOME；没有就用内置路径 <工具目录>\jdk8
  -MavenCmd <mvn.cmd>           Maven。默认：环境变量 MINION_TESTGATE_MAVEN_CMD；没有就用内置路径 <工具目录>\maven\bin\mvn.cmd
  -MavenRepo <仓库目录>         Maven 本地仓库，经 -Dmaven.repo.local 传给 Maven。默认：环境变量 MINION_TESTGATE_MAVEN_REPO；
                                没有就用内置路径 <工具目录>\m2\repository
                                这三项的优先级：显式参数 > 环境变量 > 内置默认。<工具目录> = $BuiltinToolsRoot
  -ExtraArgs <参数...>          追加给 Maven 的参数。给多个就逗号连写，且每段都以 - 开头（如 -Da=1,-Db=2）；值里带逗号的不要连写。
                                L2 只放行白名单，其余一律在调用 Maven 之前拒绝：
                                  -Dfile.encoding=…、-Duser.language=…、-Duser.country=…、-Dminion.browser.chrome=…
                                  -B / --batch-mode、-ntp / --no-transfer-progress
  -TimeoutMinutes <分钟>        Maven 运行超时。默认 L0=20 / L1=30 / L2=90 / L3=30。超时只清理本次启动的进程树。
  -LockTimeoutMinutes <分钟>    机器锁被占用时最多排队多久。默认 0 = 不排队：立即拒绝（退出码 3）并打印当前属主。
  -MinExpectedL2Classes <个数>  L2 完整性的下限：本次新写的测试类报告少于这个数就判失败。默认 800，最低 $MinExpectedL2ClassesFloor，不能再低。
                                依据：现在全量是 944 个测试类（2026-12-22 按编译产物数），12-20 的历史样本是 852 个；
                                正常增删用例不会让全量一次掉到 600 以下，而任何真正的过滤（只跑个别类、个别包）都远低于它。
  -SkipLock                    仅限调试：跳过机器级互斥锁。
  -Help                        只打印本说明。

L1 固定 8 类（脚本自动并进执行列表；回执里分别记请求的和实际执行的）
  PermissionEngineTest、RestrictedPolicyTest、CrashDiagnosticsTest、AgentLoopTest、ParentResumeDispatchTest、
  BrowserMirrorTest、AgentActionRecoveryV27Test、AgentHttpActionRecoveryV27Test

默认行为
  1. 离线 Maven：mvn -o -Dmaven.repo.local=<MavenRepo> ... test，不 clean。
     L0 / L1 / L3：-Dtest=<全限定类列表> -Dsurefire.failIfNoSpecifiedTests=true test；L2：test（全量）。
  2. 机器级互斥锁：命名 Mutex Global\MinionTestGateLock（跨登录会话），属主登记固定在
     %ProgramData%\minion-test-gate\owner.json（属主 PID 与进程启动时间、commit、Level、开始时间、工作目录，
     Maven 启动进程 PID 与它的启动时间）。
     不降级：建不了全局 Mutex，或登记目录不可写、登记写不进去，直接以退出码 3 拒绝启动，不退回 Local\ 或 %TEMP%；
     要跳过互斥只能显式 -SkipLock。
     同一台电脑同一时刻只有一个门禁在跑 Maven；拿不到锁默认立即拒绝，要排队才给 -LockTimeoutMinutes。
     上一个持锁进程异常退出后，下一次拿到锁时按登记核对 PID 与启动时间，只清理它遗留的测试进程树；本脚本进程及其祖先、
     对不上身份的进程一律不碰。
     收尾顺序：结束本次启动的遗留进程树 → 释放 Mutex → 确认登记仍是本进程（PID 与启动时间一致）后才删除。
  3. 安全闸（命中即在调用 Maven 之前退出）。来源：-ExtraArgs、全部环境变量、.mvn\maven.config 与 .mvn\jvm.config、
     %USERPROFILE% 下的 Maven 启动脚本 mavenrc_pre / mavenrc_post（.bat 或 .cmd；mvn.cmd 启动时会调用它们）。
     .mvn 的定位和本机 mvn.cmd 一致：从 WorkDir 逐级向上到盘符根，每个带 .mvn 的目录都扫（mvn.cmd 实际用的是其中第一个）；
     设置了 MAVEN_BASEDIR 时再扫 MAVEN_BASEDIR\.mvn。回执的 mvnConfigDirs 记录扫了哪些位置，没有就写明没有。
     匹配前先按 Maven 命令行的引号规则去掉 " 和 ' 并剪掉首尾空白，-D"skipTests"=true 这种写法一样拦。
       跳过测试：-DskipTests、-Dmaven.test.skip（含 .exec）
       筛选用例：-Dgroups、-DexcludedGroups、-Dincludes、-Dexcludes、-Dsurefire.includes、-Dsurefire.excludes、
                 -Dsurefire.includesFile、-Dsurefire.excludesFile、-DfailIfNoTests、-Dmaven.test.failure.ignore
       只能由脚本给：-Dtest、-Dsurefire.test、-Dsurefire.failIfNoSpecifiedTests
     L2 另外拒绝关闭原生测试：-Dminion.nativeTests 的值不是 true（大小写不限）就在调用 Maven 之前退出码 1，来源同上；
       ComputerUseFlowNativeTest、ComputerUseUiaNativeTest、WindowCaptureNativeTest 三个原生测试类必须真跑。
       定向层级（L0 / L1 / L3）不限制，可以关。
  4. 报告核验：
     L0 / L1 / L3：运行前记下每个目标类报告的时间戳和用例数（不删旧报告），运行后逐类核对
       target\surefire-reports\TEST-<全限定类名>.xml 是本次新写入的。缺报告、旧报告、一个用例都没跑、请求的用例全部被跳过，都判失败。
       回执里记每个类运行前的旧用例数和本次用例数，本次少于旧数时给出警告（不判失败：删了用例会这样，用例被筛掉也会这样）。
     L2：三道一起过才算全量，只跑 1 个类拿不到 L2 通过——
       (a) Maven 输出末尾的「Tests run: N, Failures: F, Errors: E, Skipped: S」总汇总，要与本次新写 XML 的合计逐项相等
           （测试被整个跳过、或输出被 -q 之类压掉而找不到这一行时，直接判失败）；
       (b) 本次新报告的测试类数不少于 -MinExpectedL2Classes；
       (c) -ExtraArgs 只放行上面的白名单。
  5. 输出：开始 / 结束时间、总耗时、按类与合计的 tests / failures / errors / skipped，并落盘
     target\test-gate-receipts\<UTC时间戳>-<Level>\：receipt.json、maven-stdout.log、maven-stderr.log、
     class-summary.csv、surefire-reports\（本次新报告的副本）。
  6. 回执只证明自动化：所有层级的 receipt.json 都写 automationOnly=true、acceptanceCertified=false（没有能让它变成 true 的开关），
     并记下运行环境的指纹——操作系统版本、PowerShell 版本、探测到的 Chrome 版本（探测不到就写「未检测到」；
     探测顺序与 ChromeLauncher.detect 相同，只读注册表和文件信息，不启动 Chrome），以及是否发现了 mavenrc 启动脚本（mavenRc）。
  7. L3 的三条边界：
     目标机没有 Chrome 时，ChromeLauncherLaunchRealTest 会被 JUnit Assume 整类跳过，门禁按设计判 FAIL（退出码非零，
       防止拿「没跑」冒充现场证据，不是脚本故障）；请到有 Chrome 的机器跑，或把这类只依赖环境的类从 -TestClasses 里去掉。
     脚本要求 Windows PowerShell 5.1；Win7 自带的 PowerShell 2.0 不能直接运行，要先装 WMF 5.1。PowerShell 7 按语法对照应可运行，但没有实机验证过。
     在非 Win7、非 Chrome 109 的机器上跑 L3，只代表列出的 JUnit 类在本机自动化跑通，不等于实机发版验收通过。

退出码
  0 通过；1 参数 / 安全闸 / Maven 失败或超时；2 门禁校验不通过（缺报告、旧报告、统计有失败）；
  3 机器锁不可用：被占用（默认不排队时立即拒绝，或排队到上限仍没拿到），或建不了全局 Mutex、属主登记写不进去。

例子
  L0：-Level L0 -TestClasses AboutOfflineTest
  L1：-Level L1 -TestClasses <本批变更类> -LockTimeoutMinutes 30      （固定 8 类自动并入，不用自己写）
  L2：-Level L2
"@

if ($Help) {
    Write-Host $UsageText
    exit 0
}

function Write-GateLog {
    param([string]$Message)
    $stamp = (Get-Date).ToString('yyyy-MM-dd HH:mm:ss')
    Write-Host "[$stamp][TestGate] $Message"
}

# 门禁自己的拒绝（参数、安全闸、锁）：只报一行原因和退出码，不当成脚本异常打印内部位置
$gateRejected = $false
$gateRejectCode = 1

function Stop-Gate {
    param([string]$Message, [int]$Code = 1)
    $script:gateRejected = $true
    $script:gateRejectCode = $Code
    throw $Message
}

function Expand-CsvList {
    param([string[]]$Values)
    $result = New-Object System.Collections.ArrayList
    foreach ($item in @($Values)) {
        if ($null -eq $item) { continue }
        foreach ($part in ($item -split ',')) {
            $trimmed = $part.Trim()
            if ($trimmed.Length -gt 0) { [void]$result.Add($trimmed) }
        }
    }
    return $result.ToArray()
}

# 安全闸的唯一口径。匹配前先按 Maven 命令行的引号规则把 " 和 ' 去掉（-D"skipTests"=true 这种夹引号的写法才会现出原形）。
# 第一组会跳过或筛选用例，第二组只能由脚本给。命令行参数、环境变量、项目 .mvn 配置都按它查。
$FilterPropertyNames = @(
    'skipTests', 'maven\.test\.skip(?:\.\w+)?', 'groups', 'excludedGroups', 'includes', 'excludes',
    'surefire\.includes', 'surefire\.excludes', 'surefire\.includesFile', 'surefire\.excludesFile',
    'failIfNoTests', 'maven\.test\.failure\.ignore'
)
$ReservedPropertyNames = @('test', 'surefire\.test', 'surefire\.failIfNoSpecifiedTests')
$FilterTokenPattern = '-D\s*(' + ($FilterPropertyNames -join '|') + ')(?![\w.])'
$ReservedTokenPattern = '-D\s*(' + ($ReservedPropertyNames -join '|') + ')(?![\w.])'

function Remove-ArgQuotes {
    param([string]$Text)
    return (($Text -replace '["'']', '').Trim())
}

function Find-ForbiddenArgs {
    param([string]$Text, [switch]$SkipOnly)
    $hits = New-Object System.Collections.ArrayList
    $flat = Remove-ArgQuotes $Text
    foreach ($m in [regex]::Matches($flat, $FilterTokenPattern, [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)) {
        [void]$hits.Add($m.Value.Trim() + '（跳过或筛选用例）')
    }
    if (-not $SkipOnly) {
        foreach ($m in [regex]::Matches($flat, $ReservedTokenPattern, [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)) {
            [void]$hits.Add($m.Value.Trim() + '（只能由脚本指定）')
        }
    }
    return $hits.ToArray()
}

function Find-L2NativeTestsOff {
    # minion.nativeTests 的值不是 true（大小写不限）就算关闭原生测试；只写了参数名没给值的也算
    param([string]$Text)
    $flat = Remove-ArgQuotes $Text
    $hits = New-Object System.Collections.ArrayList
    $pattern = '-D\s*minion\.nativeTests(?![\w.])(?:\s*=\s*([^\s]*))?'
    foreach ($m in [regex]::Matches($flat, $pattern, [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)) {
        if ($m.Groups[1].Success -and $m.Groups[1].Value -ieq 'true') { continue }
        [void]$hits.Add($m.Value.Trim())
    }
    return $hits.ToArray()
}

function Test-L2ExtraArgAllowed {
    param([string]$Arg)
    foreach ($flag in $L2ExtraFlagWhitelist) {
        if ($Arg -ceq $flag) { return $true }
    }
    foreach ($prefix in $L2ExtraArgWhitelist) {
        if ($Arg.StartsWith($prefix, [System.StringComparison]::Ordinal) -and $Arg.Length -gt $prefix.Length) { return $true }
    }
    return $false
}

function Get-MavenTotals {
    # Maven 控制台末尾 Results 下面的总汇总行（不带「- in 类名」的那一种）：Tests run: N, Failures: F, Errors: E, Skipped: S。
    # 找不到返回 $null（测试被整个跳过、或输出被压掉时会这样）。
    param([string]$MavenOutput)
    $found = $null
    foreach ($line in ($MavenOutput -split "`n")) {
        $m = [regex]::Match($line, 'Tests run:\s*(\d+), Failures:\s*(\d+), Errors:\s*(\d+), Skipped:\s*(\d+)\s*$')
        if ($m.Success) {
            $found = [PSCustomObject]@{
                tests = [int]$m.Groups[1].Value
                failures = [int]$m.Groups[2].Value
                errors = [int]$m.Groups[3].Value
                skipped = [int]$m.Groups[4].Value
            }
        }
    }
    return $found
}

function Resolve-Setting {
    param([string]$ExplicitValue, [string]$EnvName, [string]$DefaultValue)
    if (-not [string]::IsNullOrWhiteSpace($ExplicitValue)) {
        return [PSCustomObject]@{ value = $ExplicitValue; source = '参数' }
    }
    $envValue = [Environment]::GetEnvironmentVariable($EnvName)
    if (-not [string]::IsNullOrWhiteSpace($envValue)) {
        return [PSCustomObject]@{ value = $envValue; source = "环境变量 $EnvName" }
    }
    return [PSCustomObject]@{ value = $DefaultValue; source = '内置默认' }
}

function Get-MavenOutputEncoding {
    # JDK8 重定向输出默认用 ANSI 代码页；环境里给 JVM 指定了 file.encoding 就按它来。
    # 不直接用 Encoding.Default：PowerShell 7 里它恒为 UTF-8，和 JDK8 的默认输出对不上。
    $jvmOpts = ([string]$env:MAVEN_OPTS) + ' ' + ([string]$env:JAVA_TOOL_OPTIONS)
    $m = [regex]::Match($jvmOpts, '-Dfile\.encoding\s*=\s*([A-Za-z0-9_\-]+)')
    if ($m.Success) {
        try { return [System.Text.Encoding]::GetEncoding($m.Groups[1].Value.Trim()) } catch {}
    }
    try {
        $cp = [System.Globalization.CultureInfo]::CurrentCulture.TextInfo.ANSICodePage
        return [System.Text.Encoding]::GetEncoding($cp)
    } catch {
        return [System.Text.Encoding]::Default
    }
}

function Get-CimProcessRows {
    try {
        return @(Get-CimInstance -ClassName Win32_Process -ErrorAction Stop)
    } catch {
        return @()
    }
}

function Test-PidExists {
    param([int]$TargetPid)
    try {
        [void](Get-Process -Id $TargetPid -ErrorAction Stop)
        return $true
    } catch {
        return $false
    }
}

function Get-ProtectedPids {
    param($Rows)
    $byPid = @{}
    foreach ($r in $Rows) { $byPid[[int]$r.ProcessId] = $r }
    $list = @([int]$PID)
    $current = [int]$PID
    $guard = 0
    while ($guard -lt 64) {
        $guard++
        if (-not $byPid.ContainsKey($current)) { break }
        $pp = [int]$byPid[$current].ParentProcessId
        if ($pp -le 0 -or -not $byPid.ContainsKey($pp) -or $list -contains $pp) { break }
        $list += $pp
        $current = $pp
    }
    return ,$list
}

function Get-OwnedProcessTree {
    # 根 PID 及其全部后代。父进程先退出后，子进程的 ParentProcessId 仍指向它，所以根已死也能把遗留的测试进程找出来。
    # 只收创建时间不早于 NotBeforeUtc 的进程，把早于属主就存在、只是父进程号碰得上的进程挡在外面。
    # 这道时间闸挡不住 PID 复用（复用者一定更晚创建）；还活着的根另按启动时间核对，见 Stop-OwnedProcessTree。
    param($Rows, [int]$RootPid, [datetime]$NotBeforeUtc, [int[]]$ProtectedPids)
    $byParent = @{}
    foreach ($r in $Rows) {
        $pp = [int]$r.ParentProcessId
        if (-not $byParent.ContainsKey($pp)) { $byParent[$pp] = New-Object System.Collections.ArrayList }
        [void]$byParent[$pp].Add($r)
    }
    $seen = @{}
    $seen[$RootPid] = $true
    foreach ($p in $ProtectedPids) { $seen[[int]$p] = $true }
    $descendants = New-Object System.Collections.ArrayList
    $queue = New-Object System.Collections.Queue
    $queue.Enqueue($RootPid)
    while ($queue.Count -gt 0) {
        $current = [int]$queue.Dequeue()
        if (-not $byParent.ContainsKey($current)) { continue }
        foreach ($r in $byParent[$current]) {
            $cid = [int]$r.ProcessId
            if ($cid -le 0 -or $seen.ContainsKey($cid)) { continue }
            $seen[$cid] = $true
            $createdUtc = ([datetime]$r.CreationDate).ToUniversalTime()
            if ($createdUtc -lt $NotBeforeUtc) { continue }
            [void]$descendants.Add([PSCustomObject]@{ pid = $cid; name = [string]$r.Name; startedUtc = $createdUtc })
            $queue.Enqueue($cid)
        }
    }
    return [PSCustomObject]@{ rootPid = $RootPid; descendants = $descendants.ToArray() }
}

function Stop-VerifiedProcess {
    # 结束前按启动时间复核身份（进程快照与结束之间 PID 可能被复用）；对不上、打不开的都不动。
    param([int]$TargetPid, [datetime]$ExpectedStartUtc)
    if ($TargetPid -le 0 -or $TargetPid -eq $PID) { return $false }
    try {
        $p = Get-Process -Id $TargetPid -ErrorAction Stop
        $actual = $p.StartTime.ToUniversalTime()
        if ([Math]::Abs(($actual - $ExpectedStartUtc).TotalSeconds) -gt 2) {
            Write-GateLog "PID=$TargetPid 的启动时间与快照不符（疑似 PID 复用），不动它。"
            return $false
        }
        Stop-Process -Id $TargetPid -Force -ErrorAction Stop
        return $true
    } catch {
        return $false
    }
}

function Stop-OwnedProcessTree {
    # 只结束 RootPid 自己和它 NotBeforeUtc 之后创建的后代；本脚本进程及其祖先链永不进清单。
    # RootIsDead：根已知退出（接手陈旧属主时），沿它的父进程链只清后代。
    # RootStartUtc：根还活着时它登记的启动时间；与现在这个 PID 的启动时间对不上（PID 已复用）就整棵树都不碰。
    param([int]$RootPid, [datetime]$NotBeforeUtc, [string]$Reason, [switch]$RootIsDead, [object]$RootStartUtc = $null)
    $killed = New-Object System.Collections.ArrayList
    if ($RootPid -le 0 -or $RootPid -eq $PID) { return $killed.ToArray() }
    $rows = Get-CimProcessRows
    $protected = Get-ProtectedPids -Rows $rows
    if ($protected -contains $RootPid) {
        Write-GateLog "根 PID=$RootPid 是本脚本进程或它的祖先，拒绝清理。"
        return $killed.ToArray()
    }
    $rootRow = @($rows | Where-Object { [int]$_.ProcessId -eq $RootPid }) | Select-Object -First 1
    $rootStartUtc = $null
    if (-not $RootIsDead) {
        if ($null -eq $rootRow) {
            Write-GateLog "根进程 PID=$RootPid 已经退出，不用清理。"
            return $killed.ToArray()
        }
        $rootStartUtc = ([datetime]$rootRow.CreationDate).ToUniversalTime()
        $identityOk = ($rootStartUtc -ge $NotBeforeUtc)
        if ($null -ne $RootStartUtc) {
            $identityOk = ([Math]::Abs(($rootStartUtc - $RootStartUtc).TotalSeconds) -le 2)
        }
        if (-not $identityOk) {
            Write-GateLog "根 PID=$RootPid 上现在的进程不是登记的那个（启动时间对不上，PID 已被复用），整棵树都不碰。"
            return $killed.ToArray()
        }
    }
    $tree = Get-OwnedProcessTree -Rows $rows -RootPid $RootPid -NotBeforeUtc $NotBeforeUtc -ProtectedPids $protected
    $targets = @($tree.descendants)
    Write-GateLog ("准备清理进程树（原因：{0}）：根 PID={1}，后代 PID=[{2}]" -f $Reason, $RootPid, (($targets | ForEach-Object { $_.pid }) -join ','))
    if ($targets.Count -gt 1) { [array]::Reverse($targets) }
    foreach ($t in $targets) {
        if (Stop-VerifiedProcess -TargetPid $t.pid -ExpectedStartUtc $t.startedUtc) {
            [void]$killed.Add("$($t.pid)($($t.name))")
        }
    }
    if ($null -ne $rootStartUtc) {
        if (Stop-VerifiedProcess -TargetPid $RootPid -ExpectedStartUtc $rootStartUtc) {
            [void]$killed.Add("$RootPid($($rootRow.Name))")
        }
    }
    if ($killed.Count -gt 0) { Write-GateLog "已结束 PID：$($killed -join ', ')" }
    return $killed.ToArray()
}

function Read-OwnerRecord {
    param([string]$Path)
    if ([string]::IsNullOrEmpty($Path)) { return $null }
    try {
        if (Test-Path $Path) {
            $text = [System.IO.File]::ReadAllText($Path)
            if (-not [string]::IsNullOrWhiteSpace($text)) {
                return ($text | ConvertFrom-Json)
            }
        }
    } catch {
        Write-GateLog "读取 owner.json 失败（忽略并稍后覆盖）：$($_.Exception.Message)"
    }
    return $null
}

function Get-OwnerStartTicks {
    # 属主进程的启动时间（UTC ticks）。先读数字形式的 ticks；旧版记录只有 ISO 字符串时按往返格式解析。
    # 不用 [string] 再 Parse：PowerShell 7 的 ConvertFrom-Json 会把 ISO 日期先转成 DateTime，往返一趟会差出时区偏移。
    param($Owner)
    if ($null -eq $Owner) { return $null }
    $ticksProp = $Owner.PSObject.Properties['processStartTimeUtcTicks']
    if ($null -ne $ticksProp) {
        $ticks = [long]0
        if ([long]::TryParse([string]$ticksProp.Value, [ref]$ticks) -and $ticks -gt 0) { return $ticks }
    }
    $isoProp = $Owner.PSObject.Properties['processStartTimeUtc']
    if ($null -ne $isoProp -and $null -ne $isoProp.Value) {
        if ($isoProp.Value -is [datetime]) { return ([datetime]$isoProp.Value).ToUniversalTime().Ticks }
        $parsed = [datetime]::MinValue
        if ([datetime]::TryParse([string]$isoProp.Value, [System.Globalization.CultureInfo]::InvariantCulture, [System.DateTimeStyles]::RoundtripKind, [ref]$parsed)) {
            return $parsed.ToUniversalTime().Ticks
        }
    }
    return $null
}

function Test-OwnerProcessAlive {
    # 属主进程是否还活着：PID 存在，且启动时间与登记的一致（防 PID 复用）。
    # 没有登记启动时间的旧记录、读不到启动时间的进程，都按活着算：拿不准时一律不清理。
    param($Owner)
    if ($null -eq $Owner) { return $false }
    $ownerPid = 0
    if (-not [int]::TryParse([string]$Owner.pid, [ref]$ownerPid) -or $ownerPid -le 0) { return $false }
    try {
        $proc = Get-Process -Id $ownerPid -ErrorAction Stop
    } catch {
        return $false
    }
    $recordedTicks = Get-OwnerStartTicks -Owner $Owner
    if ($null -eq $recordedTicks) { return $true }
    try {
        $actualTicks = $proc.StartTime.ToUniversalTime().Ticks
    } catch {
        return $true
    }
    return ([Math]::Abs($actualTicks - $recordedTicks) -le [TimeSpan]::FromSeconds(2).Ticks)
}

function Clear-StaleOwner {
    # 只在已经拿到 Mutex 之后调用。持锁进程异常退出后，Mutex 要么以「被废弃」交给已经在等的进程，要么随最后一个句柄一起消失，
    # 下一个门禁都能立刻拿到锁，光靠 Mutex 认不出前任是异常退出，所以靠它留下的 owner.json：核对进程启动时间确认它确实不在了，
    # 再只结束它启动时间之后创建的遗留测试进程。owner.json 由调用方紧接着用自己的记录覆盖。
    param($StaleOwner, [string]$TakeoverReason)
    if ($null -eq $StaleOwner) { return }
    $stalePid = 0
    [void][int]::TryParse([string]$StaleOwner.pid, [ref]$stalePid)
    if ($stalePid -le 0 -or $stalePid -eq $PID) { return }
    Write-GateLog "锁接管检查：$TakeoverReason；原属主 PID=$stalePid"
    if (Test-OwnerProcessAlive -Owner $StaleOwner) {
        Write-GateLog "原属主进程 PID=$stalePid 还在，但已不持锁（正常释放后只差清理登记），不清理任何进程。"
        return
    }
    $startTicks = Get-OwnerStartTicks -Owner $StaleOwner
    $notBefore = [datetime]::MinValue
    if ($null -ne $startTicks) {
        $notBefore = [datetime]::SpecifyKind((New-Object DateTime([long]$startTicks)), [System.DateTimeKind]::Utc).AddSeconds(-2)
    }
    $roots = New-Object System.Collections.ArrayList
    if (Test-PidExists -TargetPid $stalePid) {
        Write-GateLog "原属主 PID=$stalePid 上现在是别的进程（PID 已被复用），不沿它往下找。"
    } else {
        [void]$roots.Add([PSCustomObject]@{ pid = $stalePid; dead = $true; what = '已退出的属主进程' })
    }
    $mavenProp = $StaleOwner.PSObject.Properties['mavenPid']
    $staleMavenPid = 0
    if ($null -ne $mavenProp) { [void][int]::TryParse([string]$mavenProp.Value, [ref]$staleMavenPid) }
    $mavenTicks = [long]0
    $mavenTicksProp = $StaleOwner.PSObject.Properties['mavenStartTimeUtcTicks']
    if ($null -ne $mavenTicksProp) { [void][long]::TryParse([string]$mavenTicksProp.Value, [ref]$mavenTicks) }
    if ($staleMavenPid -gt 0 -and $staleMavenPid -ne $PID) {
        # 属主 PID 被复用时靠它找遗留进程；同样按启动时间核对，复用了 PID 的别的进程不碰
        $launcher = [PSCustomObject]@{ pid = $staleMavenPid; processStartTimeUtcTicks = [string]$mavenTicks }
        if ($mavenTicks -gt 0 -and (Test-OwnerProcessAlive -Owner $launcher)) {
            [void]$roots.Add([PSCustomObject]@{
                pid = $staleMavenPid
                dead = $false
                what = '它登记的 Maven 启动进程 mavenPid'
                startUtc = [datetime]::SpecifyKind((New-Object DateTime($mavenTicks)), [System.DateTimeKind]::Utc)
            })
        } elseif (Test-PidExists -TargetPid $staleMavenPid) {
            Write-GateLog "登记的 Maven 启动进程 mavenPid=$staleMavenPid 上现在是别的进程（PID 已复用，或登记里没有它的启动时间），不碰它。"
        }
    }
    foreach ($r in $roots) {
        Write-GateLog "原属主 PID=$stalePid 已退出，只清理它遗留的测试进程（从$($r.what) PID=$($r.pid) 往下找）。"
        Stop-OwnedProcessTree -RootPid $r.pid -NotBeforeUtc $notBefore -Reason "接手已退出属主 PID=$stalePid 遗留的测试进程" -RootIsDead:$($r.dead) -RootStartUtc $(if ($r.dead) { $null } else { $r.startUtc }) | Out-Null
    }
}

function Write-OwnerRecord {
    param([string]$Path, $Record)
    $json = $Record | ConvertTo-Json -Depth 4
    $bytes = (New-Object System.Text.UTF8Encoding($false)).GetBytes($json)
    # 上一个持锁者放锁后会独占打开登记、确认是自己的再删；撞上就稍等重试
    for ($attempt = 0; $attempt -lt 20; $attempt++) {
        try {
            [System.IO.File]::WriteAllBytes($Path, $bytes)
            return
        } catch [System.IO.IOException] {
            if ($attempt -eq 19) { throw }
            Start-Sleep -Milliseconds 50
        }
    }
}

function Remove-OwnOwnerRecord {
    # 放锁之后才调用。独占打开后再核对 PID 与进程启动时间：核对与清空之间别人写不进来，
    # 新持锁者已经覆盖上去的登记不会被当成自己的删掉。返回是否删掉了登记
    param([string]$Path)
    if ([string]::IsNullOrEmpty($Path) -or -not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $false }
    try {
        $stream = New-Object System.IO.FileStream($Path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
    } catch {
        return $false
    }
    try {
        $length = [int]$stream.Length
        $bytes = New-Object byte[] $length
        if ($length -gt 0) { [void]$stream.Read($bytes, 0, $length) }
        $current = ([System.Text.Encoding]::UTF8.GetString($bytes) | ConvertFrom-Json)
        $isMine = ($null -ne $current -and [string]$current.pid -eq [string]$PID -and (Get-OwnerStartTicks -Owner $current) -eq $script:selfStartTicks)
        if (-not $isMine) { return $false }
        $stream.SetLength(0)
        $stream.Flush()
    } catch {
        return $false
    } finally {
        $stream.Dispose()
    }
    try {
        # 文件已清空；要是这期间新持锁者已经重新写满，就不是我的了，不删
        if ((Get-Item -LiteralPath $Path).Length -eq 0) {
            Remove-Item -LiteralPath $Path -Force -ErrorAction Stop
            return $true
        }
    } catch {}
    return $false
}

function Write-Utf8Json {
    param([string]$Path, $Data)
    $json = $Data | ConvertTo-Json -Depth 8
    [System.IO.File]::WriteAllText($Path, $json, (New-Object System.Text.UTF8Encoding($false)))
}

function Get-DeclaredPackage {
    # 包名以源码里的 package 声明为准（Surefire 报告文件名用的就是它）；没有声明时才按目录相对 src\test\java 推
    param([System.IO.FileInfo]$File)
    $decl = Select-String -LiteralPath $File.FullName -Pattern '^\s*package\s+([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*)\s*;' | Select-Object -First 1
    if ($null -ne $decl) { return $decl.Matches[0].Groups[1].Value }
    $marker = 'src\test\java\'
    $idx = $File.FullName.ToLowerInvariant().LastIndexOf($marker)
    if ($idx -ge 0) { return ($File.FullName.Substring($idx + $marker.Length).TrimEnd('\') -replace '\\', '.') }
    return ''
}

function Resolve-TestClass {
    # 把简名或全限定名解析成真实的全限定名，调用 Maven 之前做：类不存在、简名有歧义都不跑 Maven
    param([string]$TestSrcRoot, [string]$Name)
    $clean = $Name.Trim()
    if ($clean.EndsWith('.java')) { $clean = $clean.Substring(0, $clean.Length - 5) }
    # 只认类名（字母 / 数字 / 下划线，可带包名点号）：不接受通配符、方法名、路径，免得匹配到的和要核对报告的对不上
    if ($clean -notmatch '^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*$') {
        Stop-Gate "测试类名 '$Name' 不是合法类名（只认简名或全限定名，不支持通配符、#方法名 和路径），未执行 Maven。"
    }
    if (-not $script:testSourceIndexReady) {
        $script:testSourceIndex = @{}
        foreach ($f in @(Get-ChildItem -LiteralPath $TestSrcRoot -Recurse -File -Filter '*.java')) {
            if (-not $script:testSourceIndex.ContainsKey($f.Name)) { $script:testSourceIndex[$f.Name] = New-Object System.Collections.ArrayList }
            [void]$script:testSourceIndex[$f.Name].Add($f)
        }
        $script:testSourceIndexReady = $true
    }
    $dot = $clean.LastIndexOf('.')
    $simple = if ($dot -ge 0) { $clean.Substring($dot + 1) } else { $clean }
    $fileName = $simple + '.java'
    if (-not $script:testSourceIndex.ContainsKey($fileName)) {
        Stop-Gate "测试类 '$Name' 不存在：src\test\java 下没有 $fileName（只认类名，不支持通配符），未执行 Maven。"
    }
    $fqns = New-Object System.Collections.ArrayList
    foreach ($f in $script:testSourceIndex[$fileName]) {
        $pkg = Get-DeclaredPackage -File $f
        $fqn = if ($pkg.Length -gt 0) { "$pkg.$simple" } else { $simple }
        if (-not $fqns.Contains($fqn)) { [void]$fqns.Add($fqn) }
    }
    if ($dot -ge 0) {
        $matched = @($fqns | Where-Object { $_ -eq $clean })
        if ($matched.Count -eq 0) {
            Stop-Gate "测试类 '$Name' 不存在：$fileName 实际在 [$($fqns -join ', ')]，请用真实的全限定名或简名，未执行 Maven。"
        }
        return [string]$matched[0]
    }
    if ($fqns.Count -gt 1) {
        Stop-Gate "测试简名 '$Name' 对应多个类：[$($fqns -join ', ')]，请传全限定类名，未执行 Maven。"
    }
    return [string]$fqns[0]
}

function Get-XmlIntAttr {
    param($Node, [string]$AttrName)
    $raw = $Node.GetAttribute($AttrName)
    if ([string]::IsNullOrEmpty($raw)) { return 0 }
    $val = 0
    if ([int]::TryParse($raw, [ref]$val)) { return $val }
    return 0
}

function Read-SurefireXml {
    param([string]$XmlPath)
    $xml = New-Object System.Xml.XmlDocument
    $xml.XmlResolver = $null
    $xml.Load($XmlPath)
    $root = $xml.DocumentElement
    $tests = 0; $failures = 0; $errors = 0; $skipped = 0
    $seconds = 0.0
    $failedDetails = New-Object System.Collections.ArrayList
    $skippedCases = New-Object System.Collections.ArrayList
    if ($root.LocalName -eq 'testsuites') {
        foreach ($suite in $root.ChildNodes) {
            if ($suite.NodeType -eq [System.Xml.XmlNodeType]::Element -and $suite.LocalName -eq 'testsuite') {
                $tests += Get-XmlIntAttr $suite 'tests'
                $failures += Get-XmlIntAttr $suite 'failures'
                $errors += Get-XmlIntAttr $suite 'errors'
                $skipped += Get-XmlIntAttr $suite 'skipped'
                $seconds += Get-XmlDoubleAttr $suite 'time'
            }
        }
    } else {
        $tests = Get-XmlIntAttr $root 'tests'
        $failures = Get-XmlIntAttr $root 'failures'
        $errors = Get-XmlIntAttr $root 'errors'
        $skipped = Get-XmlIntAttr $root 'skipped'
        $seconds = Get-XmlDoubleAttr $root 'time'
    }
    foreach ($case in $xml.SelectNodes('//testcase')) {
        $cls = $case.GetAttribute('classname')
        $method = $case.GetAttribute('name')
        $hasSkip = $false
        foreach ($child in $case.ChildNodes) {
            if ($child.NodeType -eq [System.Xml.XmlNodeType]::Element) {
                if ($child.LocalName -eq 'skipped') { $hasSkip = $true }
                if ($child.LocalName -eq 'failure' -or $child.LocalName -eq 'error') {
                    $msg = $child.GetAttribute('message')
                    if ([string]::IsNullOrEmpty($msg)) { $msg = $child.InnerText }
                    if ($msg.Length -gt 400) { $msg = $msg.Substring(0, 400) }
                    [void]$failedDetails.Add("$cls#$method [$($child.LocalName)]: $msg")
                }
            }
        }
        if ($hasSkip) { [void]$skippedCases.Add("$cls#$method") }
    }
    return [PSCustomObject]@{
        tests = $tests
        failures = $failures
        errors = $errors
        skipped = $skipped
        seconds = $seconds
        failureDetails = $failedDetails.ToArray()
        skippedTests = $skippedCases.ToArray()
    }
}

function Get-XmlDoubleAttr {
    param($Node, [string]$AttrName)
    $val = [double]0
    if ([double]::TryParse($Node.GetAttribute($AttrName), [System.Globalization.NumberStyles]::Float, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$val) -and -not [double]::IsNaN($val) -and -not [double]::IsInfinity($val)) {
        return $val
    }
    return [double]0
}

function Quote-CmdToken {
    param([string]$Token)
    $escaped = $Token -replace '"', '\"'
    return '"' + $escaped + '"'
}

function Get-ChromeFingerprint {
    # 只读探测本机 Chrome，顺序与 ChromeLauncher.detect 相同：-Dminion.browser.chrome → HKCU App Paths → 用户目录 → HKLM（64 位与 32 位视图）
    # → Program Files。不启动 Chrome、不调 reg.exe。版本先看注册表 BLBeacon，再看安装目录里的版本文件夹，最后看 chrome.exe 的文件版本。
    param([string[]]$ExtraArgsList)
    $result = [PSCustomObject]@{ detected = $false; path = $null; version = $null; source = ''; versionSource = ''; note = '' }
    try {
        $appPaths = 'SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\chrome.exe'
        $candidates = New-Object System.Collections.ArrayList
        foreach ($e in $ExtraArgsList) {
            $m = [regex]::Match([string]$e, '^-Dminion\.browser\.chrome=(.+)$')
            if ($m.Success) { [void]$candidates.Add(@{ path = $m.Groups[1].Value; source = '系统属性 minion.browser.chrome' }) }
        }
        [void]$candidates.Add(@{ key = "Registry::HKEY_CURRENT_USER\$appPaths"; source = '注册表 App Paths（当前用户）' })
        if (-not [string]::IsNullOrEmpty($env:LOCALAPPDATA)) {
            [void]$candidates.Add(@{ path = (Join-Path $env:LOCALAPPDATA 'Google\Chrome\Application\chrome.exe'); source = '常见安装位置（当前用户）' })
        }
        [void]$candidates.Add(@{ key = "Registry::HKEY_LOCAL_MACHINE\$appPaths"; source = '注册表 App Paths（本机）' })
        [void]$candidates.Add(@{ key = "Registry::HKEY_LOCAL_MACHINE\SOFTWARE\WOW6432Node\$appPaths"; source = '注册表 App Paths（32 位视图）' })
        [void]$candidates.Add(@{ path = 'C:\Program Files\Google\Chrome\Application\chrome.exe'; source = '常见安装位置' })
        [void]$candidates.Add(@{ path = 'C:\Program Files (x86)\Google\Chrome\Application\chrome.exe'; source = '常见安装位置' })
        foreach ($c in $candidates) {
            if ($result.detected) { break }
            $found = $null
            if ($c.ContainsKey('key')) {
                try { $found = [string](Get-ItemProperty -LiteralPath $c.key -ErrorAction Stop).'(default)' } catch { $found = $null }
            } else {
                $found = [string]$c.path
            }
            if ([string]::IsNullOrWhiteSpace($found)) { continue }
            $found = $found.Trim().Trim('"')
            if (Test-Path -LiteralPath $found -PathType Leaf) {
                $result.detected = $true
                $result.path = $found
                $result.source = $c.source
            }
        }
        if (-not $result.detected) { $result.note = '未检测到 Chrome'; return $result }
        $version = $null
        foreach ($hive in @('HKEY_CURRENT_USER', 'HKEY_LOCAL_MACHINE')) {
            try {
                $beacon = [string](Get-ItemProperty -LiteralPath "Registry::$hive\SOFTWARE\Google\Chrome\BLBeacon" -ErrorAction Stop).version
                if ($beacon -match '^\d+(\.\d+){3}$') { $version = $beacon; $result.versionSource = '注册表 BLBeacon'; break }
            } catch {}
        }
        if ($null -eq $version) {
            $newest = $null
            foreach ($d in @(Get-ChildItem -LiteralPath (Split-Path -Parent $result.path) -Directory -ErrorAction SilentlyContinue)) {
                if ($d.Name -match '^\d+(\.\d+){3}$' -and ($null -eq $newest -or [version]$d.Name -gt [version]$newest)) { $newest = $d.Name }
            }
            if ($null -ne $newest) { $version = $newest; $result.versionSource = '安装目录里的版本文件夹' }
        }
        if ($null -eq $version) {
            $fileVersion = [System.Diagnostics.FileVersionInfo]::GetVersionInfo($result.path).ProductVersion
            if (-not [string]::IsNullOrEmpty($fileVersion)) { $version = $fileVersion; $result.versionSource = 'chrome.exe 的文件版本' }
        }
        $result.version = $version
        return $result
    } catch {
        $result.note = 'Chrome 探测出错：' + $_.Exception.Message
        return $result
    }
}

function Get-RunEnvironment {
    # 回执里的环境指纹：操作系统、PowerShell 版本、探测到的 Chrome。只读，不启动任何程序
    param([string[]]$ExtraArgsList)
    $osVersion = [System.Environment]::OSVersion.VersionString
    try {
        $os = Get-CimInstance -ClassName Win32_OperatingSystem -ErrorAction Stop
        if ($null -ne $os) {
            $caption = (([string]$os.Caption) + ' ' + ([string]$os.CSDVersion)).Trim()
            $osVersion = ('{0}（版本 {1}）' -f $caption, $os.Version)
        }
    } catch {}
    $chrome = Get-ChromeFingerprint -ExtraArgsList $ExtraArgsList
    $chromeMajor = $null
    if ($null -ne $chrome.version) { $chromeMajor = [int]($chrome.version.Split('.')[0]) }
    if (-not $chrome.detected) {
        $chromeText = $chrome.note
    } else {
        $chromeText = 'Chrome ' + $chrome.version + '：' + $chrome.path + '（路径来自' + $chrome.source + '；版本来自' + $chrome.versionSource + '）'
    }
    return [PSCustomObject]@{
        osVersion = $osVersion
        osMajor = [System.Environment]::OSVersion.Version.Major
        osMinor = [System.Environment]::OSVersion.Version.Minor
        powerShellVersion = $PSVersionTable.PSVersion.ToString()
        powerShellEdition = [string]$PSVersionTable.PSEdition
        chromeDetected = [bool]$chrome.detected
        chromeVersion = $chrome.version
        chromeMajorVersion = $chromeMajor
        chromePath = $chrome.path
        chrome = $chromeText
    }
}

$BuiltinJdkHome = Join-Path $BuiltinToolsRoot 'jdk8'
$BuiltinMavenCmd = Join-Path $BuiltinToolsRoot 'maven\bin\mvn.cmd'
$BuiltinMavenRepo = Join-Path $BuiltinToolsRoot 'm2\repository'

$exitCode = 0
$mutex = $null
$mutexAcquired = $false
$mutexName = ''
$lockScope = 'none（-SkipLock）'
$lockCrossSession = $false
$selfStartTicks = [long]0
$ownerPath = $null
$ownsOwnerFile = $false
$mvnPid = $null
$mvnStartUtc = $null
$mvnNeedsCleanup = $false
$snapshotDir = $null
$receiptPath = $null
$runStartUtc = [DateTime]::UtcNow

try {
    $validLevels = @('L0', 'L1', 'L2', 'L3')
    if ([string]::IsNullOrWhiteSpace($Level) -or $validLevels -notcontains $Level.Trim().ToUpperInvariant()) {
        Stop-Gate "缺少或无法识别 -Level（必填，取值 L0 / L1 / L2 / L3，收到：'$Level'）。参数与默认值加 -Help 查看。未执行 Maven。"
    }
    $Level = $Level.Trim().ToUpperInvariant()

    $scriptRoot = $PSScriptRoot
    if ([string]::IsNullOrEmpty($scriptRoot)) { $scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path }
    if ([string]::IsNullOrWhiteSpace($WorkDir)) {
        $WorkDir = Split-Path -Parent (Split-Path -Parent $scriptRoot)
    }
    if (-not (Test-Path -LiteralPath $WorkDir)) {
        Stop-Gate "WorkDir 不存在：$WorkDir"
    }
    $WorkDir = (Resolve-Path -LiteralPath $WorkDir).Path
    if (-not (Test-Path -LiteralPath (Join-Path $WorkDir 'pom.xml'))) {
        Stop-Gate "WorkDir 下缺少 pom.xml：$WorkDir"
    }

    $isTargeted = ($Level -eq 'L0' -or $Level -eq 'L1' -or $Level -eq 'L3')
    $expandedTests = @(Expand-CsvList -Values $TestClasses)
    $expandedExtra = New-Object System.Collections.ArrayList
    foreach ($e in @($ExtraArgs)) {
        if ($null -eq $e -or $e.Trim().Length -eq 0) { continue }
        # -File 调用下数组只能逗号连写：每一段都以 - 开头才按逗号拆开，-Dfoo=a,b 这种值里带逗号的保持原样
        $parts = @($e -split ',')
        $splittable = ($parts.Count -gt 1 -and @($parts | Where-Object { -not $_.StartsWith('-') }).Count -eq 0)
        if ($splittable) { foreach ($p in $parts) { [void]$expandedExtra.Add($p) } } else { [void]$expandedExtra.Add($e) }
    }
    if ($isTargeted -and $Level -ne 'L1' -and $expandedTests.Count -eq 0) {
        Stop-Gate "$Level 是定向测试，要求 -TestClasses 非空（逗号分隔或数组），拒绝退化成全量测试；全量请用 -Level L2。未执行 Maven。"
    }
    if (-not $isTargeted -and $expandedTests.Count -gt 0) {
        Stop-Gate "L2 为全量回归，不接受 -TestClasses（收到：$($expandedTests -join ',')），防止用子集冒充 L2；定向请用 L0 / L1。未执行 Maven。"
    }
    if ($MinExpectedL2Classes -lt $MinExpectedL2ClassesFloor) {
        Stop-Gate "-MinExpectedL2Classes 不能低于 $MinExpectedL2ClassesFloor（收到 $MinExpectedL2Classes）。L2 新报告的类数低于这个数就判失败，不给往下调。未执行 Maven。"
    }
    if (-not $isTargeted -and $expandedExtra.Count -gt 0) {
        # L2 是全量凭证，-ExtraArgs 走白名单：不在名单上的一律不放进 Maven
        $notAllowed = @($expandedExtra | Where-Object { -not (Test-L2ExtraArgAllowed -Arg ([string]$_)) })
        if ($notAllowed.Count -gt 0) {
            Stop-Gate ('L2 是全量回归，-ExtraArgs 只放行白名单（' + (($L2ExtraArgWhitelist + $L2ExtraFlagWhitelist) -join '、') +
                '），其余一律拒绝，未执行 Maven。被拒绝的参数：' + ($notAllowed -join '、'))
        }
    }

    # 安全闸：三个来源都查——命令行参数、全部环境变量（MAVEN_OPTS / MAVEN_ARGS / JAVA_TOOL_OPTIONS 等）、项目 .mvn 配置。
    # L2 对同样的来源再查一遍 minion.nativeTests：关闭原生测试的值一律拒绝，三个原生测试类必须真跑
    $forbidden = New-Object System.Collections.ArrayList
    $nativeOff = New-Object System.Collections.ArrayList
    $gateSources = New-Object System.Collections.ArrayList
    foreach ($e in $expandedExtra) {
        [void]$gateSources.Add(@{ what = "-ExtraArgs 的 '$e'"; text = [string]$e })
    }
    foreach ($envItem in @(Get-ChildItem Env: | Sort-Object Name)) {
        [void]$gateSources.Add(@{ what = "环境变量 $($envItem.Name)"; text = [string]$envItem.Value })
    }
    # .mvn 的定位和本机 mvn.cmd 一致：它从工作目录逐级向上，用找到的第一个带 .mvn 的目录读 maven.config / jvm.config，
    # 设置了 MAVEN_BASEDIR 就以它为基准。这里取保守做法：WorkDir 到盘符根之间每个带 .mvn 的目录都扫，MAVEN_BASEDIR 下的也扫
    $mvnConfigDirs = New-Object System.Collections.ArrayList
    $walk = $WorkDir
    while (-not [string]::IsNullOrEmpty($walk)) {
        $mvnDir = Join-Path $walk '.mvn'
        if (Test-Path -LiteralPath $mvnDir -PathType Container) { [void]$mvnConfigDirs.Add($mvnDir) }
        $parent = Split-Path -Parent $walk
        if ([string]::IsNullOrEmpty($parent) -or $parent -eq $walk) { break }
        $walk = $parent
    }
    $mavenBasedirEnv = [string]$env:MAVEN_BASEDIR
    if (-not [string]::IsNullOrWhiteSpace($mavenBasedirEnv)) {
        $baseMvnDir = Join-Path $mavenBasedirEnv.Trim() '.mvn'
        if ((Test-Path -LiteralPath $baseMvnDir -PathType Container) -and @($mvnConfigDirs.ToArray()) -notcontains $baseMvnDir) {
            [void]$mvnConfigDirs.Add($baseMvnDir)
        }
    }
    foreach ($mvnDir in $mvnConfigDirs) {
        foreach ($cfg in @('maven.config', 'jvm.config')) {
            $cfgPath = Join-Path $mvnDir $cfg
            if (Test-Path -LiteralPath $cfgPath) {
                [void]$gateSources.Add(@{ what = "Maven 配置 $cfgPath"; text = [System.IO.File]::ReadAllText($cfgPath) })
            }
        }
    }
    $mavenRcScripts = New-Object System.Collections.ArrayList
    if (-not [string]::IsNullOrEmpty($env:USERPROFILE)) {
        foreach ($rc in $MavenRcScriptNames) {
            $rcPath = Join-Path $env:USERPROFILE $rc
            if (Test-Path -LiteralPath $rcPath -PathType Leaf) {
                [void]$mavenRcScripts.Add($rcPath)
                [void]$gateSources.Add(@{ what = "Maven 启动脚本 $rcPath"; text = [System.IO.File]::ReadAllText($rcPath) })
            }
        }
    }
    foreach ($src in $gateSources) {
        $hits = @(Find-ForbiddenArgs -Text $src.text)
        if ($hits.Count -gt 0) { [void]$forbidden.Add("$($src.what) 带 $($hits -join '、')") }
        if (-not $isTargeted) {
            foreach ($n in @(Find-L2NativeTestsOff -Text $src.text)) { [void]$nativeOff.Add("$($src.what) 带 $n") }
        }
    }
    if ($forbidden.Count -gt 0) {
        Stop-Gate ('安全闸拦截：跳过测试、筛选用例的参数，或该由脚本指定的测试范围参数，不得从外部带入，未执行 Maven。' +
            [Environment]::NewLine + '  - ' + ($forbidden -join ([Environment]::NewLine + '  - ')))
    }
    if ($nativeOff.Count -gt 0) {
        Stop-Gate ('L2 不允许关闭原生测试：minion.nativeTests 只能是 true，ComputerUseFlowNativeTest、ComputerUseUiaNativeTest、WindowCaptureNativeTest ' +
            '三个原生测试类必须真跑，未执行 Maven。命中的来源：' +
            [Environment]::NewLine + '  - ' + ($nativeOff -join ([Environment]::NewLine + '  - ')))
    }

    $requestedFqns = @()
    $fixedFqns = @()
    $resolvedFqns = @()
    $classOrigin = @{}
    if ($isTargeted) {
        $testSrc = Join-Path $WorkDir 'src\test\java'
        if (-not (Test-Path -LiteralPath $testSrc)) { Stop-Gate "测试源码目录不存在：$testSrc" }
        $reqList = New-Object System.Collections.ArrayList
        foreach ($t in $expandedTests) {
            $fqn = Resolve-TestClass -TestSrcRoot $testSrc -Name $t
            if (-not $reqList.Contains($fqn)) { [void]$reqList.Add($fqn) }
        }
        $requestedFqns = $reqList.ToArray()
        if ($Level -eq 'L1') {
            # 固定名单由脚本自己并入：调用方只传本批变更类，也不会漏跑核心门禁
            $fxList = New-Object System.Collections.ArrayList
            foreach ($t in $L1FixedTestClasses) {
                $fqn = Resolve-TestClass -TestSrcRoot $testSrc -Name $t
                if (-not $fxList.Contains($fqn)) { [void]$fxList.Add($fqn) }
            }
            $fixedFqns = $fxList.ToArray()
        }
        $all = New-Object System.Collections.ArrayList
        foreach ($fqn in $fixedFqns) {
            if (-not $all.Contains($fqn)) { [void]$all.Add($fqn) }
            $classOrigin[$fqn] = 'fixed'
        }
        foreach ($fqn in $requestedFqns) {
            if (-not $all.Contains($fqn)) { [void]$all.Add($fqn) }
            if ($classOrigin.ContainsKey($fqn)) { $classOrigin[$fqn] = 'fixed+requested' } else { $classOrigin[$fqn] = 'requested' }
        }
        $resolvedFqns = $all.ToArray()
        if ($Level -eq 'L1') {
            Write-GateLog "L1 执行列表：固定名单 $($fixedFqns.Count) 个 + 本批 $($requestedFqns.Count) 个，去重后 $($resolvedFqns.Count) 个：$($resolvedFqns -join ', ')"
        } else {
            Write-GateLog "已解析测试类（$($resolvedFqns.Count) 个）：$($resolvedFqns -join ', ')"
        }
    }

    $jdkSetting = Resolve-Setting -ExplicitValue $JdkHome -EnvName 'MINION_TESTGATE_JAVA_HOME' -DefaultValue $BuiltinJdkHome
    $mvnSetting = Resolve-Setting -ExplicitValue $MavenCmd -EnvName 'MINION_TESTGATE_MAVEN_CMD' -DefaultValue $BuiltinMavenCmd
    $repoSetting = Resolve-Setting -ExplicitValue $MavenRepo -EnvName 'MINION_TESTGATE_MAVEN_REPO' -DefaultValue $BuiltinMavenRepo
    $JdkHome = $jdkSetting.value
    $MavenCmd = $mvnSetting.value
    $MavenRepo = $repoSetting.value
    Write-GateLog "JAVA_HOME   （$($jdkSetting.source)）：$JdkHome"
    Write-GateLog "Maven       （$($mvnSetting.source)）：$MavenCmd"
    Write-GateLog "本地仓库    （$($repoSetting.source)）：$MavenRepo"
    if (-not (Test-Path -LiteralPath $MavenCmd)) { Stop-Gate "MavenCmd 不存在：$MavenCmd（用 -MavenCmd 或环境变量 MINION_TESTGATE_MAVEN_CMD 指到本机离线 Maven 的 mvn.cmd）" }
    if (-not (Test-Path -LiteralPath (Join-Path $JdkHome 'bin\java.exe'))) { Stop-Gate "JdkHome 无效（缺少 bin\java.exe）：$JdkHome（用 -JdkHome 或环境变量 MINION_TESTGATE_JAVA_HOME 覆盖）" }
    if (-not (Test-Path -LiteralPath $MavenRepo)) { Stop-Gate "MavenRepo 本地仓库不存在：$MavenRepo（用 -MavenRepo 或环境变量 MINION_TESTGATE_MAVEN_REPO 覆盖）" }
    if ($TimeoutMinutes -lt 0) { Stop-Gate 'TimeoutMinutes 不能为负数（0 = 用层级默认）。' }
    if ($TimeoutMinutes -eq 0) {
        switch ($Level) {
            'L0' { $TimeoutMinutes = 20 }
            'L1' { $TimeoutMinutes = 30 }
            'L2' { $TimeoutMinutes = 90 }
            'L3' { $TimeoutMinutes = 30 }
        }
    }
    if ($LockTimeoutMinutes -lt 0) { Stop-Gate 'LockTimeoutMinutes 不能为负数（0 = 拿不到锁立即拒绝，不排队）。' }

    $mvnArgs = New-Object System.Collections.ArrayList
    [void]$mvnArgs.Add('-o')
    [void]$mvnArgs.Add("-Dmaven.repo.local=$MavenRepo")
    if ($isTargeted) {
        [void]$mvnArgs.Add('-Dtest=' + ($resolvedFqns -join ','))
        [void]$mvnArgs.Add('-Dsurefire.failIfNoSpecifiedTests=true')
    }
    foreach ($e in $expandedExtra) { [void]$mvnArgs.Add([string]$e) }
    [void]$mvnArgs.Add('test')
    $mvnArgsArray = $mvnArgs.ToArray()
    $finalBadSkip = @(Find-ForbiddenArgs -Text ($mvnArgsArray -join ' ') -SkipOnly)
    if ($finalBadSkip.Count -gt 0) {
        Stop-Gate "安全闸拦截：最终 Maven 命令行含跳过测试的参数：[$($finalBadSkip -join ', ')]，未执行 Maven。"
    }

    # 命令行经 cmd.exe 转交，超过它的上限会在取锁之后才失败；提前在取锁之前拦
    $innerCmd = ((Quote-CmdToken $MavenCmd) + ' ' + ((@($mvnArgsArray | ForEach-Object { Quote-CmdToken ([string]$_) })) -join ' '))
    if ($innerCmd.Length -gt 8000) {
        Stop-Gate "Maven 命令行过长（$($innerCmd.Length) 字符，cmd.exe 上限 8191）：-TestClasses 太多，请分批运行或只挑受影响的类。未执行 Maven。"
    }

    $commit = 'unknown'
    $dirtyFiles = @()
    try {
        $gitOut = & git -C $WorkDir rev-parse HEAD 2>$null
        if ($LASTEXITCODE -eq 0 -and $gitOut) { $commit = ([string]($gitOut | Select-Object -First 1)).Trim() }
        $statusOut = @(& git -C $WorkDir status --porcelain 2>$null)
        if ($LASTEXITCODE -eq 0) { $dirtyFiles = @($statusOut | Where-Object { ([string]$_).Trim().Length -gt 0 } | ForEach-Object { [string]$_ }) }
    } catch {}

    if (-not $SkipLock) {
        # 不降级：建不了跨会话的 Global Mutex 就拒绝启动，不换一把只在本会话内有效的 Local 锁继续跑
        # MINION_TESTGATE_FAULT=mutex / ownerdir 只供自测：分别模拟「建不了全局 Mutex」和「登记目录不可写」，让脚本走真实的拒绝路径；
        # 不设置或取别的值时没有任何作用
        $gateFault = [string]$env:MINION_TESTGATE_FAULT
        $mutexName = 'Global\MinionTestGateLock'
        $mutex = $null
        try {
            if ($gateFault -eq 'mutex') { throw [System.UnauthorizedAccessException] '模拟：创建 Global Mutex 被拒（MINION_TESTGATE_FAULT=mutex，只供自测）' }
            $mutex = New-Object System.Threading.Mutex($false, $mutexName)
        } catch {
            $mutex = $null
            Stop-Gate ("机器级测试锁 $mutexName 建不了（$($_.Exception.Message)）。门禁不降级到只在本登录会话内有效的锁，那样挡不住别的会话并发跑 Maven；" +
                '请用能建全局 Mutex 的身份运行，确实不要互斥就显式加 -SkipLock 自担并发风险。未执行 Maven。') 3
        }
        $lockScope = 'Global\（机器级，跨登录会话）'
        $lockCrossSession = $true

        # 属主登记固定放在 %ProgramData%\minion-test-gate（同机各会话共用同一份）；不可写同样直接拒绝，不退回 %TEMP%
        if ([string]::IsNullOrEmpty($env:ProgramData)) {
            Stop-Gate '找不到 %ProgramData%（环境变量为空），机器锁的属主登记没有固定位置，拒绝启动。未执行 Maven。' 3
        }
        $lockDir = Join-Path $env:ProgramData 'minion-test-gate'
        try {
            if ($gateFault -eq 'ownerdir') { throw [System.UnauthorizedAccessException] '模拟：登记目录不可写（MINION_TESTGATE_FAULT=ownerdir，只供自测）' }
            if (-not (Test-Path -LiteralPath $lockDir)) { [void](New-Item -ItemType Directory -Path $lockDir -Force -ErrorAction Stop) }
            $probeFile = Join-Path $lockDir ('.probe-' + $PID)
            [System.IO.File]::WriteAllText($probeFile, 'ok')
            Remove-Item -LiteralPath $probeFile -Force -ErrorAction Stop
        } catch {
            Stop-Gate ("机器锁的属主登记目录 $lockDir 不可写（$($_.Exception.Message)）。登记必须放在所有参与方共用的位置，不退回 %TEMP%；" +
                '请给这个目录授予当前用户的写权限。未执行 Maven。') 3
        }
        $ownerPath = Join-Path $lockDir 'owner.json'

        # 拿不到锁：默认立即拒绝；给了 -LockTimeoutMinutes 才排队
        $abandoned = $false
        $lockDeadline = [DateTime]::UtcNow.AddMinutes($LockTimeoutMinutes)
        $lastWaitLogUtc = [DateTime]::UtcNow
        while ($true) {
            $remainingMs = [int][Math]::Floor([Math]::Min(($lockDeadline - [DateTime]::UtcNow).TotalMilliseconds, 2000))
            $waitMs = [Math]::Max(0, $remainingMs)
            try {
                $mutexAcquired = $mutex.WaitOne($waitMs)
            } catch [System.Threading.AbandonedMutexException] {
                $mutexAcquired = $true
                $abandoned = $true
            }
            if ($mutexAcquired -or $remainingMs -le 0) { break }
            $nowUtc = [DateTime]::UtcNow
            if (($nowUtc - $lastWaitLogUtc).TotalSeconds -ge 30) {
                $holder = Read-OwnerRecord -Path $ownerPath
                $holderDesc = if ($null -ne $holder) { "属主 PID=$($holder.pid) Level=$($holder.level) commit=$($holder.commit)" } else { '没有读到属主登记' }
                Write-GateLog ("等锁中：已等 {0:N0} 秒，上限 {1} 分钟；{2}" -f ($nowUtc - $runStartUtc).TotalSeconds, $LockTimeoutMinutes, $holderDesc)
                $lastWaitLogUtc = $nowUtc
            }
        }
        if (-not $mutexAcquired) {
            $holder = Read-OwnerRecord -Path $ownerPath
            $holderDesc = if ($null -ne $holder) {
                "属主 PID=$($holder.pid) Level=$($holder.level) commit=$($holder.commit) 开始=$($holder.startTimeUtc) 工作目录=$($holder.workDir)"
            } else {
                '没有读到属主登记（可能是别的会话在跑，或对方用了 -SkipLock）'
            }
            $how = if ($LockTimeoutMinutes -gt 0) { "已排队等锁 $LockTimeoutMinutes 分钟仍没拿到" } else { '默认不排队，拿不到锁就拒绝；要排队等锁请加 -LockTimeoutMinutes <分钟>' }
            Stop-Gate "机器级测试锁 $mutexName 正被占用，本次不执行（$how）。$holderDesc" 3
        }

        # 已持锁。上一个持锁进程留下的登记在这里才处理：正常释放的不用清理，异常退出的清掉它遗留的测试进程
        $prevOwner = Read-OwnerRecord -Path $ownerPath
        if ($null -ne $prevOwner -and [string]$prevOwner.pid -ne [string]$PID) {
            $reason = if ($abandoned) { '拿到的是被废弃的 Mutex，上一个持锁进程异常退出' } else { '拿到 Mutex 后发现上一个持锁进程留下的登记' }
            Clear-StaleOwner -StaleOwner $prevOwner -TakeoverReason $reason
        }
        $selfStartUtc = (Get-Process -Id $PID).StartTime.ToUniversalTime()
        $selfStartTicks = $selfStartUtc.Ticks
        $ownerRecord = [PSCustomObject]@{
            pid = $PID
            processStartTimeUtcTicks = [string]$selfStartUtc.Ticks
            processStartTimeUtc = $selfStartUtc.ToString('o')
            commit = $commit
            level = $Level
            startTimeUtc = [DateTime]::UtcNow.ToString('o')
            workDir = $WorkDir
            mutexName = $mutexName
            mavenPid = $null
            mavenStartTimeUtcTicks = $null
        }
        # 登记写不进去同样不降级：没有登记，异常退出后的遗留进程就没人能按归属清理
        try {
            Write-OwnerRecord -Path $ownerPath -Record $ownerRecord
            $ownsOwnerFile = $true
        } catch {
            Stop-Gate ("机器锁的属主登记写不进 $ownerPath（$($_.Exception.Message)），拒绝启动。未执行 Maven。") 3
        }
        Write-GateLog "已持有机器级锁 $mutexName（PID=$PID，commit=$commit）。"
    } else {
        Write-GateLog '警告：指定了 -SkipLock，本次跳过机器级互斥锁（仅限调试）。'
    }

    $utcStamp = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss-fff')
    $snapshotDir = Join-Path $WorkDir ("target\test-gate-receipts\{0}-{1}" -f $utcStamp, $Level)
    [void](New-Item -ItemType Directory -Path $snapshotDir -Force)
    $receiptPath = Join-Path $snapshotDir 'receipt.json'

    # 运行前快照：紧贴 Maven 启动之前拍（已持锁），只记时间戳和长度，不删旧报告；运行后逐类对比
    $beforeXml = @{}
    $surefireDir = Join-Path $WorkDir 'target\surefire-reports'
    if ($isTargeted) {
        foreach ($fqn in $resolvedFqns) {
            $xmlPath = Join-Path $surefireDir "TEST-$fqn.xml"
            $oldTime = $null
            $oldTests = $null
            if (Test-Path -LiteralPath $xmlPath) {
                $oldTime = (Get-Item -LiteralPath $xmlPath).LastWriteTimeUtc
                try { $oldTests = (Read-SurefireXml -XmlPath $xmlPath).tests } catch { $oldTests = $null }
            }
            $beforeXml[$fqn] = @{ path = $xmlPath; lastWrite = $oldTime; previousTests = $oldTests }
        }
    }

    Write-GateLog ("开始时间        : {0}（本机时间；候选 commit={1}）" -f $runStartUtc.ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss'), $commit)
    if ($dirtyFiles.Count -gt 0) { Write-GateLog "注意：工作区有 $($dirtyFiles.Count) 项未提交或未跟踪的改动，回执不代表干净的候选提交。" }
    Write-GateLog "启动 Maven（Level=$Level，TimeoutMinutes=$TimeoutMinutes，增量编译不 clean）：$MavenCmd $($mvnArgsArray -join ' ')"

    $tokens = New-Object System.Collections.ArrayList
    [void]$tokens.Add((Quote-CmdToken $MavenCmd))
    foreach ($a in $mvnArgsArray) { [void]$tokens.Add((Quote-CmdToken ([string]$a))) }
    $innerCmd = $tokens -join ' '
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = Join-Path $env:SystemRoot 'System32\cmd.exe'
    $psi.Arguments = '/d /s /c "' + $innerCmd + '"'
    $psi.WorkingDirectory = $WorkDir
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $mvnEncoding = Get-MavenOutputEncoding
    $psi.StandardOutputEncoding = $mvnEncoding
    $psi.StandardErrorEncoding = $mvnEncoding
    $psi.EnvironmentVariables['JAVA_HOME'] = $JdkHome
    $psi.EnvironmentVariables['PATH'] = (Join-Path $JdkHome 'bin') + ';' + $psi.EnvironmentVariables['PATH']

    $mvnExitCode = -1
    $mvnEndUtc = $null
    $timedOut = $false
    $outBuilder = New-Object System.Text.StringBuilder
    $errBuilder = New-Object System.Text.StringBuilder
    $lastRunningClass = ''
    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    try {
        if (-not $proc.Start()) { throw '无法启动 Maven 进程（Process.Start 返回 false）' }
        $mvnPid = $proc.Id
        $mvnStartUtc = [DateTime]::UtcNow
        $mvnNeedsCleanup = $true
        $mvnProcessStartUtc = $proc.StartTime.ToUniversalTime()
        if ($ownsOwnerFile) {
            $ownerRecord.mavenPid = $mvnPid
            $ownerRecord.mavenStartTimeUtcTicks = [string]$mvnProcessStartUtc.Ticks
            try { Write-OwnerRecord -Path $ownerPath -Record $ownerRecord } catch {}
        }
        # 边读边收：输出全部留到 maven-stdout.log / maven-stderr.log，控制台只每 60 秒报一次进度
        $outTask = $proc.StandardOutput.ReadLineAsync()
        $errTask = $proc.StandardError.ReadLineAsync()
        $outEof = $false
        $errEof = $false
        $runDeadlineUtc = $mvnStartUtc.AddMinutes($TimeoutMinutes)
        $drainDeadlineUtc = [datetime]::MaxValue
        $lastBeatUtc = [DateTime]::UtcNow
        while ($true) {
            while (-not $outEof -and $outTask.IsCompleted) {
                try { $line = $outTask.Result } catch { $outEof = $true; break }
                if ($null -eq $line) { $outEof = $true; break }
                [void]$outBuilder.Append($line).Append("`n")
                if ($line -match 'Running (\S+)\s*$') { $lastRunningClass = $Matches[1] }
                $outTask = $proc.StandardOutput.ReadLineAsync()
            }
            while (-not $errEof -and $errTask.IsCompleted) {
                try { $line = $errTask.Result } catch { $errEof = $true; break }
                if ($null -eq $line) { $errEof = $true; break }
                [void]$errBuilder.Append($line).Append("`n")
                $errTask = $proc.StandardError.ReadLineAsync()
            }
            $nowUtc = [DateTime]::UtcNow
            if ($proc.HasExited) {
                if ($outEof -and $errEof) { break }
                if ($drainDeadlineUtc -eq [datetime]::MaxValue) {
                    $drainDeadlineUtc = $nowUtc.AddSeconds(10)
                } elseif ($nowUtc -gt $drainDeadlineUtc) {
                    Write-GateLog 'Maven 已退出，但输出管道 10 秒内没有关闭（可能有遗留子进程占着句柄），不再等它。'
                    break
                }
            } else {
                if ($nowUtc -gt $runDeadlineUtc) { $timedOut = $true; break }
                if (($nowUtc - $lastBeatUtc).TotalSeconds -ge 60) {
                    Write-GateLog ("运行中：已用 {0:N1} 分钟，最近在跑：{1}" -f ($nowUtc - $mvnStartUtc).TotalMinutes, $lastRunningClass)
                    $lastBeatUtc = $nowUtc
                }
            }
            Start-Sleep -Milliseconds 200
        }
        if ($timedOut) {
            $mvnEndUtc = [DateTime]::UtcNow
            Write-GateLog "Maven 超过 $TimeoutMinutes 分钟仍未结束，最近在跑：$lastRunningClass"
            Stop-OwnedProcessTree -RootPid $mvnPid -NotBeforeUtc $mvnStartUtc.AddSeconds(-5) -Reason "Maven 运行超过 $TimeoutMinutes 分钟超时" -RootStartUtc $mvnProcessStartUtc | Out-Null
            try { if (-not $proc.HasExited) { $proc.Kill() } } catch {}
            try { [void]$proc.WaitForExit(10000) } catch {}
            $mvnExitCode = 124
        } else {
            $proc.WaitForExit()
            $mvnEndUtc = [DateTime]::UtcNow
            $mvnExitCode = $proc.ExitCode
        }
        $mvnNeedsCleanup = $false
    } finally {
        try { $proc.Dispose() } catch {}
    }
    $mvnPidForReceipt = $mvnPid

    $stdOut = $outBuilder.ToString()
    $stdErr = $errBuilder.ToString()
    [System.IO.File]::WriteAllText((Join-Path $snapshotDir 'maven-stdout.log'), $stdOut, [System.Text.Encoding]::UTF8)
    [System.IO.File]::WriteAllText((Join-Path $snapshotDir 'maven-stderr.log'), $stdErr, [System.Text.Encoding]::UTF8)
    Write-GateLog ("Maven 退出码 = {0}，用时 {1:N1} 秒" -f $mvnExitCode, ($mvnEndUtc - $mvnStartUtc).TotalSeconds)
    $summaryLines = @($stdOut -split "`r?`n" | Where-Object { $_ -match 'Tests run:|BUILD |ERROR|FAIL' })
    foreach ($line in ($summaryLines | Select-Object -Last 30)) { Write-Host "  [mvn] $line" }
    if ($mvnExitCode -ne 0) {
        foreach ($line in ($stdErr -split "`r?`n" | Select-Object -Last 20)) {
            if ($line.Trim().Length -gt 0) { Write-Host "  [mvn-err] $line" }
        }
    }

    # 运行后核验。新报告 = 存在、写入时间比运行前严格推进、且不早于本轮 Maven 启动（留 5 秒时钟余量）
    $mvnStartForCheck = if ($null -ne $mvnStartUtc) { $mvnStartUtc } else { $runStartUtc }
    $freshWindowStartUtc = $mvnStartForCheck.AddSeconds(-5)
    $validationErrors = New-Object System.Collections.ArrayList
    $classRows = New-Object System.Collections.ArrayList
    $freshXmlPaths = New-Object System.Collections.ArrayList
    $failedClasses = New-Object System.Collections.ArrayList
    $skippedClasses = New-Object System.Collections.ArrayList
    $failureDetails = New-Object System.Collections.ArrayList
    $skippedCases = New-Object System.Collections.ArrayList
    $reducedTestCountWarnings = New-Object System.Collections.ArrayList
    $totalTests = 0; $totalFailures = 0; $totalErrors = 0; $totalSkipped = 0

    if ($isTargeted) {
        foreach ($fqn in $resolvedFqns) {
            $info = $beforeXml[$fqn]
            $xmlPath = $info.path
            $row = [PSCustomObject]@{
                className = $fqn
                tests = 0
                failures = 0
                errors = 0
                skipped = 0
                seconds = [double]0
                origin = $(if ($classOrigin.ContainsKey($fqn)) { $classOrigin[$fqn] } else { '' })
                previousTests = $info.previousTests
                reducedTestCount = $false
                exists = $false
                fresh = $false
                xmlPath = $xmlPath
                lastWriteTimeUtc = $null
                previousLastWriteTimeUtc = $null
                note = ''
            }
            if ($null -ne $info.lastWrite) { $row.previousLastWriteTimeUtc = $info.lastWrite.ToString('o') }
            if (-not (Test-Path -LiteralPath $xmlPath)) {
                $row.note = '缺报告'
                [void]$validationErrors.Add("$fqn：本次运行没有生成报告文件 $(Split-Path -Leaf $xmlPath)。")
            } else {
                $lw = (Get-Item -LiteralPath $xmlPath).LastWriteTimeUtc
                $row.exists = $true
                $row.lastWriteTimeUtc = $lw.ToString('o')
                $advanced = ($null -eq $info.lastWrite -or $lw -gt $info.lastWrite)
                if (-not ($advanced -and $lw -ge $freshWindowStartUtc)) {
                    $row.note = '旧报告'
                    $why = if (-not $advanced) { '写入时间没有比运行前推进' } else { '早于本轮启动' }
                    [void]$validationErrors.Add("$fqn：报告不是本次新写入（$why）。LastWriteTimeUtc=$($row.lastWriteTimeUtc)，运行前=$($row.previousLastWriteTimeUtc)，本轮 Maven 启动=$($mvnStartForCheck.ToString('o'))。")
                } else {
                    $row.fresh = $true
                    [void]$freshXmlPaths.Add($xmlPath)
                    try {
                        $st = Read-SurefireXml -XmlPath $xmlPath
                        $row.tests = $st.tests
                        $row.failures = $st.failures
                        $row.errors = $st.errors
                        $row.skipped = $st.skipped
                        $row.seconds = $st.seconds
                        $totalTests += $st.tests
                        $totalFailures += $st.failures
                        $totalErrors += $st.errors
                        $totalSkipped += $st.skipped
                        if ($st.failures -gt 0 -or $st.errors -gt 0) {
                            $row.note = '有失败'
                            [void]$failedClasses.Add($fqn)
                            foreach ($d in @($st.failureDetails)) { [void]$failureDetails.Add($d) }
                        }
                        if ($st.skipped -gt 0) {
                            [void]$skippedClasses.Add($fqn)
                            foreach ($s in @($st.skippedTests)) { [void]$skippedCases.Add($s) }
                        }
                        if ($null -ne $row.previousTests -and $st.tests -lt $row.previousTests) {
                            # 只警告不判失败：删用例会这样，用例被筛掉也会这样，由人对照改动确认
                            $row.reducedTestCount = $true
                            [void]$reducedTestCountWarnings.Add("$fqn：本次用例数 $($st.tests) 少于运行前旧报告的 $($row.previousTests)，少了 $($row.previousTests - $st.tests) 个。删了用例会这样，用例被筛掉也会这样，请对照改动确认。")
                        }
                        if ($st.tests -eq 0) {
                            $row.note = '无用例'
                            [void]$validationErrors.Add("$fqn：本次报告里没有任何用例（tests=0），不构成测试证据。")
                        } elseif (($st.tests - $st.skipped) -eq 0) {
                            $row.note = '全部跳过'
                            [void]$validationErrors.Add("$fqn：请求的 $($st.skipped) 个用例全部被跳过，没有一个实际执行，不构成验收证据。")
                        }
                    } catch {
                        $row.note = 'XML 解析失败'
                        [void]$failedClasses.Add($fqn)
                        [void]$validationErrors.Add("解析 XML 失败：$xmlPath（$($_.Exception.Message)）")
                    }
                }
            }
            [void]$classRows.Add($row)
        }
    } elseif (Test-Path -LiteralPath $surefireDir) {
        foreach ($xf in @(Get-ChildItem -LiteralPath $surefireDir -Filter 'TEST-*.xml' | Where-Object { -not $_.PSIsContainer })) {
            if ($xf.LastWriteTimeUtc -lt $freshWindowStartUtc) { continue }
            $shortName = $xf.BaseName -replace '^TEST-', ''
            try {
                $st = Read-SurefireXml -XmlPath $xf.FullName
                $totalTests += $st.tests
                $totalFailures += $st.failures
                $totalErrors += $st.errors
                $totalSkipped += $st.skipped
                [void]$freshXmlPaths.Add($xf.FullName)
                [void]$classRows.Add([PSCustomObject]@{
                    className = $shortName
                    tests = $st.tests
                    failures = $st.failures
                    errors = $st.errors
                    skipped = $st.skipped
                    seconds = $st.seconds
                })
                if ($st.failures -gt 0 -or $st.errors -gt 0) {
                    [void]$failedClasses.Add($shortName)
                    foreach ($d in @($st.failureDetails)) { [void]$failureDetails.Add($d) }
                }
                if ($st.skipped -gt 0) {
                    [void]$skippedClasses.Add($shortName)
                    foreach ($s in @($st.skippedTests)) { [void]$skippedCases.Add($s) }
                }
            } catch {
                [void]$validationErrors.Add("解析 XML 失败：$($xf.FullName)（$($_.Exception.Message)）")
            }
        }
    }
    $mavenSummary = $null
    if ($null -ne $mvnStartUtc) { $mavenSummary = Get-MavenTotals -MavenOutput $stdOut }
    if (-not $isTargeted) {
        # L2 完整性：类数下限 + Maven 总汇总与本次新报告逐项对账。只跑 1 个类过不了这两道
        if ($classRows.Count -eq 0) {
            [void]$validationErrors.Add('本次运行没有任何新写入的 TEST-*.xml：全量回归没有实际执行任何测试类，按假通过拦截。')
        } elseif ($classRows.Count -lt $MinExpectedL2Classes) {
            [void]$validationErrors.Add("L2 完整性：本次只产生了 $($classRows.Count) 份新报告，低于下限 $MinExpectedL2Classes 个测试类（最低 $MinExpectedL2ClassesFloor）。只跑了子集，不能当作全量。")
        }
        if ($null -eq $mavenSummary) {
            [void]$validationErrors.Add('L2 完整性：Maven 输出末尾没有「Tests run: N, Failures: F, Errors: E, Skipped: S」总汇总，无法与本次新报告对账（测试被整个跳过，或输出被 -q 之类压掉时会这样），按不通过处理。')
        } elseif ($mavenSummary.tests -ne $totalTests -or $mavenSummary.failures -ne $totalFailures -or $mavenSummary.errors -ne $totalErrors -or $mavenSummary.skipped -ne $totalSkipped) {
            [void]$validationErrors.Add("L2 完整性：Maven 总汇总（Tests run: $($mavenSummary.tests), Failures: $($mavenSummary.failures), Errors: $($mavenSummary.errors), Skipped: $($mavenSummary.skipped)）与本次新写 XML 的合计（tests=$totalTests, failures=$totalFailures, errors=$totalErrors, skipped=$totalSkipped）对不上，按不通过处理。")
        }
    }
    if ($mvnExitCode -eq 0 -and ($totalFailures -gt 0 -or $totalErrors -gt 0)) {
        [void]$validationErrors.Add("Maven 退出码为 0，但 XML 统计有失败 / 错误（failures=$totalFailures, errors=$totalErrors），按假通过拦截。")
    }

    # XML 快照与按类清单
    $csvPath = $null
    if ($freshXmlPaths.Count -gt 0) {
        $xmlSnapshotDir = Join-Path $snapshotDir 'surefire-reports'
        [void](New-Item -ItemType Directory -Path $xmlSnapshotDir -Force)
        foreach ($p in $freshXmlPaths) {
            try { Copy-Item -LiteralPath $p -Destination (Join-Path $xmlSnapshotDir (Split-Path -Leaf $p)) -Force } catch { Write-GateLog "警告：复制 XML 快照失败：$p" }
        }
    }
    if ($classRows.Count -gt 0) {
        $csvPath = Join-Path $snapshotDir 'class-summary.csv'
        $csvLines = New-Object System.Collections.ArrayList
        [void]$csvLines.Add('class,tests,failures,errors,skipped,seconds,origin,previousTests,reducedTestCount')
        foreach ($r in $classRows) {
            [void]$csvLines.Add((@($r.className, $r.tests, $r.failures, $r.errors, $r.skipped, $r.seconds.ToString('0.000', [System.Globalization.CultureInfo]::InvariantCulture), $r.origin, $r.previousTests, $r.reducedTestCount) -join ','))
        }
        [System.IO.File]::WriteAllLines($csvPath, [string[]]$csvLines.ToArray(), (New-Object System.Text.UTF8Encoding($false)))
    }

    $passed = ($mvnExitCode -eq 0 -and -not $timedOut -and $validationErrors.Count -eq 0 -and $totalFailures -eq 0 -and $totalErrors -eq 0)
    $endUtc = [DateTime]::UtcNow
    # 回执只是自动化凭证：不是发版验收；L3 也一样，并带上运行环境的指纹
    $runEnvironment = Get-RunEnvironment -ExtraArgsList $expandedExtra
    $receiptData = [PSCustomObject]@{
        passed = $passed
        automationOnly = $true
        acceptanceCertified = $false
        environment = $runEnvironment
        candidateCommit = $commit
        worktreeDirtyFiles = $dirtyFiles
        triggeredBy = ([System.Security.Principal.WindowsIdentity]::GetCurrent().Name)
        level = $Level
        requestedTestClasses = $expandedTests
        requestedResolvedTestClasses = $requestedFqns
        l1FixedClasses = $fixedFqns
        resolvedTestClasses = $resolvedFqns
        startTimeUtc = $runStartUtc.ToString('o')
        endTimeUtc = $endUtc.ToString('o')
        durationSeconds = [Math]::Round(($endUtc - $runStartUtc).TotalSeconds, 1)
        mvnStartTimeUtc = if ($null -ne $mvnStartUtc) { $mvnStartUtc.ToString('o') } else { $null }
        mvnEndTimeUtc = if ($null -ne $mvnEndUtc) { $mvnEndUtc.ToString('o') } else { $null }
        mavenCmd = $MavenCmd
        mavenArgs = $mvnArgsArray
        mavenCommandLine = ($MavenCmd + ' ' + ($mvnArgsArray -join ' '))
        skipTestsCheck = 'PASS：命令行、全部环境变量、.mvn 配置都不含跳过测试、筛选用例的参数（-DskipTests、-Dmaven.test.skip、-Dgroups 等）'
        mavenSummary = $mavenSummary
        minExpectedL2Classes = $(if ($isTargeted) { $null } else { $MinExpectedL2Classes })
        mavenExitCode = $mvnExitCode
        timedOut = $timedOut
        lockScope = $lockScope
        lockCrossSession = $lockCrossSession
        mavenRc = [PSCustomObject]@{ found = ($mavenRcScripts.Count -gt 0); scripts = $mavenRcScripts.ToArray() }
        mvnConfigDirs = [PSCustomObject]@{
            found = ($mvnConfigDirs.Count -gt 0)
            dirs = $mvnConfigDirs.ToArray()
            mavenBasedir = $(if ([string]::IsNullOrWhiteSpace($mavenBasedirEnv)) { $null } else { $mavenBasedirEnv })
            note = $(if ($mvnConfigDirs.Count -gt 0) {
                '按 mvn.cmd 的定位规则：WorkDir 到盘符根之间每个带 .mvn 的目录' + $(if ([string]::IsNullOrWhiteSpace($mavenBasedirEnv)) { '' } else { '，再加 MAVEN_BASEDIR 下的' })
            } else {
                '没有找到任何 .mvn 目录：WorkDir 到盘符根之间都没有' + $(if ([string]::IsNullOrWhiteSpace($mavenBasedirEnv)) { '' } else { '，MAVEN_BASEDIR 下也没有' })
            })
        }
        lock = [PSCustomObject]@{ name = $mutexName; scope = $lockScope; crossSession = $lockCrossSession; skipped = [bool]$SkipLock; ownerFile = $ownerPath; mavenPid = $mvnPidForReceipt }
        totals = [PSCustomObject]@{
            classes = $classRows.Count
            tests = $totalTests
            failures = $totalFailures
            errors = $totalErrors
            skipped = $totalSkipped
        }
        classes = $classRows.ToArray()
        classSummaryCsv = $csvPath
        failedClasses = $failedClasses.ToArray()
        failureDetails = $failureDetails.ToArray()
        skippedClasses = $skippedClasses.ToArray()
        skippedTests = $skippedCases.ToArray()
        reducedTestCountWarnings = $reducedTestCountWarnings.ToArray()
        validationErrors = $validationErrors.ToArray()
        workDir = $WorkDir
        snapshotDir = $snapshotDir
    }
    Write-Utf8Json -Path $receiptPath -Data $receiptData

    Write-GateLog '================ 分级测试门禁汇总 ================'
    Write-GateLog "层级 Level       : $Level"
    Write-GateLog "候选 commit      : $commit"
    if ($Level -eq 'L1') {
        Write-GateLog "执行列表         : 固定名单 $($fixedFqns.Count) 个 + 本批 $($requestedFqns.Count) 个，去重后 $($resolvedFqns.Count) 个"
        Write-GateLog "固定名单         : $($fixedFqns -join ', ')"
        $requestedDesc = if ($requestedFqns.Count -gt 0) { $requestedFqns -join ', ' } else { '（没有传 -TestClasses，只跑固定名单）' }
        Write-GateLog "本批传入         : $requestedDesc"
    } elseif ($isTargeted) {
        Write-GateLog "目标类           : $($resolvedFqns -join ', ')"
    } else {
        Write-GateLog "全量口径         : 新报告的测试类 $($classRows.Count) 个，下限 $MinExpectedL2Classes 个（最低 $MinExpectedL2ClassesFloor）"
    }
    $summaryDesc = if ($null -ne $mavenSummary) {
        "Tests run: $($mavenSummary.tests), Failures: $($mavenSummary.failures), Errors: $($mavenSummary.errors), Skipped: $($mavenSummary.skipped)；本次新报告合计 tests=$totalTests failures=$totalFailures errors=$totalErrors skipped=$totalSkipped"
    } else {
        '没有找到 Tests run 总汇总行'
    }
    Write-GateLog "Maven 总汇总     : $summaryDesc"
    Write-GateLog ("开始时间         : {0}（UTC {1}）" -f $runStartUtc.ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss'), $runStartUtc.ToString('HH:mm:ss'))
    Write-GateLog ("结束时间         : {0}（UTC {1}）" -f $endUtc.ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss'), $endUtc.ToString('HH:mm:ss'))
    Write-GateLog ("总耗时           : {0:N1} 秒（Maven {1:N1} 秒）" -f ($endUtc - $runStartUtc).TotalSeconds, ($mvnEndUtc - $mvnStartUtc).TotalSeconds)
    if ($dirtyFiles.Count -gt 0) { Write-GateLog "工作区           : 有 $($dirtyFiles.Count) 项未提交 / 未跟踪改动" }
    Write-GateLog '按类汇总（tests / failures / errors / skipped）：'
    $printedRows = @($classRows)
    if (-not $isTargeted) {
        $printedRows = @($classRows | Where-Object { $_.failures -gt 0 -or $_.errors -gt 0 -or $_.skipped -gt 0 })
        if ($printedRows.Count -lt $classRows.Count) { Write-GateLog "  （全量共 $($classRows.Count) 个类，下面只列有失败 / 错误 / 跳过的；完整清单见 class-summary.csv）" }
    }
    $shownCount = 0
    foreach ($r in $printedRows) {
        $shownCount++
        if ($shownCount -gt 60) { Write-GateLog "  ……其余 $($printedRows.Count - 60) 个类见 class-summary.csv"; break }
        $mark = if ($r.fresh) { '[本次新报告]' } elseif ($isTargeted) { "[不采信：$($r.note)]" } else { '' }
        if ($isTargeted -and $r.origin -eq 'fixed') { $mark += '[固定名单]' }
        if ($isTargeted -and $r.origin -eq 'fixed+requested') { $mark += '[固定名单+本批]' }
        if ($r.reducedTestCount) { $mark += '[用例数变少]' }
        Write-GateLog ("  {0}  tests={1} failures={2} errors={3} skipped={4} {5}" -f $r.className, $r.tests, $r.failures, $r.errors, $r.skipped, $mark)
    }
    Write-GateLog ("合计             : {0} 个类  tests={1} failures={2} errors={3} skipped={4}" -f $classRows.Count, $totalTests, $totalFailures, $totalErrors, $totalSkipped)
    Write-GateLog "Maven 退出码     : $mvnExitCode"
    if ($skippedClasses.Count -gt 0) { Write-GateLog "含跳过用例的类   : $($skippedClasses -join ', ')" }
    if ($skippedCases.Count -gt 0) { Write-GateLog "被跳过的用例     : $($skippedCases -join ', ')" }
    if ($failedClasses.Count -gt 0) { Write-GateLog "失败 / 异常类    : $($failedClasses -join ', ')" }
    $shownDetails = 0
    foreach ($d in $failureDetails) {
        $shownDetails++
        if ($shownDetails -gt 30) { Write-GateLog "失败明细         : ……其余 $($failureDetails.Count - 30) 条见 receipt.json 的 failureDetails"; break }
        Write-GateLog "失败明细         : $d"
    }
    foreach ($w in $reducedTestCountWarnings) { Write-GateLog "警告（用例数变少）: $w" }
    foreach ($ve in $validationErrors) { Write-GateLog "门禁校验问题     : $ve" }
    Write-GateLog "receipt.json     : $receiptPath"
    Write-GateLog "Maven 日志       : $(Join-Path $snapshotDir 'maven-stdout.log')"
    if ($null -ne $csvPath) { Write-GateLog "按类清单         : $csvPath" }
    Write-GateLog ("门禁结论         : {0}" -f $(if ($passed) { 'PASS' } else { 'FAIL' }))
    Write-GateLog "运行环境         : $($runEnvironment.osVersion)；PowerShell $($runEnvironment.powerShellVersion)（$($runEnvironment.powerShellEdition)）；$($runEnvironment.chrome)"
    $allSkipped = @($classRows | Where-Object { $_.note -eq '全部跳过' } | ForEach-Object { $_.className })
    if ($allSkipped.Count -gt 0) {
        $skippedHint = '整类跳过         : ' + ($allSkipped -join '、') + ' 请求的用例全部被跳过（JUnit Assume 放弃了全部用例），按门禁规则判 FAIL，不拿「没跑」当证据。多半是本机缺少它们依赖的环境，请到具备环境的机器上跑，或把这类只依赖环境的类从 -TestClasses 里去掉。'
        if ($Level -eq 'L3' -and -not $runEnvironment.chromeDetected) { $skippedHint += '本机没有检测到 Chrome，依赖 Chrome 的类（例如 ChromeLauncherLaunchRealTest）会因此整类跳过。' }
        Write-GateLog $skippedHint
    }
    if ($Level -eq 'L3') {
        Write-GateLog 'L3 说明          : 脚本通过只代表上面列出的 JUnit 类在本机通过，不等于 Win7 SP1 / Chrome 109 实机验收通过；交互验收清单要另行完成。'
    }

    if (-not $passed) { $exitCode = if ($mvnExitCode -ne 0) { 1 } else { 2 } }
} catch {
    $exitCode = 1
    if ($gateRejected) { $exitCode = $gateRejectCode }
    Write-GateLog "门禁执行失败（未通过，退出码 $exitCode）：$($_.Exception.Message)"
    if (-not $gateRejected -and -not [string]::IsNullOrEmpty($_.InvocationInfo.PositionMessage)) {
        Write-Host $_.InvocationInfo.PositionMessage
    }
} finally {
    # 脚本被中断（例如 Ctrl+C）时本次启动的 Maven 可能还在跑：先结束它再放锁，否则锁一放就会有人并发起第二个
    if ($mvnNeedsCleanup -and $null -ne $mvnPid) {
        try {
            Stop-OwnedProcessTree -RootPid $mvnPid -NotBeforeUtc $mvnStartUtc.AddSeconds(-5) -Reason '脚本中断，清理本次启动的 Maven 进程树' -RootStartUtc $mvnProcessStartUtc | Out-Null
        } catch {}
    }
    # 先放锁、后删登记：删到一半被强杀也不会丢掉登记，下一任凭它清理遗留进程；
    # 新持锁者看到上一任还活着但已不持锁，不会去清理。删之前独占打开核对仍是本进程的登记
    if ($mutexAcquired -and $null -ne $mutex) {
        try { $mutex.ReleaseMutex(); Write-GateLog '已释放机器级 Mutex。' } catch {}
    }
    if ($null -ne $mutex) {
        try { $mutex.Dispose() } catch {}
        $mutex = $null
    }
    if ($ownsOwnerFile -and $null -ne $ownerPath) {
        try {
            if (Remove-OwnOwnerRecord -Path $ownerPath) { Write-GateLog "已清理本次 owner.json：$ownerPath" }
        } catch {}
    }
}

exit $exitCode

