# 一键打包 GymBuddy 手环快应用（小米手环 8 Pro，336×480）
#
#   .\tools\build.ps1              # debug rpk（使用 sign\ 下与 gymbuddy 相同的证书）
#   .\tools\build.ps1 -Release     # release rpk
#   .\tools\build.ps1 -E2E         # 打包后跑跨端契约测试（需先启动 :18765 的联调 hub）

param([switch]$Release, [switch]$E2E)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

Write-Host '== 1/4 内联样式 ==' -ForegroundColor Cyan
node tools\inline-style.js
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host '== 2/4 语法体检 ==' -ForegroundColor Cyan
node tools\check.js
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host '== 3/4 UX 兼容性 ==' -ForegroundColor Cyan
node tools\lint-ux.js

$bin = 'node_modules\aiot-toolkit\lib\bin.js'
if (-not (Test-Path $bin)) { $bin = '..\quickapp\node_modules\aiot-toolkit\lib\bin.js' }
$mode = if ($Release) { 'release' } else { 'build' }
Write-Host "== 4/4 打包（$mode）==" -ForegroundColor Cyan
& node $bin $mode
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Get-ChildItem 'dist\*.rpk' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | ForEach-Object {
    Write-Host ("产物：{0} ({1} KB)" -f $_.FullName, [math]::Round($_.Length / 1KB, 1)) -ForegroundColor Green
}

if ($E2E) {
    node tools\e2e-test.js
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
