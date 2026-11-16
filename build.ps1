<#
.SYNOPSIS
    DBMerge 一键构建脚本：编译打包，并把可交付产物同步到 dist 目录。

.DESCRIPTION
    每次构建完成后自动完成以下动作：
      1. mvn clean package  （优先离线构建；本机缺依赖时自动联网重试，含单元测试）
      2. 复制 target\dbmerge.jar -> dist\dbmerge.jar
      3. 复制 packaging\run.bat -> dist\run.bat
      4. 复制 README.md         -> dist\README.md
      5. 生成 dist\启动说明.txt
      6. 若 dist\jre 不存在则用 jlink 生成一个精简 Java 17 运行时（约 90MB），
         使 dist 目录可以整体复制到任意 Windows 机器上直接运行。

.PARAMETER SkipTests
    跳过单元测试（构建更快，仅用于临时验证）。

.PARAMETER RebuildJre
    强制重新生成 dist\jre 精简运行时。

.PARAMETER NoJre
    不生成/不更新 dist\jre（只同步 jar 与脚本）。

.PARAMETER Online
    强制联网构建（跳过 -o 离线模式）。新机器首次构建、本地 Maven 仓库缺少依赖时使用。

.PARAMETER JavaHome
    指定 JDK 17 目录；成功使用后写入 build.conf，后续构建自动复用。

.PARAMETER MavenHome
    指定 Maven 安装目录；成功使用后写入 build.conf，后续构建自动复用。

.PARAMETER Reconfigure
    忽略 build.conf 中已保存的 JDK / Maven 路径，重新探测；必要时交互提示并覆盖配置。

.EXAMPLE
    .\build.ps1
    .\build.ps1 -SkipTests
    .\build.ps1 -RebuildJre
    .\build.ps1 -Online
#>
param(
    [switch]$SkipTests,
    [switch]$RebuildJre,
    [switch]$NoJre,
    [switch]$Online,
    [string]$JavaHome,
    [string]$MavenHome,
    [switch]$Reconfigure
)

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$dist = Join-Path $root 'dist'
$jdk = ''

$confPath = Join-Path $root 'build.conf'
$allowPrompt = -not ([string]$env:DBMERGE_NO_PROMPT -eq '1')

function Read-BuildConf {
    $result = @{}
    if (-not (Test-Path $confPath)) { return $result }
    foreach ($raw in [System.IO.File]::ReadAllLines($confPath, [System.Text.Encoding]::UTF8)) {
        $line = $raw.Trim()
        if ($line.Length -eq 0 -or $line.StartsWith('#')) { continue }
        $idx = $line.IndexOf('=')
        if ($idx -le 0) { continue }
        $key = $line.Substring(0, $idx).Trim().ToUpperInvariant()
        $value = $line.Substring($idx + 1).Trim()
        if ($value.Length -ge 2 -and $value.StartsWith('"') -and $value.EndsWith('"')) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        if ($key -and $value) { $result[$key] = $value }
    }
    return $result
}

function Save-ConfValue([string]$key, [string]$value) {
    if (-not $key -or -not $value) { return }
    $conf = Read-BuildConf
    $conf[$key.ToUpperInvariant()] = $value
    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add('# DBMerge local build configuration (machine-specific, git-ignored)')
    $lines.Add('# Edit manually or delete this file to trigger auto-detection again.')
    $lines.Add('')
    foreach ($k in ($conf.Keys | Sort-Object)) {
        $lines.Add(('{0}={1}' -f $k, $conf[$k]))
    }
    [System.IO.File]::WriteAllText($confPath, (($lines -join [Environment]::NewLine) + [Environment]::NewLine), (New-Object System.Text.UTF8Encoding($false)))
    Write-Host ('[配置] 已写入 {0}：{1}={2}' -f $confPath, $key.ToUpperInvariant(), $value) -ForegroundColor DarkGray
}

function Read-UserInput([string]$prompt) {
    if (-not $allowPrompt) { return $null }
    Write-Host $prompt -NoNewline -ForegroundColor Yellow
    try { return [Console]::ReadLine() } catch { return $null }
}

function Normalize-PathInput([string]$value) {
    if (-not $value) { return '' }
    return $value.Trim().Trim([char]34).Trim([char]39)
}

