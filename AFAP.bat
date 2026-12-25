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
echo  1. Install or repair AFAP
echo     Use this copy of AFAP. Back up and repair launch files.
echo.
echo  2. Uninstall AFAP
echo     Remove all AFAP entries from compatible launch files.
echo.
echo  3. Launch Starsector (Mikohime or Faster Rendering)
echo     Use Java 27 or 28. Modpack v6.6 users can run Miko_Rouge.bat.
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
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0launch.ps1"
exit /b %ERRORLEVEL%
