$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$FrontendDir = Join-Path $Root 'frontend'
$BackendDir = Join-Path $Root 'backend'
$StaticDir = Join-Path $BackendDir 'src\main\resources\static'
$DistDir = Join-Path $Root 'dist'
$JPackageInput = Join-Path $BackendDir 'target\jpackage-input'

if (Test-Path 'D:\JAVA\JDK17') {
    $Jdk17 = 'D:\JAVA\JDK17'
} elseif ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\jpackage.exe'))) {
    $Jdk17 = $env:JAVA_HOME
} else {
    throw 'JDK 17+ is required (set $env:JAVA_HOME to a JDK 17+ installation containing bin\jpackage.exe).'
}

$MvnInPath = Get-Command mvn -ErrorAction SilentlyContinue
if ($MvnInPath) {
    $MvnCmd = $MvnInPath.Source
} elseif (Test-Path 'D:\Program Files\apache-maven-3.9.4\bin\mvn.cmd') {
    $MvnCmd = 'D:\Program Files\apache-maven-3.9.4\bin\mvn.cmd'
} else {
    throw 'Maven (mvn) not found in PATH.'
}

$env:JAVA_HOME = $Jdk17
$env:Path = "$Jdk17\bin;$env:Path"

Write-Host '=== [1/4] Building Vue 3 frontend ===' -ForegroundColor Cyan
Push-Location $FrontendDir
try {
    if (-not (Test-Path 'node_modules')) {
        & npm install
        if ($LASTEXITCODE -ne 0) { throw "npm install failed with exit code $LASTEXITCODE" }
    }
    & npm run build
    if ($LASTEXITCODE -ne 0) { throw "npm run build failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

Write-Host '=== [2/4] Copying frontend build to Spring Boot static resources ===' -ForegroundColor Cyan
if (Test-Path $StaticDir) {
    Remove-Item -LiteralPath $StaticDir -Recurse -Force
}
New-Item -ItemType Directory -Path $StaticDir -Force | Out-Null
Copy-Item -Path (Join-Path $FrontendDir 'dist\*') -Destination $StaticDir -Recurse -Force

Write-Host '=== [3/4] Running Maven tests and building fat JAR ===' -ForegroundColor Cyan
Push-Location $BackendDir
try {
    & $MvnCmd clean package -DskipTests=false
    if ($LASTEXITCODE -ne 0) { throw "Maven build failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

$JarPath = Join-Path $BackendDir 'target\mc-save-switcher.jar'
if (-not (Test-Path $JarPath)) {
    throw "Expected JAR not found at $JarPath"
}

Write-Host '=== [4/4] Packaging portable Windows app via jpackage ===' -ForegroundColor Cyan
Get-Process -Name 'MCSaveSwitcher' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Start-Sleep -Milliseconds 300
New-Item -ItemType Directory -Path $DistDir -Force | Out-Null
Copy-Item -LiteralPath $JarPath -Destination (Join-Path $DistDir 'mc-save-switcher.jar') -Force

if (Test-Path $JPackageInput) {
    Remove-Item -LiteralPath $JPackageInput -Recurse -Force
}
New-Item -ItemType Directory -Path $JPackageInput -Force | Out-Null
Copy-Item -LiteralPath $JarPath -Destination (Join-Path $JPackageInput 'mc-save-switcher.jar') -Force

$AppImageDir = Join-Path $DistDir 'MCSaveSwitcher'
if (Test-Path $AppImageDir) {
    Remove-Item -LiteralPath $AppImageDir -Recurse -Force
}

$JPackageExe = Join-Path $Jdk17 'bin\jpackage.exe'
& $JPackageExe `
    --type app-image `
    --name MCSaveSwitcher `
    --input $JPackageInput `
    --main-jar mc-save-switcher.jar `
    --dest $DistDir `
    --add-modules java.base,java.desktop,java.logging,java.management,java.naming,java.sql,java.xml,java.instrument,java.security.jgss,java.net.http,jdk.unsupported,jdk.crypto.ec `
    --java-options '-Dfile.encoding=UTF-8'

if ($LASTEXITCODE -ne 0) { throw "jpackage failed with exit code $LASTEXITCODE" }

$BatContent = @"
@echo off
chcp 65001 >nul
if exist "%~dp0MCSaveSwitcher\MCSaveSwitcher.exe" (
    start "" "%~dp0MCSaveSwitcher\MCSaveSwitcher.exe"
) else (
    start "" javaw -Dfile.encoding=UTF-8 -jar "%~dp0mc-save-switcher.jar"
)
"@
[System.IO.File]::WriteAllText((Join-Path $DistDir '启动-MC存档背包同步器.bat'), $BatContent, [System.Text.UTF8Encoding]::new($false))

Write-Host '=== Build & Packaging Complete ===' -ForegroundColor Green
Write-Host "Portable EXE: $(Join-Path $AppImageDir 'MCSaveSwitcher.exe')"
Write-Host "Standalone JAR: $(Join-Path $DistDir 'mc-save-switcher.jar')"
Write-Host "Launcher BAT: $(Join-Path $DistDir '启动-MC存档背包同步器.bat')"