function Normalize-JdkInput([string]$value) {
    $v = Normalize-PathInput $value
    if (-not $v) { return '' }
    $v = $v.TrimEnd([char]92, [char]47)
    if (-not $v) { return '' }
    $leaf = Split-Path -Leaf $v
    if ($leaf -ieq 'java.exe' -or $leaf -ieq 'javac.exe') {
        $v = Split-Path -Parent (Split-Path -Parent $v)
    }
    elseif ($leaf -ieq 'bin') {
        $v = Split-Path -Parent $v
    }
    return $v
}

function Get-JdkCheck([string]$dir) {
    $result = @{ Ok = $false; Version = ''; Reason = '路径为空' }
    $dir = Normalize-JdkInput $dir
    if (-not $dir) { return [pscustomobject]$result }
    try {
        $java = Join-Path $dir 'bin\java.exe'
        $javac = Join-Path $dir 'bin\javac.exe'
    }
    catch {
        $result.Reason = '路径不存在或盘符无效'
        return [pscustomobject]$result
    }
    if (-not (Test-Path $java)) { $result.Reason = '缺少 bin\java.exe'; return [pscustomobject]$result }
    if (-not (Test-Path $javac)) { $result.Reason = '缺少 bin\javac.exe（这是 JRE，不是完整 JDK）'; return [pscustomobject]$result }
    $oldPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $verOut = ''
    try {
        $verOut = (& $java -version 2>&1 | Out-String)
    }
    catch {
        $result.Reason = '无法执行 bin\java.exe'
        return [pscustomobject]$result
    }
    finally {
        $ErrorActionPreference = $oldPref
    }
    # Windows PowerShell 5.1 会把 java.exe 写入 stderr 的每一行包装成 ErrorRecord，
    # 格式化文本中还会出现 "-version 2>&1" 这样的调用行；设置 _JAVA_OPTIONS 时
    # 又会多出 "Picked up ..." 行。先过滤噪声再找版本，避免误匹配到命令行里的数字。
    $isNoise = {
        param($line)
        if (-not $line) { return $false }
        if ($line -match '^Picked up ') { return $false }
        if ($line -match '^java\.exe\s*:') { return $false }
        if ($line -match '^javac\.exe\s*:') { return $false }
        if ($line -match '^\s*\+') { return $false }
        if ($line -match '^At .+:\d+ char:') { return $false }
        if ($line -match 'CategoryInfo|FullyQualifiedErrorId|RemoteException') { return $false }
        return $true
    }
    $verText = (($verOut -split "`r?`n") | Where-Object { & $isNoise $_ }) -join "`n"
    if (-not $verText) { $verText = $verOut }
    $major = $null
    foreach ($pattern in @('(?i)\bversion\s+"?(\d+)', '(?i)\b(?:java|openjdk)\s+"?(\d+)(?:[.\s]|$)')) {
        if ($verText -match $pattern) { $major = [int]$Matches[1]; break }
    }
    if ($null -eq $major) {
        $oldPref = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $javacOut = (& $javac -version 2>&1 | Out-String)
            $javacText = (($javacOut -split "`r?`n") | Where-Object { & $isNoise $_ }) -join "`n"
            if (-not $javacText) { $javacText = $javacOut }
            if ($javacText -match '(?i)\bjavac\s+"?(\d+)') { $major = [int]$Matches[1] }
        }
        catch { }
        finally {
            $ErrorActionPreference = $oldPref
        }
    }
    if ($null -ne $major) {
        $result.Version = "$major"
        if ($major -ge 17) {
            $result.Ok = $true
            $result.Reason = ''
        }
        else {
            $result.Reason = "Java 版本为 $major，低于要求的 17"
        }
    }
    else {
        $sample = (($verText -split "`r?`n") | Where-Object { $_ -and $_.Trim() } | Select-Object -First 1)
        if (-not $sample) { $sample = (($verOut -split "`r?`n") | Select-Object -First 1) }
        if ($sample) { $sample = $sample.Trim() } else { $sample = '(无输出)' }
        $result.Reason = "无法识别 Java 版本（输出首行：$sample）"
    }
    return [pscustomobject]$result
}

function Test-JdkDir([string]$dir) {
    return (Get-JdkCheck $dir).Ok
}

$buildConf = Read-BuildConf
$jdkSource = ''

