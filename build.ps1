param(
    [switch]$Check,
    [string]$MergedJar = $env:TWM_MERGED_JAR,
    [string]$Libraries = $env:TWM_LIBRARIES
)

$ErrorActionPreference = 'Stop'

$root = $PSScriptRoot
$version = '1.6.0_Beta'

function Find-Jdk {
    $cands = @()
    if ($env:JAVA_HOME) { $cands += $env:JAVA_HOME }
    $cands += 'C:\Program Files\Zulu\zulu-21'
    $cands += 'C:\Program Files\Java\jdk-21'
    foreach ($c in $cands) {
        if ($c -and (Test-Path (Join-Path $c 'bin\javac.exe'))) { return $c }
    }
    $zuluRoot = 'C:\Program Files\Zulu'
    if (Test-Path $zuluRoot) {
        $d = Get-ChildItem $zuluRoot -Directory | Sort-Object Name -Descending | Select-Object -First 1
        if ($d -and (Test-Path (Join-Path $d.FullName 'bin\javac.exe'))) { return $d.FullName }
    }
    return $null
}

$jdk = Find-Jdk
if (-not $jdk) { throw 'javac not found: set JAVA_HOME or install Zulu 21' }
$javac = Join-Path $jdk 'bin\javac.exe'
$jarTool = Join-Path $jdk 'bin\jar.exe'
$javaExe = Join-Path $jdk 'bin\java.exe'
if (-not ((Test-Path $javac) -and (Test-Path $jarTool) -and (Test-Path $javaExe))) {
    throw "incomplete JDK at $jdk"
}
$prevEapVer = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$verText = (& $javac -version 2>&1 | ForEach-Object { "$_" }) -join ' '
$ErrorActionPreference = $prevEapVer
if ($verText -notmatch 'javac\s+(2[1-9]|[3-9]\d)\.') { throw "JDK 21+ required (found: $verText)" }

$mergedJar = $MergedJar
$libraries = $Libraries
if (-not (Test-Path $mergedJar)) { throw "missing merged jar: $mergedJar (pass -MergedJar or set TWM_MERGED_JAR)" }
if (-not (Test-Path $libraries)) { throw "missing libraries dir: $libraries (pass -Libraries or set TWM_LIBRARIES)" }
$libJars = Get-ChildItem $libraries -Recurse -Filter '*.jar' | ForEach-Object { $_.FullName }
$classpath = (@($mergedJar) + $libJars) -join ';'
Write-Host "jdk: $jdk"
Write-Host "classpath entries: $($libJars.Count), chars: $($classpath.Length)"

$classes = Join-Path $root 'build\classes'
$stage = Join-Path $root 'build\jar'
$libs = Join-Path $root 'build\libs'

Remove-Item $classes -Recurse -Force -ErrorAction SilentlyContinue
Remove-Item $stage -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $classes, $stage, $libs | Out-Null

$srcs = Get-ChildItem (Join-Path $root 'src\main\java') -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }
& $javac -encoding UTF-8 -d $classes -cp $classpath $srcs
if ($LASTEXITCODE -ne 0) { throw "javac failed ($LASTEXITCODE)" }

# 处理 mods.toml 模板
$props = @{
    '${mod_id}' = 'lodview'
    '${mod_name}' = '不动而行'
    '${mod_version}' = $version
    '${mod_license}' = 'MIT'
    '${loader_version_range}' = '[1,)'
    '${neo_version}' = '21.1.232'
    '${minecraft_version_range}' = '[1.21.1]'
}
$toml = Get-Content (Join-Path $root 'src\main\templates\META-INF\neoforge.mods.toml') -Raw -Encoding UTF8
foreach ($k in $props.Keys) { $toml = $toml.Replace($k, $props[$k]) }
New-Item -ItemType Directory -Force -Path (Join-Path $stage 'META-INF') | Out-Null
[System.IO.File]::WriteAllText((Join-Path $stage 'META-INF\neoforge.mods.toml'), $toml, (New-Object System.Text.UTF8Encoding($false)))

Copy-Item (Join-Path $classes '*') $stage -Recurse -Force

# 拷 src/main/resources（shader、lang 等）
$resources = Join-Path $root 'src\main\resources'
if (Test-Path $resources) {
    Copy-Item (Join-Path $resources '*') $stage -Recurse -Force
}
$licensePath = Join-Path $root 'LICENSE'
if (Test-Path $licensePath) {
    Copy-Item $licensePath $stage -Force
} else {
    throw 'LICENSE file missing'
}

$outJar = Join-Path $libs ("travelling_without_moving-$version.jar")
Remove-Item $outJar -Force -ErrorAction SilentlyContinue

