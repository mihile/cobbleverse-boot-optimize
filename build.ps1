param(
    [string]$JdkBin = "C:\Java\graalvm-jdk-21.0.12+7.1\bin",
    [string]$PrismLibs = "$env:APPDATA\PrismLauncher\libraries"
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$build = Join-Path $root "build"
$dist = Join-Path $root "dist"

if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force -Path "$build\agent", "$build\mod", $dist | Out-Null

$javac = Join-Path $JdkBin "javac.exe"
$jar = Join-Path $JdkBin "jar.exe"

# Find ASM + Fabric Loader jars
$asmJars = @(
    (Get-ChildItem -Recurse "$PrismLibs\org\ow2\asm\asm" -Filter "asm-*.jar" | Where-Object { $_.Name -notmatch 'sources|javadoc|tree|commons|util|analysis' } | Sort-Object FullName -Descending | Select-Object -First 1).FullName,
    (Get-ChildItem -Recurse "$PrismLibs\org\ow2\asm\asm-tree" -Filter "asm-tree-*.jar" | Sort-Object FullName -Descending | Select-Object -First 1).FullName,
    (Get-ChildItem -Recurse "$PrismLibs\org\ow2\asm\asm-commons" -Filter "asm-commons-*.jar" | Sort-Object FullName -Descending | Select-Object -First 1).FullName
)
$fabricLoaderJar = (Get-ChildItem -Recurse "$PrismLibs\net\fabricmc\fabric-loader" -Filter "fabric-loader-*.jar" | Sort-Object FullName -Descending | Select-Object -First 1).FullName

# 1. Build boot.jar (Java Agent)
$agentCp = $asmJars -join ";"
& $javac --release 21 -encoding UTF-8 -cp $agentCp -d "$build\agent" "$root\src\agent\BootAgent.java" "$root\src\agent\BootHooks.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$manifest = @"
Manifest-Version: 1.0
Premain-Class: BootAgent
Can-Retransform-Classes: true
Can-Redefine-Classes: true

"@
[System.IO.File]::WriteAllText("$build\agent\MANIFEST.MF", $manifest, [System.Text.UTF8Encoding]::new($false))
$bootJar = Join-Path $dist "boot.jar"
& $jar cfm $bootJar "$build\agent\MANIFEST.MF" -C "$build\agent" .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 2. Build cobbleverse-boot-optimizer-1.0.0.jar (Fabric Mod bundling META-INF/boot.jar)
& $javac --release 21 -encoding UTF-8 -cp $fabricLoaderJar -d "$build\mod" "$root\src\mod\cobbleverseboot\BootJarInstaller.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Copy-Item "$root\src\mod\fabric.mod.json" "$build\mod\fabric.mod.json"
New-Item -ItemType Directory -Force -Path "$build\mod\META-INF" | Out-Null
Copy-Item $bootJar "$build\mod\META-INF\boot.jar"

$modJar = Join-Path $dist "cobbleverse-boot-optimizer-1.0.0.jar"
& $jar cf $modJar -C "$build\mod" .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "Built:"
Get-Item $bootJar, $modJar | Select-Object Name, Length
