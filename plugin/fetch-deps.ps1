param(
    [string]$DepsDir = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
if ([string]::IsNullOrWhiteSpace($DepsDir)) {
    $DepsDir = Join-Path $root 'deps'
}
New-Item -ItemType Directory -Path $DepsDir -Force | Out-Null

$files = @(
    @{ Name = 'paper-api-1.20.1.jar'; Url = 'https://repo.papermc.io/repository/maven-public/io/papermc/paper/paper-api/1.20.1-R0.1-SNAPSHOT/paper-api-1.20.1-R0.1-20230921.165944-178.jar' },
    @{ Name = 'fabric-loader-0.20.1.jar'; Url = 'https://maven.fabricmc.net/net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar' },
    @{ Name = 'forge-1.20.1-47.4.32-universal.jar'; Url = 'https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.4.32/forge-1.20.1-47.4.32-universal.jar' },
    @{ Name = 'eventbus-6.2.33.jar'; Url = 'https://maven.minecraftforge.net/net/minecraftforge/eventbus/6.2.33/eventbus-6.2.33.jar' },
    @{ Name = 'forge-1.21.11-61.2.6-universal.jar'; Url = 'https://maven.minecraftforge.net/net/minecraftforge/forge/1.21.11-61.2.6/forge-1.21.11-61.2.6-universal.jar' },
    @{ Name = 'eventbus-7.0.6.jar'; Url = 'https://maven.minecraftforge.net/net/minecraftforge/eventbus/7.0.6/eventbus-7.0.6.jar' },
    @{ Name = 'jna-5.14.0.jar'; Url = 'https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/5.14.0/jna-5.14.0.jar' }
)

foreach ($f in $files) {
    $dest = Join-Path $DepsDir $f.Name
    if (Test-Path -LiteralPath $dest) {
        $existing = (Get-Item -LiteralPath $dest).Length
        if ($existing -gt 1000) {
            Write-Output "exists: $($f.Name) ($existing B)"
            continue
        }
    }
    Write-Output "downloading: $($f.Name)"
    Invoke-WebRequest -Uri $f.Url -OutFile $dest -TimeoutSec 180
    $len = (Get-Item -LiteralPath $dest).Length
    if ($len -lt 1000) { throw "下载文件过小：$($f.Name) ($len B)" }
    Write-Output "downloaded: $($f.Name) ($len B)"
}
Write-Output "Dependencies ready in $DepsDir"
Get-ChildItem -LiteralPath $DepsDir -File | Select-Object Name, Length | Format-Table -AutoSize