param(
    [string]$OutJar = '',
    [string]$OutJarForge = '',
    [string]$JdkBin = '',
    [string]$DepsDir = '',
    [switch]$SkipSelfTest
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
if ([string]::IsNullOrWhiteSpace($OutJar)) {
    $OutJar = Join-Path $root 'release\FuyaoServerScheduler-3.0.6.jar'
}
$OutJar = [IO.Path]::GetFullPath($OutJar)
if ([string]::IsNullOrWhiteSpace($OutJarForge)) {
    $OutJarForge = Join-Path $root 'release\FuyaoServerScheduler-Forge-3.0.6.jar'
}
$OutJarForge = [IO.Path]::GetFullPath($OutJarForge)
if ([string]::IsNullOrWhiteSpace($DepsDir)) {
    $DepsDir = Join-Path $root 'deps'
}
if (-not (Test-Path -LiteralPath $DepsDir)) {
    throw "缺少依赖目录：$DepsDir。请先运行 .\fetch-deps.ps1，或传入 -DepsDir。"
}

if ([string]::IsNullOrWhiteSpace($JdkBin)) {
    if ($env:JAVA_HOME) { $JdkBin = Join-Path $env:JAVA_HOME 'bin' }
    else {
        $jc = Get-Command javac.exe -ErrorAction SilentlyContinue
        if ($jc) { $JdkBin = Split-Path -Parent $jc.Source }
    }
}
if ([string]::IsNullOrWhiteSpace($JdkBin)) {
    throw '未找到 JDK。请安装 JDK 17+ 并设置 JAVA_HOME，或传入 -JdkBin。'
}
$javac = Join-Path $JdkBin 'javac.exe'
$jar = Join-Path $JdkBin 'jar.exe'
$java = Join-Path $JdkBin 'java.exe'
foreach ($exe in @($javac, $jar, $java)) {
    if (-not (Test-Path -LiteralPath $exe)) { throw "JDK 目录缺少 $(Split-Path -Leaf $exe)：$JdkBin" }
}

$classes = Join-Path $root 'build\classes'
if (Test-Path -LiteralPath $classes) { Remove-Item -LiteralPath $classes -Recurse -Force }
New-Item -ItemType Directory -Path $classes -Force | Out-Null
New-Item -ItemType Directory -Path (Split-Path -Parent $OutJar) -Force | Out-Null
New-Item -ItemType Directory -Path (Join-Path $root 'build') -Force | Out-Null

function Find-Dep([string]$pattern, [string]$label) {
    $hit = Get-ChildItem -LiteralPath $DepsDir -Filter $pattern -File | Select-Object -First 1
    if (-not $hit) { throw "在 $DepsDir 中找不到 $pattern（$label）。请先运行 .\fetch-deps.ps1" }
    return $hit.FullName
}

$paperApi = Find-Dep 'paper-api-*.jar' 'Paper API 1.20.1'
$fabricLoader = Find-Dep 'fabric-loader-*.jar' 'Fabric Loader'
$forge1201Universal = Find-Dep 'forge-1.20.1-*-universal.jar' 'Forge 1.20.1 universal'
$forge1201EventBus = Find-Dep 'eventbus-6.*.jar' 'Forge EventBus 6.x'
$forgeNewEventBus = Find-Dep 'forge-1.21.11-*-universal.jar' 'Forge 1.21.11+ universal（新 EventBus，Java 21 API）'
$forgeEventBus7 = Find-Dep 'eventbus-7.*.jar' 'Forge EventBus 7.x（Java 21 字节码）'
$jnaJar = Find-Dep 'jna-*.jar' 'JNA 原生亲和性桥'

# 编译期注解桩（NeoForge @Mod / Dist 与 Forge 1.20.1 @Mod）；只用于编译，不进入最终 JAR。
$stubSrc = Join-Path $root 'build\stub-src'
$stubClasses = Join-Path $root 'build\stub-classes'
foreach ($dir in $stubSrc, $stubClasses) {
    if (Test-Path -LiteralPath $dir) { Remove-Item -LiteralPath $dir -Recurse -Force }
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
}
$stubFiles = @()
$distStubDir = Join-Path $stubSrc 'net\neoforged\api\distmarker'
$nfModStubDir = Join-Path $stubSrc 'net\neoforged\fml\common'
$forgeModStubDir = Join-Path $stubSrc 'net\minecraftforge\fml\common'
New-Item -ItemType Directory -Path $distStubDir, $nfModStubDir, $forgeModStubDir -Force | Out-Null

@'
package net.neoforged.api.distmarker;
public enum Dist { CLIENT, DEDICATED_SERVER }
'@ | Set-Content -LiteralPath (Join-Path $distStubDir 'Dist.java') -Encoding UTF8
$stubFiles += (Join-Path $distStubDir 'Dist.java')

@'
package net.neoforged.fml.common;
import java.lang.annotation.*;
import net.neoforged.api.distmarker.Dist;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Mod {
    String value();
    Dist[] dist() default {};
    String[] depends() default {};
}
'@ | Set-Content -LiteralPath (Join-Path $nfModStubDir 'Mod.java') -Encoding UTF8
$stubFiles += (Join-Path $nfModStubDir 'Mod.java')

@'
package net.minecraftforge.fml.common;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Mod { String value(); }
'@ | Set-Content -LiteralPath (Join-Path $forgeModStubDir 'Mod.java') -Encoding UTF8
$stubFiles += (Join-Path $forgeModStubDir 'Mod.java')

$stubFiles | Set-Content -LiteralPath (Join-Path $root 'build\stub-sources.txt') -Encoding UTF8
& $javac '-encoding' 'UTF-8' '-nowarn' '-proc:none' '--release' '17' '-d' $stubClasses "@$(Join-Path $root 'build\stub-sources.txt')" 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw "javac stub failed: $LASTEXITCODE" }

