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
    [switch]$Online
)

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$dist = Join-Path $root 'dist'
$jdk = ''

function Test-JdkDir([string]$dir) {
    if (-not $dir) { return $false }
    $java = Join-Path $dir 'bin\java.exe'
    $javac = Join-Path $dir 'bin\javac.exe'
    if (-not (Test-Path $java) -or -not (Test-Path $javac)) { return $false }
    $oldPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $verLine = (& $java -version 2>&1 | Select-Object -First 1 | Out-String)
    }
    finally {
        $ErrorActionPreference = $oldPref
    }
    if ($verLine -match 'version "(\d+)') { return ([int]$Matches[1] -ge 17) }
    return $false
}

$jdkCandidates = New-Object System.Collections.Generic.List[string]
if ($env:DBMERGE_JAVA) {
    $cand = Split-Path -Parent $env:DBMERGE_JAVA
    if ((Split-Path -Leaf $cand) -ieq 'bin') { $cand = Split-Path -Parent $cand }
    $jdkCandidates.Add($cand)
}
if ($env:JAVA_HOME) { $jdkCandidates.Add($env:JAVA_HOME) }
foreach ($drive in @('C:', 'D:', 'E:', 'F:', 'G:')) {
    $envJava = "$drive\env\java"
    if (Test-Path $envJava) {
        Get-ChildItem $envJava -Directory -ErrorAction SilentlyContinue | ForEach-Object { $jdkCandidates.Add($_.FullName) }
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
        if ($_.PSIsContainer) { $jdkCandidates.Add($_.FullName) }
    }
}
$pathJava = Get-Command java -ErrorAction SilentlyContinue
if ($pathJava) {
    $pathJavaPath = $pathJava.Path
    if (-not $pathJavaPath) { $pathJavaPath = $pathJava.Source }
    if ($pathJavaPath) {
        $cand = Split-Path -Parent $pathJavaPath
        if ((Split-Path -Leaf $cand) -ieq 'bin') { $cand = Split-Path -Parent $cand }
        $jdkCandidates.Add($cand)
    }
}
foreach ($cand in $jdkCandidates) {
    if (Test-JdkDir $cand) { $jdk = $cand; break }
}
if (-not $jdk) {
    throw "找不到 Java 17+（JDK，需要包含 javac）。请安装 JDK 17，或设置 JAVA_HOME / DBMERGE_JAVA 指向 JDK 目录后重试。"
}

$env:JAVA_HOME = $jdk
$env:Path = (Join-Path $jdk 'bin') + ';' + $env:Path

function Resolve-Maven {
    $cmd = Get-Command mvn -ErrorAction SilentlyContinue
    if ($cmd) {
        $mvnPath = $cmd.Path
        if (-not $mvnPath) { $mvnPath = $cmd.Source }
        if ($mvnPath) { return $mvnPath }
    }
    $candidates = New-Object System.Collections.Generic.List[string]
    foreach ($homeVar in @($env:MAVEN_HOME, $env:M2_HOME)) {
        if ($homeVar) { $candidates.Add((Join-Path $homeVar 'bin\mvn.cmd')) }
    }
    foreach ($drive in @('C:', 'D:', 'E:', 'F:', 'G:')) {
        $mavenRoot = "$drive\env\maven"
        if (Test-Path $mavenRoot) {
            Get-ChildItem $mavenRoot -Directory -ErrorAction SilentlyContinue | ForEach-Object {
                $candidates.Add((Join-Path $_.FullName 'bin\mvn.cmd'))
            }
        }
    }
    foreach ($base in @('C:\Program Files\Apache', 'C:\apache-maven', 'C:\tools', 'C:\Program Files\Apache\maven')) {
        if (Test-Path $base) {
            Get-ChildItem $base -Directory -ErrorAction SilentlyContinue | ForEach-Object {
                $candidates.Add((Join-Path $_.FullName 'bin\mvn.cmd'))
            }
        }
    }
    foreach ($cand in $candidates) {
        if (Test-Path $cand) { return $cand }
    }
    return $null
}

$mvnExe = Resolve-Maven
if (-not $mvnExe) {
    throw "找不到 Maven（mvn）。请安装 Maven 3.8+ 并加入 PATH，或设置 MAVEN_HOME / M2_HOME 后重试。下载：https://maven.apache.org/download.cgi"
}
$mvnBin = Split-Path -Parent $mvnExe
$env:Path = $mvnBin + ';' + $env:Path

Write-Host ""
Write-Host "== DBMerge 构建 ==" -ForegroundColor Cyan
Write-Host "   JDK      : $jdk"
Write-Host "   Maven    : $mvnExe"
Write-Host "   项目目录 : $root"
Write-Host "   产出目录 : $dist"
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
#   受保护数据库（永远不允许作为写入目标），默认已包含 scc
#   protected-databases:
#     - scc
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