function Try-SetJdk([string]$dir, [string]$source) {
    $script:lastJdkReason = ''
    $script:lastJdkVersion = ''
    $dir = Normalize-JdkInput $dir
    if (-not $dir) {
        $script:lastJdkReason = '路径为空'
        return $false
    }
    $info = Get-JdkCheck $dir
    if ($info.Ok) {
        $script:jdk = $dir
        $script:jdkSource = $source
        return $true
    }
    $script:lastJdkReason = $info.Reason
    if ($info.Version) { $script:lastJdkVersion = $info.Version }
    return $false
}

if (-not $Reconfigure -and $buildConf.ContainsKey('JAVA_HOME')) {
    $confJdk = Normalize-PathInput $buildConf['JAVA_HOME']
    if (-not (Test-JdkDir $confJdk)) {
        $confInfo = Get-JdkCheck $confJdk
        Write-Warning "build.conf 中的 JAVA_HOME 无效：$confJdk（$($confInfo.Reason)；继续自动查找）"
    }
}

$jdkCandidates = New-Object System.Collections.Generic.List[object]
if ($JavaHome) { $jdkCandidates.Add(@{ Path = $JavaHome; Source = '参数 -JavaHome' }) }
if (-not $Reconfigure -and $buildConf.ContainsKey('JAVA_HOME')) { $jdkCandidates.Add(@{ Path = $buildConf['JAVA_HOME']; Source = 'build.conf' }) }
if ($env:DBMERGE_JAVA) {
    $envJava = Split-Path -Parent $env:DBMERGE_JAVA
    if ((Split-Path -Leaf $envJava) -ieq 'bin') { $envJava = Split-Path -Parent $envJava }
    $jdkCandidates.Add(@{ Path = $envJava; Source = '环境变量 DBMERGE_JAVA' })
}
if ($env:JAVA_HOME) { $jdkCandidates.Add(@{ Path = $env:JAVA_HOME; Source = '环境变量 JAVA_HOME' }) }
foreach ($drive in @('C:', 'D:', 'E:', 'F:', 'G:')) {
    $envJava = "$drive\env\java"
    if (Test-Path $envJava) {
        Get-ChildItem $envJava -Directory -ErrorAction SilentlyContinue | ForEach-Object { $jdkCandidates.Add(@{ Path = $_.FullName; Source = '自动查找' }) }
    }
}
foreach ($pattern in @(
    'C:\Program Files\Java\jdk*',
    'C:\Program Files\Eclipse Adoptium\jdk*',
    'C:\Program Files\Microsoft\jdk*',
    'C:\Program Files\Amazon Corretto\jdk*',
    'C:\Program Files\Zulu\zulu*',
    "$env:LOCALAPPDATA\Programs\Eclipse Adoptium\jdk*",
    "$env:USERPROFILE\.jdks\*"
)) {
    Get-Item $pattern -ErrorAction SilentlyContinue | ForEach-Object {
        if ($_.PSIsContainer) { $jdkCandidates.Add(@{ Path = $_.FullName; Source = '自动查找' }) }
    }
}
$pathJava = Get-Command java -ErrorAction SilentlyContinue
if ($pathJava) {
    $pathJavaPath = $pathJava.Path
    if (-not $pathJavaPath) { $pathJavaPath = $pathJava.Source }
    if ($pathJavaPath) {
        $cand = Split-Path -Parent $pathJavaPath
        if ((Split-Path -Leaf $cand) -ieq 'bin') { $cand = Split-Path -Parent $cand }
        $jdkCandidates.Add(@{ Path = $cand; Source = 'PATH' })
    }
}
foreach ($cand in $jdkCandidates) {
    if (Try-SetJdk $cand.Path $cand.Source) { break }
}
if (-not $jdk -and $allowPrompt) {
    while (-not $jdk) {
        $typed = Read-UserInput "未找到可用的 JDK 17。请输入 JDK 17 目录（JDK 根目录、...\bin 或 ...\bin\java.exe 均可，回车跳过）: "
        if ($null -eq $typed -or $typed.Trim().Length -eq 0) { break }
        if (Try-SetJdk $typed '手动输入') { break }
        $reason = if ($script:lastJdkReason) { $script:lastJdkReason } else { '路径无效' }
        Write-Host ("无效：{0} —— {1}。需要 JDK 17+（含 bin\java.exe 和 bin\javac.exe）。" -f $typed, $reason) -ForegroundColor Red
    }
}
if (-not $jdk) {
    throw ("找不到 Java 17+（JDK，需要包含 javac）。`n  可在 {0} 中写入 JAVA_HOME=D:\path\to\jdk-17；或设置 JAVA_HOME / DBMERGE_JAVA；或执行 build.ps1 -JavaHome <目录>。" -f $confPath)
}
if ($Reconfigure -or -not $buildConf.ContainsKey('JAVA_HOME') -or $jdkSource -eq '手动输入' -or (Normalize-PathInput $buildConf['JAVA_HOME']) -ne $jdk) {
    Save-ConfValue 'JAVA_HOME' $jdk
}