$javaRoot = Join-Path $root 'src\main\java'
$srcCore = Get-ChildItem (Join-Path $javaRoot 'cn\mcfuyao\scheduler\core') -Filter '*.java' | ForEach-Object { $_.FullName }
$srcBukkit = @(Join-Path $javaRoot 'cn\mcfuyao\scheduler\bukkit\FuyaoServerSchedulerPlugin.java')
$srcFabric = @(Join-Path $javaRoot 'cn\mcfuyao\scheduler\fabric\FuyaoFabricMod.java')
$srcForgeEntry = @(Join-Path $javaRoot 'cn\mcfuyao\scheduler\forge\FuyaoForgeMod.java')
$srcForgeLegacy = @(Join-Path $javaRoot 'cn\mcfuyao\scheduler\forge\ForgeLegacyAdapter.java')
$srcForge26 = @(Join-Path $javaRoot 'cn\mcfuyao\scheduler\forge\Forge26Adapter.java')
$srcNeoForge = @(Join-Path $javaRoot 'cn\mcfuyao\scheduler\neoforge\FuyaoNeoForgeMod.java')

function Compile([string[]]$sources, [string]$cp, [string]$release, [string]$label) {
    $fullCp = if ([string]::IsNullOrWhiteSpace($cp)) { $classes } else { "$classes;$cp" }
    $argFile = Join-Path $root "build\sources-$label.txt"
    $sources | Set-Content -LiteralPath $argFile -Encoding UTF8
    $log = & $javac '-encoding' 'UTF-8' '-nowarn' '-proc:none' '--release' $release '-d' $classes '-cp' $fullCp "@$argFile" 2>&1
    if ($LASTEXITCODE -ne 0) {
        $log | Select-Object -First 80 | ForEach-Object { Write-Output $_ }
        throw "javac $label failed: $LASTEXITCODE"
    }
    Write-Output "compiled $label ($($sources.Count) sources, release=$release)"
}

# 1) 核心 + Bukkit/Folia 入口 + Fabric 入口（Java 17 字节码）
Compile ($srcCore + $srcBukkit + $srcFabric) "$paperApi;$fabricLoader;$jnaJar" '17' 'core-bukkit-fabric'
# 2) Forge 旧事件总线（1.20.1 API，Java 17）
Compile ($srcForgeEntry + $srcForgeLegacy) "$stubClasses;$forge1201Universal;$forge1201EventBus;$jnaJar" '17' 'forge-legacy'
# 3) NeoForge 入口（Java 17）
Compile $srcNeoForge "$stubClasses" '17' 'neoforge'
# 4) Forge 新 EventBus 适配（Java 21）
Compile $srcForge26 "$forgeNewEventBus;$forgeEventBus7" '21' 'forge26'

