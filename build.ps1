param([switch]$Check)

$ErrorActionPreference = 'Stop'

$root = $PSScriptRoot
$javac = 'C:\Program Files\Zulu\zulu-21\bin\javac.exe'
$jarTool = 'C:\Program Files\Zulu\zulu-21\bin\jar.exe'
$classpath = 'D:\deepseekH\mrt\build\moddev\artifacts\neoforge-21.1.232-merged.jar'
$libraries = 'D:\deepseekH\新建文件夹\libraries'
$libJars = Get-ChildItem $libraries -Recurse -Filter '*.jar' | ForEach-Object { $_.FullName }
$classpath = (@($classpath) + $libJars) -join ';'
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
    '${mod_name}' = 'Travelling Without Moving'
    '${mod_version}' = '1.5.45-beta'
    '${mod_license}' = 'All Rights Reserved'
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

$outJar = Join-Path $libs 'travelling_without_moving-1.5.45-beta.jar'
Remove-Item $outJar -Force -ErrorAction SilentlyContinue
& $jarTool --create --file $outJar -C $stage .
if ($LASTEXITCODE -ne 0) { throw "jar failed ($LASTEXITCODE)" }
Write-Host "OK: $outJar"

if ($Check) {
    # 纯 Java 检查：不依赖游戏，只依赖 build\classes（+ joml 给 CullingCheck）。
    $joml = $libJars | Where-Object { $_ -match 'joml' } | Select-Object -First 1
    $scratchDir = Join-Path $root 'scratch'
    $checks = @(
        'ColumnCheck', 'RecipeCheck', 'StoreTierCheck', 'FillerCheck', 'RebuildGateCheck',
        'RingWalkCheck', 'LodCacheCheck', 'LayerStackCheck', 'LayerGapCheck', 'PolicyCheck',
        'FogTableCheck', 'BudgetPolicyCheck', 'ReconcilerCheck', 'CullingCheck', 'GrowthCheck',
        'StoreCheck', 'LayerLayoutCheck', 'LayerSpecCheck', 'OcclusionCheck', 'BorderCheck', 'CompactPlanCheck', 'RecordOrphanCheck', 'EvictRingCheck', 'StoreBulkCheck', 'DirtyRangeCheck', 'MultiDrawCheck', 'ScreenRectCheck'
    )
    $runCp = Join-Path $root 'build\classes'
    $runCp = "$runCp;$scratchDir"
    if ($joml) { $runCp = "$runCp;$joml" }
    $fail = 0
    foreach ($c in $checks) {
        $src = Join-Path $scratchDir "$c.java"
        if (-not (Test-Path $src)) { Write-Host "SKIP $c (missing $src)"; continue }
        & $javac -encoding UTF-8 -cp $runCp -d $scratchDir $src
        if ($LASTEXITCODE -ne 0) { Write-Host "FAIL compile $c"; $fail++; continue }
        & 'C:\Program Files\Zulu\zulu-21\bin\java.exe' -cp $runCp $c
        if ($LASTEXITCODE -ne 0) { Write-Host "FAIL run $c"; $fail++ }
    }
    if ($fail -ne 0) { throw "checks failed: $fail" }
    Write-Host "ALL CHECKS PASS"
}
exit 0
