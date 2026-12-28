param(
    [string]$OutJar = '',
    [string]$JdkBin = '',
    [string]$DepsDir = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
if ([string]::IsNullOrWhiteSpace($OutJar)) {
    $OutJar = Join-Path $root 'release\FuyaoLoadReporter-2.0.1.jar'
}
$OutJar = [IO.Path]::GetFullPath($OutJar)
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
    throw '未找到 JDK。请安装 JDK 21+ 并设置 JAVA_HOME，或传入 -JdkBin。'
}
$javac = Join-Path $JdkBin 'javac.exe'
$jar = Join-Path $JdkBin 'jar.exe'
if (-not (Test-Path -LiteralPath $javac) -or -not (Test-Path -LiteralPath $jar)) {
    throw "JDK 目录缺少 javac.exe / jar.exe：$JdkBin"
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

# 编译期注解桩：
# - NeoForge 26.4.1 加载器已是 Java 25 字节码，但入口要保持 Java 17 才能兼容 NeoForge 1.20.2–26.4.1；
# - Forge 1.20.1 的 @Mod 注解在 javafmllanguage 里，用桩可避免引入整包服务端依赖。
# 桩类只用于编译，不会进入最终 JAR。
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
$srcCore = Get-ChildItem (Join-Path $javaRoot 'cn\mcfuyao\reporter\core') -Filter '*.java' | ForEach-Object { $_.FullName }
$srcBukkit = @(Join-Path $javaRoot 'cn\mcfuyao\reporter\bukkit\FuyaoLoadReporter.java')
$srcFabric = @(Join-Path $javaRoot 'cn\mcfuyao\reporter\fabric\FabricReporterMod.java')
$srcForgeEntry = @(Join-Path $javaRoot 'cn\mcfuyao\reporter\forge\ForgeReporterMod.java')
$srcForgeLegacy = @(Join-Path $javaRoot 'cn\mcfuyao\reporter\forge\ForgeLegacyAdapter.java')
$srcForge26 = @(Join-Path $javaRoot 'cn\mcfuyao\reporter\forge\Forge26Adapter.java')
$srcNeoForge = @(Join-Path $javaRoot 'cn\mcfuyao\reporter\neoforge\NeoForgeReporterMod.java')

function Compile([string[]]$sources, [string]$cp, [string]$release, [string]$label) {
    $fullCp = "$classes;$cp"
    $argFile = Join-Path $root "build\sources-$label.txt"
    $sources | Set-Content -LiteralPath $argFile -Encoding UTF8
    $log = & $javac '-encoding' 'UTF-8' '-nowarn' '-proc:none' '--release' $release '-d' $classes '-cp' $fullCp "@$argFile" 2>&1
    if ($LASTEXITCODE -ne 0) {
        $log | Select-Object -First 60 | ForEach-Object { Write-Output $_ }
        throw "javac $label failed: $LASTEXITCODE"
    }
    Write-Output "compiled $label ($($sources.Count) sources, release=$release)"
}

# 1) 通用核心 + Bukkit / Fabric（Java 17；Bukkit 入口用反射访问 Paper/Spigot 接口，不链接 Adventure 类型）
Compile ($srcCore + $srcBukkit + $srcFabric) "$paperApi;$fabricLoader" '17' 'core-bukkit-fabric'
# 2) Forge 入口 + 旧事件总线适配（1.20.1 API，Java 17）
Compile ($srcForgeEntry + $srcForgeLegacy) "$stubClasses;$forge1201Universal;$forge1201EventBus" '17' 'forge-legacy'
# 3) NeoForge 单入口（Java 17 字节码，运行时反射订阅新旧事件）
Compile ($srcNeoForge + $srcCore) "$stubClasses" '17' 'neoforge'
# 4) Forge 新 EventBus 适配（按 Forge 1.21.11 的 Java 21 API 编译，26.x 保持同一 API）
Compile $srcForge26 "$forgeNewEventBus;$forgeEventBus7" '21' 'forge26'

Copy-Item -Path (Join-Path $root 'src\main\resources\*') -Destination $classes -Recurse -Force

if (Test-Path -LiteralPath $OutJar) { Remove-Item -LiteralPath $OutJar -Force }
& $jar '--create' '--file' $OutJar '-C' $classes . | Out-Null
if ($LASTEXITCODE -ne 0) { throw "jar failed: $LASTEXITCODE" }
$item = Get-Item -LiteralPath $OutJar
$sha = (Get-FileHash -LiteralPath $OutJar -Algorithm SHA256).Hash
Write-Output "Built: $($item.FullName) ($($item.Length) B) SHA256=$sha"
