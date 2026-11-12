@echo off
setlocal EnableExtensions
chcp 65001 >nul

set "ROOT=%~dp0"
pushd "%ROOT%" >nul 2>nul
if errorlevel 1 (
  echo [ERROR] Cannot enter script directory: %ROOT%
  set "RC=1"
  goto :done
)

set "PS=powershell.exe"
where powershell.exe >nul 2>nul
if errorlevel 1 (
  if exist "%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" (
    set "PS=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
  ) else (
    echo [ERROR] Windows PowerShell not found. Run build.ps1 with PowerShell instead.
    set "RC=1"
    goto :done
  )
)

echo.
echo ============================================================
echo  DBMerge build
echo  Arguments are passed to build.ps1, for example:
echo    build.bat                 full build with unit tests
echo    build.bat -SkipTests      skip unit tests
echo    build.bat -Online         force online Maven build
echo    build.bat -RebuildJre     rebuild dist\jre
echo    build.bat -JavaHome D:\dev\jdk-17   JDK root, ...\bin or ...\bin\java.exe (saved to build.conf)
echo    build.bat -MavenHome D:\apache-maven   use a specific Maven
echo    build.bat -Reconfigure   ignore build.conf and detect again
echo ============================================================
echo.

"%PS%" -NoProfile -ExecutionPolicy Bypass -File "%ROOT%build.ps1" %*
set "RC=%ERRORLEVEL%"
popd

if not "%RC%"=="0" (
  echo.
  echo [FAILED] Build failed, exit code %RC%. See the log above.
  goto :pause_exit
)
echo.
echo [OK] Build finished. Output is in the dist directory.
echo      Start with: dist\run.bat

:pause_exit
if /i "%DBMERGE_NO_PAUSE%"=="1" goto :done
echo.
pause
:done
exit /b %RC%
