param(
    [string]$Runtime = "win-x64"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$Dist = Join-Path $Root "dist"
New-Item -ItemType Directory -Force -Path $Dist | Out-Null

$OutDir = Join-Path $PSScriptRoot "bin\publish\$Runtime"
dotnet publish (Join-Path $PSScriptRoot "RedEye.csproj") `
    -c Release `
    -r $Runtime `
    --self-contained true `
    -p:PublishSingleFile=true `
    -p:IncludeNativeLibrariesForSelfExtract=true `
    -p:DebugType=None `
    -p:DebugSymbols=false `
    -o $OutDir

$Suffix = if ($Runtime -eq "win-arm64") { "arm64" } else { "x64" }
$Target = Join-Path $Dist "RedEye-Windows-$Suffix.exe"
Copy-Item (Join-Path $OutDir "RedEye.exe") $Target -Force
Get-Item $Target
