param(
    [string]$OutDir = '',
    [switch]$SelfContained
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
if ([string]::IsNullOrWhiteSpace($OutDir)) {
    $OutDir = Join-Path $root 'publish'
}
$OutDir = [IO.Path]::GetFullPath($OutDir)
if ($OutDir -eq [IO.Path]::GetFullPath($root)) {
    throw 'OutDir 不能是源码根目录'
}
if (Test-Path -LiteralPath $OutDir) {
    Remove-Item -LiteralPath $OutDir -Recurse -Force
}
Set-Location -LiteralPath $root

$argsList = @(
    'publish', '-c', 'Release', '-r', 'win-x64',
    '-p:PublishSingleFile=true',
    '-p:DebugType=none', '-p:DebugSymbols=false',
    '-o', $OutDir, '--nologo'
)
if ($SelfContained) {
    $argsList += '--self-contained', 'true'
} else {
    $argsList += '--self-contained', 'false'
}
& dotnet @argsList
if ($LASTEXITCODE -ne 0) {
    throw "dotnet publish failed: $LASTEXITCODE"
}

Copy-Item -LiteralPath (Join-Path $root 'config.example.json') -Destination (Join-Path $OutDir 'config.json') -Force
Copy-Item -LiteralPath (Join-Path $root 'dashboard.html') -Destination $OutDir -Force

$exe = Join-Path $OutDir 'FuyaoScheduler.exe'
$item = Get-Item -LiteralPath $exe
$sha = (Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash
Write-Output "Published: $exe ($($item.Length) B) SHA256=$sha"
Get-ChildItem -LiteralPath $OutDir | Select-Object Name, Length | Format-Table -AutoSize