$env:JAVA_HOME = $jdk
$env:Path = (Join-Path $jdk 'bin') + ';' + $env:Path

$mvnExe = ''
$mvnSource = ''

function Try-SetMaven([string]$value, [string]$source) {
    $value = Normalize-PathInput $value
    if (-not $value) { return $false }
    try {
        $leaf = Split-Path -Leaf $value
        $candidates = New-Object System.Collections.Generic.List[string]
        if ($leaf -ieq 'mvn.cmd' -or $leaf -ieq 'mvn') { $candidates.Add($value) }
        elseif ($leaf -ieq 'bin') { $candidates.Add((Join-Path $value 'mvn.cmd')) }
        else { $candidates.Add((Join-Path (Join-Path $value 'bin') 'mvn.cmd')) }
        foreach ($cand in $candidates) {
            if (Test-Path $cand) {
                $script:mvnExe = $cand
                $script:mvnSource = $source
                return $true
            }
        }
    }
    catch {
        return $false
    }
    return $false
}

if ($MavenHome) { [void](Try-SetMaven $MavenHome '参数 -MavenHome') }
if (-not $Reconfigure -and $buildConf.ContainsKey('MAVEN_HOME')) {
    if (-not (Try-SetMaven $buildConf['MAVEN_HOME'] 'build.conf')) {
        Write-Warning "build.conf 中的 MAVEN_HOME 无效：$($buildConf['MAVEN_HOME'])（继续自动查找）"
    }
}
if (-not $mvnExe) {
    foreach ($homeVar in @($env:MAVEN_HOME, $env:M2_HOME)) {
        if (Try-SetMaven $homeVar '环境变量 MAVEN_HOME/M2_HOME') { break }
    }
}
if (-not $mvnExe) {
    $cmd = Get-Command mvn -ErrorAction SilentlyContinue
    if ($cmd) {
        $mvnPath = $cmd.Path
        if (-not $mvnPath) { $mvnPath = $cmd.Source }
        if ($mvnPath) { $mvnExe = $mvnPath; $mvnSource = 'PATH' }
    }
}
if (-not $mvnExe) {
    foreach ($drive in @('C:', 'D:', 'E:', 'F:', 'G:')) {
        $mavenRoot = "$drive\env\maven"
        if (Test-Path $mavenRoot) {
            Get-ChildItem $mavenRoot -Directory -ErrorAction SilentlyContinue | ForEach-Object {
                [void](Try-SetMaven $_.FullName '自动查找')
            }
        }
    }
}
if (-not $mvnExe) {
    foreach ($base in @('C:\Program Files\Apache', 'C:\apache-maven', 'C:\tools', 'C:\Program Files\Apache\maven')) {
        if (Test-Path $base) {
            Get-ChildItem $base -Directory -ErrorAction SilentlyContinue | ForEach-Object {
                [void](Try-SetMaven $_.FullName '自动查找')
            }
        }
    }
}
if (-not $mvnExe -and $allowPrompt) {
    while (-not $mvnExe) {
        $typed = Read-UserInput "未找到 Maven。请输入 Maven 安装目录（含 bin\mvn.cmd，回车跳过）: "
        if ($null -eq $typed -or $typed.Trim().Length -eq 0) { break }
        if (Try-SetMaven $typed '手动输入') { break }
        Write-Host "无效目录：$typed（需要包含 bin\mvn.cmd）" -ForegroundColor Red
    }
}
if (-not $mvnExe) {
    throw ("找不到 Maven（3.8+）。`n  可在 {0} 中写入 MAVEN_HOME=D:\path\to\apache-maven；或设置 MAVEN_HOME / M2_HOME 并加入 PATH；或执行 build.ps1 -MavenHome <目录>。" -f $confPath)
}
$mvnBin = Split-Path -Parent $mvnExe
$env:Path = $mvnBin + ';' + $env:Path
$mvnHomeDetected = $mvnBin
if ((Split-Path -Leaf $mvnBin) -ieq 'bin') { $mvnHomeDetected = Split-Path -Parent $mvnBin }
if ($Reconfigure -or -not $buildConf.ContainsKey('MAVEN_HOME') -or $mvnSource -eq '手动输入' -or (Normalize-PathInput $buildConf['MAVEN_HOME']) -ne $mvnHomeDetected) {
    Save-ConfValue 'MAVEN_HOME' $mvnHomeDetected
}

