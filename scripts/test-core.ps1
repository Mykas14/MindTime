param(
    [string]$Studio = 'D:\Android Studio',
    [string]$WorkDirectory = ''
)
$ErrorActionPreference = 'Stop'
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
if (!$WorkDirectory) { $WorkDirectory = Join-Path $project 'build\tests' }
New-Item -ItemType Directory -Force -Path $WorkDirectory | Out-Null
$env:JAVA_HOME = Join-Path $Studio 'jbr'
$jar = Join-Path $WorkDirectory 'mindtime-tests.jar'
$coreSources = Get-ChildItem -LiteralPath (Join-Path $project 'app\src\main\kotlin\org\mindtime\app\core') -Filter '*.kt' | ForEach-Object FullName
$serverSource = Join-Path $project 'server\MindTimeServer.kt'
$testSource = Join-Path $project 'tests\MindTimeTests.kt'

& (Join-Path $Studio 'plugins\Kotlin\kotlinc\bin\kotlinc.bat') ($coreSources + @($serverSource, $testSource, '-jvm-target', '17', '-include-runtime', '-d', $jar))
if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed.' }
& (Join-Path $Studio 'jbr\bin\java.exe') '-cp' $jar 'MindTimeTestsKt'
if ($LASTEXITCODE -ne 0) { throw 'MindTime tests failed.' }
