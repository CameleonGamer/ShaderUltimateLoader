@echo off
setlocal EnableExtensions
title USOE - Minecraft 1.21.4 Client

set "SCRIPT_DIR=%~dp0"
cd /d "%SCRIPT_DIR%"

REM Prefer JDK 21 for Gradle 8.12.1 + Minecraft 1.21.4, even if JAVA_HOME points to JDK 25+
set "FOUND_JDK="
if exist "C:\Program Files\Eclipse Adoptium" (
    for /d %%D in ("C:\Program Files\Eclipse Adoptium\jdk-21*") do (
        if exist "%%~fD\bin\java.exe" set "FOUND_JDK=%%~fD"
    )
)
if not defined FOUND_JDK if exist "C:\Program Files\Java" (
    for /d %%D in ("C:\Program Files\Java\jdk-21*") do (
        if exist "%%~fD\bin\java.exe" set "FOUND_JDK=%%~fD"
    )
)
if not defined FOUND_JDK if exist "C:\Program Files\Microsoft" (
    for /d %%D in ("C:\Program Files\Microsoft\jdk-21*") do (
        if exist "%%~fD\bin\java.exe" set "FOUND_JDK=%%~fD"
    )
)
if not defined FOUND_JDK if exist "C:\Program Files\Zulu" (
    for /d %%D in ("C:\Program Files\Zulu\zulu-21*") do (
        if exist "%%~fD\bin\java.exe" set "FOUND_JDK=%%~fD"
    )
)
if not defined FOUND_JDK if exist "%JAVA_HOME%\bin\java.exe" (
    set "FOUND_JDK=%JAVA_HOME%"
)
if defined FOUND_JDK (
    set "JAVA_HOME=%FOUND_JDK%"
    set "PATH=%JAVA_HOME%\bin;%PATH%"
    echo [USOE] JAVA_HOME=%FOUND_JDK%
) else (
    echo [USOE] INFO: JDK 21 non detecte automatiquement ; utilisation du Java present dans PATH.
)

REM Check whether Rust cargo is installed; if not, reuse or download prebuilt usoe_ffi.dll
set "GRADLE_RUST_FLAG="
where cargo >nul 2>&1
if errorlevel 1 goto :NO_CARGO
goto :LAUNCH

:NO_CARGO
set "GRADLE_RUST_FLAG=-PskipRustBuild=true"
if exist "%SCRIPT_DIR%target\release\usoe_ffi.dll" (
    echo [USOE] cargo absent : reutilisation de target\release\usoe_ffi.dll existante.
    goto :LAUNCH
)
echo [USOE] cargo absent : telechargement de usoe_ffi.dll precompilee v0.1.0-alpha...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; $dir=Join-Path $env:SCRIPT_DIR 'target\release'; New-Item -ItemType Directory -Force -Path $dir | Out-Null; $dll=Join-Path $dir 'usoe_ffi.dll'; $sha=Join-Path $dir 'usoe_ffi.dll.sha256'; $base='https://github.com/CameleonGamer/ShaderUltimateLoader/releases/download/v0.1.0-alpha'; Invoke-WebRequest -Uri ($base + '/usoe_ffi.dll') -OutFile $dll -UseBasicParsing; Invoke-WebRequest -Uri ($base + '/usoe_ffi.dll.sha256') -OutFile $sha -UseBasicParsing; $expected=(Get-Content $sha -Raw).Trim().ToLower(); $actual=(Get-FileHash -Path $dll -Algorithm SHA256).Hash.ToLower(); if ($actual -ne $expected) { Remove-Item $dll -Force; throw 'SHA-256 mismatch' }; Write-Host ('[USOE] usoe_ffi.dll verifiee SHA-256 OK: ' + $actual.Substring(0,16) + '...')"
if errorlevel 1 (
    echo [USOE] ERREUR: echec du telechargement ou verification SHA-256 de usoe_ffi.dll.
    pause
    exit /b 1
)

:LAUNCH
echo [USOE] Lancement du client Minecraft 1.21.4 - Iris + Sodium + USOE...
echo [USOE] Commandes en jeu :
echo   /usoe status
echo   /usoe shadow mode perf  ^&  /usoe shadow on  ^&  /usoe shadow stats
echo   /usoe cache on  ^&  /usoe cache stats
echo   /usoe lod auto  ^|  /usoe profile  ^|  /usoe verify
echo.

call "%SCRIPT_DIR%gradlew.bat" :minecraft-mod:versions:1.21.4:runClient --no-daemon %GRADLE_RUST_FLAG%
set "EXIT_CODE=%ERRORLEVEL%"

echo.
if not "%EXIT_CODE%"=="0" (
    echo [USOE] Le client s'est arrete avec le code %EXIT_CODE%.
    pause
)
endlocal & exit /b %EXIT_CODE%