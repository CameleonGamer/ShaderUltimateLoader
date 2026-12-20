@echo off
setlocal EnableExtensions
title USOE - Minecraft 1.21.4 Client

set "SCRIPT_DIR=%~dp0"
cd /d "%SCRIPT_DIR%"

REM Auto-detect JDK 21 across common Windows installs (falls back to existing JAVA_HOME / PATH)
set "FOUND_JDK="
if exist "%JAVA_HOME%\bin\java.exe" (
    set "FOUND_JDK=%JAVA_HOME%"
)
if not defined FOUND_JDK (
    for /d %%D in ("C:\Program Files\Eclipse Adoptium\jdk-21*" "C:\Program Files\Java\jdk-21*" "C:\Program Files\Microsoft\jdk-21*" "C:\Program Files\Zulu\zulu-21*") do (
        if exist "%%~fD\bin\java.exe" set "FOUND_JDK=%%~fD"
    )
)
if defined FOUND_JDK (
    set "JAVA_HOME=%FOUND_JDK%"
    set "PATH=%JAVA_HOME%\bin;%PATH%"
    echo [USOE] JAVA_HOME=%JAVA_HOME%
) else (
    echo [USOE] INFO: JDK 21 non detecte automatiquement ; utilisation du Java present dans PATH.
)

echo [USOE] Lancement du client Minecraft 1.21.4 (Iris + Sodium + USOE)...
echo [USOE] Commandes en jeu :
echo   /usoe status
echo   /usoe shadow mode perf  ^&  /usoe shadow on  ^&  /usoe shadow stats
echo   /usoe cache on  ^&  /usoe cache stats
echo   /usoe lod auto  ^|  /usoe profile  ^|  /usoe verify
echo.

call "%SCRIPT_DIR%gradlew.bat" :minecraft-mod:versions:1.21.4:runClient --no-daemon
set "EXIT_CODE=%ERRORLEVEL%"

echo.
if not "%EXIT_CODE%"=="0" (
    echo [USOE] Le client s'est arrete avec le code %EXIT_CODE%.
    pause
)
endlocal & exit /b %EXIT_CODE%