# 两个发行 JAR：
# 1) 通用版（Bukkit/Folia + Fabric + NeoForge 20.5+）：内嵌 JNA，无 Forge 的 META-INF/mods.toml
# 2) Forge 专版：不内嵌 JNA，使用 Forge 自带的 com.sun.jna 模块，避免 JPMS split package（Forge 26.4.1 实测需要）
$stageUniversal = Join-Path $root 'build\stage-universal'
$stageForge = Join-Path $root 'build\stage-forge'
foreach ($dir in @($stageUniversal, $stageForge)) {
    if (Test-Path -LiteralPath $dir) { Remove-Item -LiteralPath $dir -Recurse -Force }
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
}

# --- 通用版 ---
Copy-Item -Path (Join-Path $classes '*') -Destination $stageUniversal -Recurse -Force
Remove-Item -LiteralPath (Join-Path $stageUniversal 'cn\mcfuyao\scheduler\forge') -Recurse -Force -ErrorAction SilentlyContinue
Push-Location $stageUniversal
& $jar 'xf' $jnaJar | Out-Null
$jnaExit = $LASTEXITCODE
Pop-Location
if ($jnaExit -ne 0) { throw "解包 JNA 失败: $jnaExit" }
Get-ChildItem -LiteralPath $stageUniversal -Recurse -File -Include '*.SF','*.DSA','*.RSA' | Remove-Item -Force -ErrorAction SilentlyContinue
Remove-Item -LiteralPath (Join-Path $stageUniversal 'META-INF\MANIFEST.MF') -Force -ErrorAction SilentlyContinue
Copy-Item -Path (Join-Path $root 'src\main\resources\*') -Destination $stageUniversal -Recurse -Force
Remove-Item -LiteralPath (Join-Path $stageUniversal 'META-INF\mods.toml') -Force -ErrorAction SilentlyContinue

if (Test-Path -LiteralPath $OutJar) { Remove-Item -LiteralPath $OutJar -Force }
& $jar '--create' '--file' $OutJar '-C' $stageUniversal . | Out-Null
if ($LASTEXITCODE -ne 0) { throw "jar failed: $LASTEXITCODE" }
$item = Get-Item -LiteralPath $OutJar
$sha = (Get-FileHash -LiteralPath $OutJar -Algorithm SHA256).Hash
Write-Output "Built: $($item.FullName) ($($item.Length) B) SHA256=$sha"

# --- Forge 专版（无 JNA，使用 Forge 自带 JNA 模块）---
Copy-Item -Path (Join-Path $classes '*') -Destination $stageForge -Recurse -Force
foreach ($pkg in @('bukkit', 'fabric', 'neoforge')) {
    Remove-Item -LiteralPath (Join-Path $stageForge "cn\mcfuyao\scheduler\$pkg") -Recurse -Force -ErrorAction SilentlyContinue
}
Copy-Item -Path (Join-Path $root 'src\main\resources\*') -Destination $stageForge -Recurse -Force
foreach ($f in @('plugin.yml', 'config.yml', 'fabric.mod.json', 'META-INF\neoforge.mods.toml')) {
    Remove-Item -LiteralPath (Join-Path $stageForge $f) -Force -ErrorAction SilentlyContinue
}
if (Test-Path -LiteralPath $OutJarForge) { Remove-Item -LiteralPath $OutJarForge -Force }
& $jar '--create' '--file' $OutJarForge '-C' $stageForge . | Out-Null
if ($LASTEXITCODE -ne 0) { throw "jar (forge) failed: $LASTEXITCODE" }
$itemForge = Get-Item -LiteralPath $OutJarForge
$shaForge = (Get-FileHash -LiteralPath $OutJarForge -Algorithm SHA256).Hash
Write-Output "Built: $($itemForge.FullName) ($($itemForge.Length) B) SHA256=$shaForge"

$outDir = Split-Path -Parent $OutJar
Copy-Item -LiteralPath (Join-Path $root 'src\main\resources\config.example.properties') -Destination (Join-Path $outDir 'config.example.properties') -Force
Copy-Item -LiteralPath (Join-Path $root 'src\main\resources\config.yml') -Destination (Join-Path $outDir 'config.example.yml') -Force

if (-not $SkipSelfTest) {
    Write-Output 'running SelfTest...'
    & $java '-Dfile.encoding=UTF-8' '-cp' $OutJar 'cn.mcfuyao.scheduler.core.SelfTest'
    if ($LASTEXITCODE -ne 0) { throw "SelfTest failed: $LASTEXITCODE" }
}
