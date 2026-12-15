$root = $PSScriptRoot
$out = Join-Path $root "gui\out"

function Get-JavaHome {
    try {
        $line = & java -XshowSettings:properties -version 2>&1 |
            Where-Object { "$_" -like "*java.home*" } | Select-Object -First 1
        if ($line) {
            $value = ("$line" -split "=", 2)[1]
            if ($value) { return $value.Trim() }
        }
    } catch { }
    return ""
}

function Find-Tool([string]$name) {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += (Join-Path $env:JAVA_HOME "bin\$name.exe") }

    $jhome = Get-JavaHome
    if ($jhome) { $candidates += (Join-Path $jhome "bin\$name.exe") }

    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if ($cmd) {
        $candidates += $cmd.Source
        $candidates += (Join-Path (Split-Path $cmd.Source) "$name.exe")
    }

    $searchRoots = @()
    foreach ($base in @($env:ProgramFiles, ${env:ProgramFiles(x86)})) {
        if ($base) {
            foreach ($vendor in @("Java", "Eclipse Adoptium", "Microsoft")) {
                $searchRoots += (Join-Path $base $vendor)
            }
        }
    }
    foreach ($rootDir in $searchRoots) {
        if (Test-Path -LiteralPath $rootDir) {
            $found = Get-ChildItem -Path $rootDir -Filter "$name.exe" -Recurse -ErrorAction SilentlyContinue |
                ForEach-Object { $_.FullName }
            if ($found) { $candidates += $found }
        }
    }

    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path -LiteralPath $candidate)) { return $candidate }
    }
    return $name
}

$javac = Find-Tool "javac"
$jarTool = Find-Tool "jar"

if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force -Path $out | Out-Null

$sources = Get-ChildItem -Recurse -File (Join-Path $root "gui\src") -Filter *.java | ForEach-Object FullName
Write-Host "javac: $javac"
& $javac --release 17 -encoding UTF-8 -d $out $sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$jar = Join-Path $root "streamtube-gui.jar"
if (Test-Path $jar) { Remove-Item -Force $jar }
Write-Host "jar:   $jarTool"
& $jarTool --create --file $jar --main-class com.ytstream.launcher.LauncherApp -C $out .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "Built $jar"
Write-Host "Run: java -jar streamtube-gui.jar"
