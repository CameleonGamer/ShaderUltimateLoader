@echo off
setlocal EnableExtensions
title USOE - Minecraft 1.21.4 Client

set "SCRIPT_DIR=%~dp0"
cd /d "%SCRIPT_DIR%"

REM Use JDK 21 (required for Gradle 8.12.1 + Minecraft 1.21.4)
set "JDK21=C:\Program Files\Eclipse Adoptium\jdk-21.0.11.10-hotspot"
if exist "%JDK21%\bin\java.exe" (
    set "JAVA_HOME=%JDK21%"
    set "PATH=%JAVA_HOME%\bin;%PATH%"
) else (
    echo [USOE] WARN: JDK 21 introuvable dans "%JDK21%". Utilisation du JAVA_HOME systeme...
)

echo [USOE] Lancement du client Minecraft 1.21.4 (Iris + Sodium + USOE)...
echo [USOE] Commandes en jeu :
echo   /usoe status
echo   /usoe shadow mode perf  ^&  /usoe shadow on  ^&  /usoe shadow stats
echo   /usoe cache on  ^&  /usoe cache stats
echo   /usoe profile  ^|  /usoe verify
echo.

call "%SCRIPT_DIR%gradlew.bat" :minecraft-mod:versions:1.21.4:runClient --no-daemon
set "EXIT_CODE=%ERRORLEVEL%"

echo.
if not "%EXIT_CODE%"=="0" (
    echo [USOE] Le client s'est arrete avec le code %EXIT_CODE%.
    pause
)
endlocal & exit /b %EXIT_CODE%
