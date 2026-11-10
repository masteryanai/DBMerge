@echo off
setlocal EnableExtensions EnableDelayedExpansion
chcp 65001 >nul 2>nul
cd /d "%~dp0"
title DBMerge - 数据库升级比对工具

rem ============================================================
rem  DBMerge 启动脚本
rem  - 优先使用本目录下的 jre\bin\java.exe（随包附带的 Java 17 运行时）
rem  - 否则自动寻找本机 Java 17+，不依赖系统默认的 java（例如 Java 11）
rem  - 也可用环境变量 DBMERGE_JAVA 指定 java.exe 的完整路径
rem  - 端口参数可直接透传，例如： run.bat --server.port=8091
rem  - 不想自动打开浏览器时先执行： set DBMERGE_NO_BROWSER=1
rem ============================================================

set "APP_JAR=dbmerge.jar"
set "APP_PORT=15050"
set "JAVA_EXE="
set "VER="
set "MAJOR="

if not exist "%APP_JAR%" (
    echo [错误] 当前目录缺少 %APP_JAR% ，请确认整个产出文件夹被完整复制。
    echo        当前目录: %CD%
    goto :fail
)

for %%A in (%*) do (
    set "ARG=%%~A"
    if /I "!ARG:~0,14!"=="--server.port=" set "APP_PORT=!ARG:~14!"
)
rem for 会按 = 拆词，这里再兜底解析一次 --server.port=xxxx
set "ALLARGS=%*"
if defined ALLARGS (
    set "AFTER_PORT=!ALLARGS:*--server.port==!"
    if not "!AFTER_PORT!"=="!ALLARGS!" (
        for /f "tokens=1" %%P in ("!AFTER_PORT!") do set "APP_PORT=%%P"
    )
)
set "APP_PORT=!APP_PORT: =!"
if "!APP_PORT:~0,1!"=="=" set "APP_PORT=!APP_PORT:~1!"
if "!APP_PORT:~0,1!"=="=" set "APP_PORT=!APP_PORT:~1!"

echo ============================================================
echo   DBMerge  -  数据库升级比对工具
echo   目录: %CD%
echo   地址: http://127.0.0.1:!APP_PORT!
echo ============================================================
echo.

rem ---------- 1) 环境变量显式指定 ----------
if defined DBMERGE_JAVA (
    if exist "%DBMERGE_JAVA%" (
        call :check_java "%DBMERGE_JAVA%"
    ) else (
        echo [提示] 环境变量 DBMERGE_JAVA 指向的文件不存在: %DBMERGE_JAVA%
    )
)

rem ---------- 2) 随包附带的精简 JRE ----------
if not defined JAVA_EXE if exist "%~dp0jre\bin\java.exe" call :check_java "%~dp0jre\bin\java.exe"

rem ---------- 3) JAVA_HOME ----------
if not defined JAVA_EXE if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" call :check_java "%JAVA_HOME%\bin\java.exe"

rem ---------- 4) 本机常见 JDK 安装目录 ----------
if not defined JAVA_EXE if exist "C:\env\java\jdk17\bin\java.exe" call :check_java "C:\env\java\jdk17\bin\java.exe"
if not defined JAVA_EXE call :scan_dir "%ProgramFiles%\Java"
if not defined JAVA_EXE call :scan_dir "%ProgramFiles%\Eclipse Adoptium"
if not defined JAVA_EXE call :scan_dir "%ProgramFiles%\Microsoft"
if not defined JAVA_EXE call :scan_dir "%LOCALAPPDATA%\Programs\Eclipse Adoptium"

rem ---------- 5) PATH 里的 java ----------
if not defined JAVA_EXE call :check_java "java"

if not defined JAVA_EXE (
    echo.
    echo [错误] 没有找到 Java 17 或更高版本。
    echo        本程序需要 Java 17+（系统默认的 Java 11 或 8 无法运行）。
    echo.
    echo        解决方法（任选其一）：
    echo          1. 把一份 Java 17+ 的运行时目录复制到本文件夹下并命名为 jre
    echo             （即 jre\bin\java.exe 存在即可，可整体复制给其他人）。
    echo          2. 安装 JDK 17 或更高版本。
    echo          3. 先设置环境变量再运行，例如：
    echo             set DBMERGE_JAVA=C:\path\to\jdk17\bin\java.exe
    echo             run.bat
    echo.
    goto :fail
)

echo [信息] Java    : !JAVA_EXE!
echo [信息] Java 版本: !VER!
echo [信息] 启动中，浏览器将自动打开（可用 DBMERGE_NO_BROWSER=1 关闭自动打开）...
echo.

if not defined DBMERGE_NO_BROWSER (
    start "" /min powershell -NoProfile -WindowStyle Hidden -Command "Start-Sleep -Seconds 5; Start-Process 'http://127.0.0.1:!APP_PORT!'"
)

"!JAVA_EXE!" -Dfile.encoding=UTF-8 -jar "%APP_JAR%" %*
set "RC=%ERRORLEVEL%"

echo.
if not "%RC%"=="0" (
    echo [错误] 程序退出，退出码: %RC%
    echo        日志与数据目录: %CD%\data
    pause
) else (
    echo 程序已停止。
)
exit /b %RC%

rem ============================ 子程序 ============================

:check_java
set "CAND=%~1"
if "%CAND%"=="" goto :eof
if /I "%CAND%"=="java" goto :detect_version
if not exist "%CAND%" goto :eof
goto :detect_version

:detect_version
set "VER="
set "MAJOR="
set "TMPV=%TEMP%\dbmerge_java_version_%RANDOM%%RANDOM%.txt"
"%CAND%" -version >"%TMPV%" 2>&1
if not exist "%TMPV%" goto :eof
for /f "tokens=3" %%V in ('type "%TMPV%" ^| findstr /i /c:"version"') do if not defined VER set "VER=%%~V"
del "%TMPV%" >nul 2>nul
if not defined VER goto :eof
for /f "tokens=1 delims=._-+ " %%M in ("!VER!") do set "MAJOR=%%M"
if not defined MAJOR goto :eof
if !MAJOR! geq 17 set "JAVA_EXE=%CAND%"
goto :eof

:scan_dir
if "%~1"=="" goto :eof
if not exist "%~1" goto :eof
for /f "delims=" %%D in ('dir /b /ad "%~1\jdk-*" 2^>nul') do (
    if not defined JAVA_EXE call :check_java "%~1\%%D\bin\java.exe"
)
for /f "delims=" %%D in ('dir /b /ad "%~1\jdk*" 2^>nul') do (
    if not defined JAVA_EXE call :check_java "%~1\%%D\bin\java.exe"
)
goto :eof

:fail
echo.
pause
exit /b 1
