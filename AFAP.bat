@echo off
setlocal EnableExtensions DisableDelayedExpansion
if /i "%~1"=="install" goto install
if /i "%~1"=="uninstall" goto uninstall
if not "%~1"=="" exit /b 2
cd /d "%~dp0..\..\starsector-core" || exit /b 1
if not exist fr.vmparams (
    echo AFAP direct launch requires Faster Rendering and fr.vmparams.
    exit /b 1
)
set "JVM="
for /d %%D in ("..\jdk-28*" "..\jdk-27*") do if not defined JVM if exist "%%~fD\bin\java.exe" set "JVM=%%~fD\bin\java.exe"
if not defined JVM if exist "..\JDK\bin\java.exe" set "JVM=..\JDK\bin\java.exe"
if not defined JVM if exist "..\jre\bin\java.exe" set "JVM=..\jre\bin\java.exe"
if not defined JVM if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JVM=%JAVA_HOME%\bin\java.exe"
if not defined JVM set "JVM=java.exe"
"%JVM%" -DlaunchDirect=true @fr.vmparams
if not "%ERRORLEVEL%"=="79" exit /b %ERRORLEVEL%
echo AFAP restore failed. Starting once with AFAP disabled.
"%JVM%" -DlaunchDirect=true -Dafap.enabled=false @fr.vmparams
exit /b %ERRORLEVEL%

:install
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install.ps1"
exit /b %ERRORLEVEL%

:uninstall
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0uninstall.ps1"
exit /b %ERRORLEVEL%
