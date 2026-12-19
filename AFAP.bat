@echo off
setlocal EnableExtensions DisableDelayedExpansion

if /i "%~1"=="install" goto cli_install
if /i "%~1"=="uninstall" goto cli_uninstall
if /i "%~1"=="launch" goto cli_launch
if not "%~1"=="" (
    echo Unknown command: %~1
    echo Usage: AFAP.bat [install ^| uninstall ^| launch]
    exit /b 2
)

:menu
cls
echo ================================================================
echo                              AFAP
echo ================================================================
echo.
echo  1. Install AFAP
echo     Adds AFAP to fr.vmparams / Miko_Simple.txt (with backup).
echo.
echo  2. Uninstall AFAP
echo     Removes AFAP from your launch configuration.
echo.
echo  3. Launch Starsector (optional shortcut via fr.vmparams)
echo     Normally you can just launch via fr.exe or Miko_Rouge.bat.
echo.
echo  0. Exit
echo.
choice /C 1230 /N /M "Select an action [1-3, 0]: "
if errorlevel 4 exit /b 0
if errorlevel 3 goto menu_launch
if errorlevel 2 goto menu_uninstall
if errorlevel 1 goto menu_install
goto menu

:menu_install
echo.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install.ps1"
echo.
if errorlevel 1 (echo Install failed with exit code %ERRORLEVEL%.) else (echo Done.)
pause
goto menu

:menu_uninstall
echo.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0uninstall.ps1"
echo.
if errorlevel 1 (echo Uninstall failed with exit code %ERRORLEVEL%.) else (echo Done.)
pause
goto menu

:menu_launch
call :run_game
if errorlevel 1 (
    echo.
    echo Launch exited with code %ERRORLEVEL%.
    pause
)
goto menu

:cli_install
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install.ps1"
exit /b %ERRORLEVEL%

:cli_uninstall
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0uninstall.ps1"
exit /b %ERRORLEVEL%

:cli_launch
call :run_game
exit /b %ERRORLEVEL%

:run_game
pushd "%~dp0..\..\starsector-core" || exit /b 1
if not exist fr.vmparams (
    echo AFAP direct launch requires Faster Rendering and starsector-core\fr.vmparams.
    popd
    exit /b 1
)
set "JVM="
for /d %%D in ("..\jdk-28*" "..\jdk-27*") do if not defined JVM if exist "%%~fD\bin\java.exe" set "JVM=%%~fD\bin\java.exe"
if not defined JVM if exist "..\JDK\bin\java.exe" set "JVM=..\JDK\bin\java.exe"
if not defined JVM if exist "..\jre\bin\java.exe" set "JVM=..\jre\bin\java.exe"
if not defined JVM if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JVM=%JAVA_HOME%\bin\java.exe"
if not defined JVM set "JVM=java.exe"
"%JVM%" -DlaunchDirect=true @fr.vmparams
set "RC=%ERRORLEVEL%"
if "%RC%"=="79" (
    echo AFAP restore failed. Starting once with AFAP disabled.
    "%JVM%" -DlaunchDirect=true -Dafap.enabled=false @fr.vmparams
    set "RC=%ERRORLEVEL%"
)
popd
exit /b %RC%
