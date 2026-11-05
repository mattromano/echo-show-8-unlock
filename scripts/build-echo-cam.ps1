# Builds app/echo-cam (password-protected camera server) without Gradle, like build-kitchen-home.ps1.
# Usage: scripts\build-echo-cam.ps1 [-Install -Device 192.168.4.24:5555]
# Then:  adb -s <device> shell am startservice -n com.echocam/.CamService   (stop: am stopservice ...)
param([switch]$Install, [string]$Device)
$ErrorActionPreference = 'Stop'

$root  = Split-Path -Parent $PSScriptRoot
$app   = Join-Path $root 'app\echo-cam'
$tools = Join-Path $root 'tools'
$sdk   = Join-Path $tools 'android-sdk'
$bt    = Join-Path $sdk 'build-tools\34.0.0'
$jar   = Join-Path $sdk 'platforms\android-34\android.jar'
$env:JAVA_HOME = (Get-ChildItem (Join-Path $tools 'jdk') -Directory | Select-Object -First 1).FullName
$java  = Join-Path $env:JAVA_HOME 'bin'
$out   = Join-Path $root 'build\echo-cam'
$ks    = Join-Path $root 'keystore\kitchen-home.jks'   # same key as Kitchen Home (created by its build script)

function Run($exe, [string[]]$argv) {
    & $exe @argv
    if ($LASTEXITCODE -ne 0) { throw "$([IO.Path]::GetFileName($exe)) failed ($LASTEXITCODE)" }
}

Remove-Item $out -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$out\classes", "$out\dex" | Out-Null

Run "$bt\aapt2.exe" @('link', '-o', "$out\unsigned.apk", '-I', $jar, '--manifest', "$app\AndroidManifest.xml")

$srcs = @(Get-ChildItem "$app\src" -Recurse -Filter *.java | ForEach-Object FullName)
Run "$java\javac.exe" (@('-source', '8', '-target', '8', '-bootclasspath', $jar, '-Xlint:-options', '-encoding', 'UTF-8', '-d', "$out\classes") + $srcs)
$classes = @(Get-ChildItem "$out\classes" -Recurse -Filter *.class | ForEach-Object FullName)
Run "$bt\d8.bat" (@('--release', '--min-api', '25', '--lib', $jar, '--output', "$out\dex") + $classes)

Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::Open("$out\unsigned.apk", 'Update')
[IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$out\dex\classes.dex", 'classes.dex') | Out-Null
$zip.Dispose()

Run "$bt\zipalign.exe" @('-f', '-p', '4', "$out\unsigned.apk", "$out\aligned.apk")
if (-not (Test-Path $ks)) { throw "Missing $ks; run scripts\build-kitchen-home.ps1 once to create the signing key." }
Run "$bt\apksigner.bat" @('sign', '--ks', $ks, '--ks-pass', 'pass:kitchenhome', '--out', "$out\echo-cam.apk", "$out\aligned.apk")
Write-Host "Built $out\echo-cam.apk ($((Get-Item "$out\echo-cam.apk").Length) bytes)"

if ($Install) {
    $adb = Join-Path $tools 'platform-tools\adb.exe'
    $sel = if ($Device) { @('-s', $Device) } else { @() }
    Run $adb ($sel + @('install', '-r', "$out\echo-cam.apk"))
    Run $adb ($sel + @('shell', 'pm', 'grant', 'com.echocam', 'android.permission.CAMERA'))
    Run $adb ($sel + @('shell', 'cmd', 'package', 'compile', '-m', 'speed', '-f', 'com.echocam'))
}
