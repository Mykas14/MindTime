param(
    [string]$AndroidSdk = "$env:LOCALAPPDATA\Android\Sdk",
    [string]$Studio = 'D:\Android Studio',
    [string]$BuildToolsVersion = '36.0.0',
    [string]$Platform = 'android-37.0',
    [string]$WorkDirectory = '',
    [string]$ApkPath = ''
)
$ErrorActionPreference = 'Stop'
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
if (!$WorkDirectory) { $WorkDirectory = Join-Path $project 'build\offline' }
if (!$ApkPath) { $ApkPath = Join-Path $project 'build\MindTime-offline-debug.apk' }
$WorkDirectory = [IO.Path]::GetFullPath($WorkDirectory)
$ApkPath = [IO.Path]::GetFullPath($ApkPath)
$buildTools = Join-Path $AndroidSdk "build-tools\$BuildToolsVersion"
$androidJar = Join-Path $AndroidSdk "platforms\$Platform\android.jar"
$compiler = Join-Path $Studio 'plugins\Kotlin\kotlinc\bin\kotlinc.bat'
$kotlinStdlib = Join-Path $Studio 'plugins\Kotlin\kotlinc\lib\kotlin-stdlib.jar'
$studioD8 = Join-Path $Studio 'plugins\android\lib\r8.jar'
$javaDir = Join-Path $Studio 'jbr'

foreach ($p in @($compiler, $kotlinStdlib, $studioD8, $androidJar, "$buildTools\aapt2.exe", "$javaDir\bin\java.exe")) {
    if (!(Test-Path -LiteralPath $p)) { throw "Required local tool not found: $p" }
}
$env:JAVA_HOME = $javaDir
New-Item -ItemType Directory -Force -Path $WorkDirectory, (Split-Path -Parent $ApkPath) | Out-Null
$dexDir = Join-Path $WorkDirectory ('dex-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $dexDir | Out-Null

function Invoke-Checked([string]$Program, [string[]]$Arguments) {
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Build tool failed ($LASTEXITCODE): $Program" }
}

[xml]$manifest = Get-Content -Raw -LiteralPath (Join-Path $project 'app\src\main\AndroidManifest.xml')
$manifest.manifest.SetAttribute('package', 'org.mindtime.app')
$offlineManifest = Join-Path $WorkDirectory 'AndroidManifest.xml'
$manifest.Save($offlineManifest)

$resources = Join-Path $WorkDirectory 'resources.zip'
$unsigned = Join-Path $WorkDirectory 'unsigned.apk'
$aligned = Join-Path $WorkDirectory 'aligned.apk'
$classes = Join-Path $WorkDirectory 'classes.jar'

Invoke-Checked "$buildTools\aapt2.exe" @('compile', '--dir', (Join-Path $project 'app\src\main\res'), '-o', $resources)
Invoke-Checked "$buildTools\aapt2.exe" @('link', '-o', $unsigned, '--manifest', $offlineManifest,
    '-I', $androidJar, '--min-sdk-version', '29', '--target-sdk-version', '35',
    '--version-code', '1', '--version-name', '1.0.0-offline', $resources)

$sources = @(Get-ChildItem -LiteralPath (Join-Path $project 'app\src\main\kotlin') -Recurse -Filter '*.kt' | ForEach-Object FullName)
Invoke-Checked $compiler ($sources + @('-classpath', $androidJar, '-jvm-target', '17', '-no-reflect', '-d', $classes))
Invoke-Checked "$javaDir\bin\java.exe" @('-cp', $studioD8, 'com.android.tools.r8.D8', '--lib', $androidJar,
    '--min-api', '29', '--output', $dexDir, $classes, $kotlinStdlib)

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [IO.Compression.ZipFile]::Open($unsigned, [IO.Compression.ZipArchiveMode]::Update)
try {
    Get-ChildItem -LiteralPath $dexDir -Filter '*.dex' | ForEach-Object {
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $_.FullName, $_.Name) | Out-Null
    }
} finally { $archive.Dispose() }

Invoke-Checked "$buildTools\zipalign.exe" @('-f', '-p', '4', $unsigned, $aligned)
$keystore = Join-Path $WorkDirectory 'debug.keystore'
if (!(Test-Path -LiteralPath $keystore)) {
    Invoke-Checked "$javaDir\bin\keytool.exe" @('-genkeypair', '-keystore', $keystore,
        '-storepass', 'android', '-keypass', 'android', '-alias', 'androiddebugkey',
        '-dname', 'CN=MindTime Debug,O=MindTime,C=PH', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000')
}
Invoke-Checked "$buildTools\apksigner.bat" @('sign', '--ks', $keystore, '--ks-key-alias', 'androiddebugkey',
    '--ks-pass', 'pass:android', '--key-pass', 'pass:android', '--out', $ApkPath, $aligned)
Invoke-Checked "$buildTools\apksigner.bat" @('verify', '--verbose', $ApkPath)
Invoke-Checked "$buildTools\aapt.exe" @('dump', 'badging', $ApkPath)
Get-FileHash -LiteralPath $ApkPath -Algorithm SHA256
Write-Output "Built offline native-UI APK: $ApkPath"
