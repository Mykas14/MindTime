param(
    [int]$Port = 8080,
    [string]$StateFile = '',
    [string]$TlsKeystore = '',
    [string]$TlsPassword = '',
    [string]$Studio = 'D:\Android Studio'
)
$ErrorActionPreference = 'Stop'
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$buildDir = Join-Path $project 'build\server'
New-Item -ItemType Directory -Force -Path $buildDir | Out-Null
if (!$StateFile) { $StateFile = Join-Path $buildDir 'server-state.json' }
$env:JAVA_HOME = Join-Path $Studio 'jbr'
$jar = Join-Path $buildDir 'mindtime-server.jar'
$coreSources = Get-ChildItem -LiteralPath (Join-Path $project 'app\src\main\kotlin\org\mindtime\app\core') -Filter '*.kt' | ForEach-Object FullName
$serverSource = Join-Path $project 'server\MindTimeServer.kt'

& (Join-Path $Studio 'plugins\Kotlin\kotlinc\bin\kotlinc.bat') ($coreSources + @($serverSource, '-jvm-target', '17', '-include-runtime', '-d', $jar))
if ($LASTEXITCODE -ne 0) { throw 'Server compilation failed.' }

$runArgs = @('-jar', $jar, '--port', "$Port", '--state', $StateFile)
if ($TlsKeystore -and $TlsPassword) {
    $runArgs += @('--tls-keystore', $TlsKeystore, '--tls-password', $TlsPassword)
}
& (Join-Path $Studio 'jbr\bin\java.exe') @runArgs