Write-Host ""
Write-Host "== DBMerge 构建 ==" -ForegroundColor Cyan
Write-Host "   JDK      : $jdk"
Write-Host "   Maven    : $mvnExe"
Write-Host "   项目目录 : $root"
Write-Host "   产出目录 : $dist"
Write-Host "   JDK 来源 : $jdkSource"
Write-Host "   Maven来源: $mvnSource"
Write-Host "   配置文件 : $confPath"
Write-Host ""

Push-Location $root
try {
    $extraArgs = @()
    if ($SkipTests) { $extraArgs += '-DskipTests' }
    $baseArgs = @('clean', 'package') + $extraArgs
    if ($Online) {
        Write-Host "==> mvn $($baseArgs -join ' ')（联网）" -ForegroundColor Cyan
        & $mvnExe @baseArgs
        if ($LASTEXITCODE -ne 0) { throw "Maven 构建失败（退出码 $LASTEXITCODE）" }
    }
    else {
        $mvnArgs = @('-o') + $baseArgs
        Write-Host "==> mvn $($mvnArgs -join ' ')（优先离线）" -ForegroundColor Cyan
        & $mvnExe @mvnArgs
        if ($LASTEXITCODE -ne 0) {
            Write-Host "   [提示] 离线构建失败，可能是本机缺少 Maven 依赖缓存；自动改为联网重试…" -ForegroundColor Yellow
            Write-Host "==> mvn $($baseArgs -join ' ')（联网）" -ForegroundColor Cyan
            & $mvnExe @baseArgs
            if ($LASTEXITCODE -ne 0) { throw "Maven 构建失败（退出码 $LASTEXITCODE）。请检查网络、代理或 Maven 配置。" }
        }
    }
}
finally {
    Pop-Location
}

# ---------- 同步产物 ----------
Write-Host ""
Write-Host "==> 同步产物到 dist" -ForegroundColor Cyan
New-Item -ItemType Directory -Force -Path $dist | Out-Null

$jarSrc = Join-Path $root 'target\dbmerge.jar'
if (-not (Test-Path $jarSrc)) { throw "构建产物不存在: $jarSrc" }
Copy-Item $jarSrc (Join-Path $dist 'dbmerge.jar') -Force
Copy-Item (Join-Path $root 'packaging\run.bat') (Join-Path $dist 'run.bat') -Force
Copy-Item (Join-Path $root 'README.md') (Join-Path $dist 'README.md') -Force

$jarSize = [math]::Round((Get-Item (Join-Path $dist 'dbmerge.jar')).Length / 1MB, 1)
Write-Host "   dbmerge.jar  ($jarSize MB)"
Write-Host "   run.bat"
Write-Host "   README.md"

# ---------- 精简 JRE ----------
$jreDir = Join-Path $dist 'jre'
if (-not $NoJre) {
    $jlink = Join-Path $jdk 'bin\jlink.exe'
    if (-not (Test-Path $jlink)) {
        Write-Host "   [跳过] 当前 JDK 没有 jlink.exe，无法生成精简 JRE（run.bat 会自动寻找本机 Java 17+）。" -ForegroundColor Yellow
    }
    elseif ((Test-Path (Join-Path $jreDir 'bin\java.exe')) -and (-not $RebuildJre)) {
        Write-Host "   [保留] dist\jre 已存在（如需重建请加 -RebuildJre）"
    }
    else {
        Write-Host "==> 生成精简 JRE（jlink，首次约 20-40 秒）" -ForegroundColor Cyan
        if (Test-Path $jreDir) { Remove-Item $jreDir -Recurse -Force }
        $modules = 'java.se,jdk.unsupported,jdk.crypto.ec,jdk.crypto.cryptoki,jdk.zipfs'
        & $jlink --add-modules $modules --output $jreDir --strip-debug --no-header-files --no-man-pages --compress=2
        if ($LASTEXITCODE -ne 0) {
            Write-Host "   [警告] jlink 生成失败，dist\jre 不可用；run.bat 将回退为自动寻找本机 Java 17+。" -ForegroundColor Yellow
        }
        else {
            $jreSize = [math]::Round((Get-ChildItem $jreDir -Recurse -File | Measure-Object Length -Sum).Sum / 1MB, 1)
            Write-Host "   dist\jre  ($jreSize MB)"
        }
    }
}
else {
    Write-Host "   [跳过] 按参数不生成 dist\jre"
}

