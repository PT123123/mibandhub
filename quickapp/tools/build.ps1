# 一键构建：同步样式 → 语法体检 → 打包 rpk
#
#   .\tools\build.ps1              # debug 包（dist\*.debug.*.rpk）
#   .\tools\build.ps1 -Release     # 正式包（需要 sign\private.pem + certificate.pem）
#   .\tools\build.ps1 -SkipCheck   # 跳过体检
#
# 依赖：node >= 18，且已在这个目录跑过 npm i（aiot-toolkit 装在 node_modules 里）

param(
    [switch]$Release,
    [switch]$SkipCheck
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (-not (Test-Path 'node_modules\aiot-toolkit\lib\bin.js')) {
    Write-Host '缺少依赖，先执行：npm i' -ForegroundColor Yellow
    exit 1
}

Write-Host '== 1/5 同步主题样式 ==' -ForegroundColor Cyan
node tools\inline-style.js
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

if (-not $SkipCheck) {
    Write-Host '== 2/5 语法体检 ==' -ForegroundColor Cyan
    node tools\check.js
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    Write-Host '== 3/5 UX 兼容性 ==' -ForegroundColor Cyan
    node tools\lint-ux.js

    # 协议体检只针对手机端样例，失败时不拦打包，免得样例没同步就构建不动
    Write-Host '== 4/5 协议体检 ==' -ForegroundColor Cyan
    node tools\validate-payload.js
    if ($LASTEXITCODE -ne 0) {
        Write-Host '协议样例有问题，继续打包（手机端联调前先修掉）' -ForegroundColor Yellow
    }
}

$mode = if ($Release) { 'release' } else { 'build' }
Write-Host "== 5/5 打包（$mode）==" -ForegroundColor Cyan
& node 'node_modules\aiot-toolkit\lib\bin.js' $mode
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$rpks = Get-ChildItem 'dist\*.rpk' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime
if ($rpks) {
    Write-Host ''
    $rpks | ForEach-Object {
        $kb = [math]::Round($_.Length / 1KB, 1)
        Write-Host ("产物：{0}  ({1} KB)" -f $_.FullName, $kb) -ForegroundColor Green
    }
}
