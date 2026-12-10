param(
    [string]$JdkBin,
    [string]$PrismLibs
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$build = Join-Path $root "build"
$dist = Join-Path $root "dist"

if (!$JdkBin -and $env:JAVA_HOME) {
    $javaHomeBin = Join-Path $env:JAVA_HOME 'bin'
    if ((Test-Path -LiteralPath (Join-Path $javaHomeBin 'javac.exe') -PathType Leaf) -and
        (Test-Path -LiteralPath (Join-Path $javaHomeBin 'jar.exe') -PathType Leaf)) {
        $JdkBin = $javaHomeBin
    }
}
if (!$JdkBin) {
    $compiler = Get-Command javac.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if (!$compiler) { throw 'Install JDK 21 or newer and set JAVA_HOME or pass -JdkBin.' }
    $JdkBin = Split-Path -Parent $compiler.Source
}
$javac = Join-Path $JdkBin 'javac.exe'
$jar = Join-Path $JdkBin 'jar.exe'
if (!(Test-Path -LiteralPath $javac -PathType Leaf) -or !(Test-Path -LiteralPath $jar -PathType Leaf)) {
    throw "Expected javac.exe and jar.exe in '$JdkBin'. Pass -JdkBin with the JDK bin directory."
}

if (Test-Path -LiteralPath $build) {
    $resolvedBuild = (Resolve-Path -LiteralPath $build).ProviderPath
    if ($resolvedBuild -ne $build -or (Get-Item -LiteralPath $build).LinkType) {
        throw "Unexpected build directory: $resolvedBuild"
    }
    Remove-Item -LiteralPath $resolvedBuild -Recurse -Force
}
New-Item -ItemType Directory -Force -Path "$build\agent", "$build\mod", "$build\dependencies", $dist | Out-Null

function Get-BuildDependency([string]$Repository, [string]$ArtifactPath, [string]$Sha256) {
    if ($PrismLibs) {
        $file = Join-Path $PrismLibs $ArtifactPath
        if (!(Test-Path -LiteralPath $file -PathType Leaf)) {
            throw "Required dependency is missing: $file. Omit -PrismLibs to download dependencies."
        }
    } else {
        $file = Join-Path "$build\dependencies" (Split-Path -Leaf $ArtifactPath)
        Invoke-WebRequest -UseBasicParsing -Uri "$Repository/$ArtifactPath" -OutFile $file -TimeoutSec 60
    }
    if ((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash -ne $Sha256) {
        throw "SHA-256 mismatch for $ArtifactPath"
    }
    return $file
}

# Use the same compile dependencies as the tested release.
$mavenCentral = 'https://repo.maven.apache.org/maven2'
$asmJars = @(
    Get-BuildDependency $mavenCentral 'org/ow2/asm/asm/9.9.1/asm-9.9.1.jar' '6F3828A215C920059A5EFA2FB55C233D6C54EC5CADCA99CE1B1BDD10077C7DDD'
    Get-BuildDependency $mavenCentral 'org/ow2/asm/asm-tree/9.9.1/asm-tree-9.9.1.jar' '0F3555096B720B820BBACAB0B515589BEE0200BEE099BDA14C561738AE837BA1'
    Get-BuildDependency $mavenCentral 'org/ow2/asm/asm-commons/9.9.1/asm-commons-9.9.1.jar' 'C2319E014CE7199F2B7F7D56D6BB991863168C3F4B6CD6C9F542A4937EF7EF88'
)
$fabricLoaderJar = Get-BuildDependency 'https://maven.fabricmc.net' 'net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar' 'D0C5A082E07410AAFF9DE7AB196AA6B4236002870F9BA3AD5C1260FCCE5110AD'

# 1. Build boot.jar (Java Agent)
$agentCp = $asmJars -join ";"
& $javac --release 21 -encoding UTF-8 -cp $agentCp -d "$build\agent" "$root\src\agent\BootAgent.java" "$root\src\agent\BootHooks.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$manifest = @"
Manifest-Version: 1.0
Premain-Class: bootagent.BootAgent
Can-Retransform-Classes: true
Can-Redefine-Classes: true

"@
[System.IO.File]::WriteAllText("$build\MANIFEST.MF", $manifest, [System.Text.UTF8Encoding]::new($false))
$bootJar = Join-Path $dist "boot.jar"
& $jar cfm $bootJar "$build\MANIFEST.MF" -C "$build\agent" .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 2. Build the Fabric mod bundling META-INF/boot.jar
& $javac --release 21 -encoding UTF-8 -cp $fabricLoaderJar -d "$build\mod" "$root\src\mod\cobbleverseboot\BootJarInstaller.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Copy-Item -LiteralPath "$root\src\mod\fabric.mod.json" -Destination "$build\mod\fabric.mod.json"
New-Item -ItemType Directory -Force -Path "$build\mod\META-INF" | Out-Null
Copy-Item -LiteralPath $bootJar -Destination "$build\mod\META-INF\boot.jar"

$modVersion = (Get-Content -Raw -LiteralPath "$root\src\mod\fabric.mod.json" | ConvertFrom-Json).version
$modJar = Join-Path $dist "cobbleverse-boot-optimizer-$modVersion.jar"
& $jar cf $modJar -C "$build\mod" .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "Built:"
Get-Item $bootJar, $modJar | Select-Object Name, Length