if ($Check) {
    # 纯 Java 检查：只依赖 build\classes（+ joml 给 CullingCheck）。
    $joml = $libJars | Where-Object { $_ -match 'joml' } | Select-Object -First 1
    if (-not $joml) { throw 'joml jar not found (needed by CullingCheck)' }
    $scratchDir = Join-Path $root 'scratch'
    $checks = @(
        'ColumnCheck', 'RecipeCheck', 'StoreTierCheck', 'FillerCheck', 'RebuildGateCheck',
        'RingWalkCheck', 'LodCacheCheck', 'LayerStackCheck', 'LayerGapCheck', 'PolicyCheck',
        'FogTableCheck', 'FogCurveCheck', 'ViewRangeCheck', 'BudgetPolicyCheck', 'ReconcilerCheck', 'CullingCheck', 'GrowthCheck', 'InkCheck', 'MistCheck',
        'StoreCheck', 'LayerLayoutCheck', 'LayerSpecCheck', 'OcclusionCheck', 'BorderCheck', 'CompactPlanCheck', 'RecordOrphanCheck', 'EvictRingCheck', 'StoreBulkCheck', 'DirtyRangeCheck', 'MultiDrawCheck', 'ScreenRectCheck',
        'BoundaryCheck2', 'BoundaryCheck3', 'CoverageCheck', 'CullCheck2', 'GreedyCheck', 'SkirtCheck', 'ThreadBuildCheck', 'V4Check', 'V6Check', 'CacheStateCheck', 'TileDomainCheck', 'HudWindowCheck', 'SwitchCheck'
    )
    # 单独说明为什么不进 -Check（避免“静默跳过 = 假绿”）
    $excluded = @(
        'ColumnRowCheck  - needs minecraft client classpath (Minecraft)',
        'FrustumTest     - needs minecraft client classpath',
        'Test            - needs com.mojang.blaze3d classpath',
        'VfeProbe        - needs com.mojang.blaze3d classpath',
        'GeometryParity  - stale probe: 5-arg MeshOptions constructor no longer exists',
        'PipelineCheck   - stale probe: 5-arg MeshOptions constructor no longer exists',
        'VertexPackCheck - stale probe: references removed class',
        'ParityBaseline  - no main method (dump only)',
        'LookTest/TileCost - diagnostic probes, not assertions',
        'MeshHash        - L2 snapshot hash probe (gate covers VertDump/VertDumpL3)'
    )
    # 语义门禁：顶点字节逐位一致
    $hashGates = @(
        @{ name = 'VertDump'; expect = 'verts=17346 sha=f3dee3acf40fcd43b4a97c4548408acc9cb061d25475706b87e3d2ef143935a5' },
        @{ name = 'VertDumpL3'; expect = 'l3 verts=17382 sha=27b5ac1b54397645a1db68d1e53dd52afdf66ddaa29b181d79aca4783c798ce9' }
    )
    $runCp = Join-Path $root 'build\classes'
    $runCp = "$runCp;$scratchDir;$joml"
    $fail = 0
    foreach ($c in $checks) {
        $src = Join-Path $scratchDir "$c.java"
        if (-not (Test-Path $src)) { Write-Host "FAIL missing $c ($src)"; $fail++; continue }
        & $javac -encoding UTF-8 -cp $runCp -d $scratchDir $src
        if ($LASTEXITCODE -ne 0) { Write-Host "FAIL compile $c"; $fail++; continue }
        & $javaExe -cp $runCp $c
        if ($LASTEXITCODE -ne 0) { Write-Host "FAIL run $c"; $fail++ }
    }
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    foreach ($g in $hashGates) {
        $src = Join-Path $scratchDir "$($g.name).java"
        if (-not (Test-Path $src)) { Write-Host "FAIL missing gate $($g.name)"; $fail++; continue }
        & $javac -encoding UTF-8 -cp $runCp -d $scratchDir $src
        if ($LASTEXITCODE -ne 0) { Write-Host "FAIL compile gate $($g.name)"; $fail++; continue }
        $out = (& $javaExe -cp $runCp $g.name 2>&1 | ForEach-Object { "$_" }) -join "`n"
        if ($LASTEXITCODE -ne 0) { Write-Host "FAIL run gate $($g.name)"; $fail++; continue }
        if ($out -notmatch [regex]::Escape($g.expect)) {
            Write-Host "FAIL gate $($g.name): expected [$($g.expect)], got [$out]"
            $fail++
        } else {
            Write-Host "GATE OK $($g.name): $($g.expect)"
        }
    }
    $ErrorActionPreference = $prevEap
    Write-Host "not-in-check-list:"
    foreach ($e in $excluded) { Write-Host "  $e" }
    if ($fail -ne 0) { throw "checks failed: $fail" }
    Write-Host "ALL CHECKS PASS"
}

& $jarTool --create --file $outJar -C $stage .
if ($LASTEXITCODE -ne 0) { throw "jar failed ($LASTEXITCODE)" }
Write-Host "OK: $outJar"
exit 0