# ---------- 启动说明 ----------
$readmeText = @"
DBMerge 数据库升级比对工具 - 便携版启动说明
================================================

一、直接运行（最简单）
  1. 本文件夹可以整体复制到任意 Windows 机器（不需要安装 Java）。
  2. 双击 run.bat。
  3. 浏览器自动打开 http://127.0.0.1:15050 （若没自动打开，手工访问该地址）。
  4. 关闭窗口即停止运行；程序数据保存在本文件夹下的 data 目录。

二、端口被占用时
  在命令行执行：  run.bat --server.port=8091

三、本文件夹内容
  run.bat        启动脚本（自动定位 Java 17+）
  dbmerge.jar    可执行程序
  jre\           随包附带的精简 Java 17 运行时（无需另装 Java）
  README.md      完整说明（功能、安全模型、配置、API、已知限制）
  data\          首次运行后自动生成：连接配置、比对结果、脚本、审计日志

四、注意
  - 旧数据库连接在本工具内永远只读，任何写操作只发生在你指定的新库/副本库。
  - data\secret.key 与 data\secrets.json 用于加密保存数据库密码，
    复制本文件夹给别人前建议删除 data 目录（对方重新配置连接即可）。

五、需要修改端口/数据目录等配置时
  在本文件夹下新建 config\application.yml（可从 config\application.example.yml 复制），
  支持例如：
      server:
        port: 15050
      dbmerge:
        data-dir: ./data

六、把这个文件夹交给别人之前
  - 删除 data 目录，避免把本机的连接配置、加密密钥、比对结果带出去；
  - 如需连预置连接也不带，可在 config\application.yml 中加：
        dbmerge:
          seed-profiles: []
    然后删除 data\profiles.json 再启动。

七、关于 Java
  - run.bat 会按以下顺序寻找 Java 17+：
      1) 环境变量 DBMERGE_JAVA 指定的 java.exe
      2) 本文件夹自带的 jre\bin\java.exe
      3) 环境变量 JAVA_HOME
      4) 常见安装目录（C:\Program Files\Java\jdk-* 等）
      5) PATH 中的 java（会检查版本，Java 11/8 会被跳过）
  - 因此系统默认 java 是 Java 11 也不会影响运行。

生成时间: $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')
"@
Set-Content -Path (Join-Path $dist '启动说明.txt') -Value $readmeText -Encoding UTF8
Write-Host "   启动说明.txt"

# ---------- 外部配置示例 ----------
$configDir = Join-Path $dist 'config'
New-Item -ItemType Directory -Force -Path $configDir | Out-Null
$configSample = @"
# ============================================================
#  DBMerge 外部配置示例
#  需要自定义时，把本文件复制为 config\application.yml 再修改；
#  外部配置的优先级高于程序内置配置。
# ============================================================

# server:
#   port: 15050

# dbmerge:
#   数据与结果目录（相对本文件夹或绝对路径）
#   data-dir: ./data
#   受保护数据库（永远不允许作为写入目标），按实际环境填写库名；none 表示不额外保护
#   protected-databases: []
#   从别人机器复制本文件夹前，可清空预置连接（需同时删除 data\profiles.json）：
#   seed-profiles: []
"@
Set-Content -Path (Join-Path $configDir 'application.example.yml') -Value $configSample -Encoding UTF8
Write-Host "   config\application.example.yml"

# ---------- 汇总 ----------
Write-Host ""
Write-Host "== 构建完成 ==" -ForegroundColor Green
$total = [math]::Round((Get-ChildItem $dist -Recurse -File | Measure-Object Length -Sum).Sum / 1MB, 1)
Write-Host "   dist 目录总大小: $total MB"
Write-Host "   运行方式: 双击 $dist\run.bat"
Write-Host ""
Get-ChildItem $dist | Select-Object Name, @{N='Size'; E={ if ($_.PSIsContainer) { '<dir>' } else { [math]::Round($_.Length/1MB,1).ToString() + ' MB' } }} | Format-Table -AutoSize

