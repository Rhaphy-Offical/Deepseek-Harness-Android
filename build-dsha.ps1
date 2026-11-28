<#
  DSHA 离线构建（不依赖设备、不联网）
  用法：
    powershell -NoProfile -ExecutionPolicy Bypass -File "D:\dsh plus\android\build-dsha.ps1"
  可选：
    -Artifacts   同时运行 pnpm build:artifacts（新增 DSH 包时必须）
#>
param([switch]$Artifacts)

$ErrorActionPreference = 'Stop'
$repo = 'D:\dsh plus\deepseek-harness-master\deepseek-harness-master'
$android = 'D:\dsh plus\android'
$env:JAVA_HOME = 'C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
$env:ANDROID_USER_HOME = "$android\.android-user-home"
$env:DSH_CLIENT_COMMIT_HASH = 'd520262a'
$gradle = 'C:\Users\MECHREVO\.gradle\wrapper\dists\gradle-9.5.0-bin\bvnork1r7n8i6kp5cnkibsc9q\gradle-9.5.0\bin\gradle.bat'

function Invoke-Checked([string]$Command) {
  Write-Host "==> $Command"
  cmd /c "$Command 2>&1" | Out-Host
  if ($LASTEXITCODE -ne 0) { throw "命令失败（$LASTEXITCODE）：$Command" }
}

Set-Location $repo
if ($Artifacts) { Invoke-Checked 'pnpm run build:artifacts' }
Invoke-Checked 'pnpm --filter @deepseek-ai/dsh-web-frontend run build:preview'

$src = Join-Path $repo 'apps\web\dist'
$dst = Join-Path $android 'app\src\main\assets\preview-app'
$boot = (Get-ChildItem (Join-Path $src 'preview') -File -Filter 'bootstrap-*.js' | Select-Object -First 1).Name
$worker = (Get-ChildItem (Join-Path $src 'preview') -File -Filter 'worker-*.js' | Select-Object -First 1).Name
if (-not $boot -or -not $worker) { throw '未找到 bootstrap/worker 产物' }
Write-Host "bootstrap=$boot worker=$worker"

Copy-Item (Join-Path $src 'preview.html') (Join-Path $dst 'preview.html') -Force
Get-ChildItem (Join-Path $src 'preview') -File | ForEach-Object {
  if ($_.Name -eq 'vfs-image.tar.gz') {
    Copy-Item $_.FullName (Join-Path $dst 'preview\vfs-image.tar.gz.bin') -Force
  } else {
    Copy-Item $_.FullName (Join-Path $dst "preview\$($_.Name)") -Force
  }
}
Get-ChildItem (Join-Path $dst 'preview') -File | Where-Object {
  ($_.Name -like 'bootstrap-*' -and $_.Name -ne $boot -and $_.Name -ne "$boot.map") -or
  ($_.Name -like 'worker-*' -and $_.Name -ne $worker -and $_.Name -ne "$worker.map")
} | Remove-Item -Force

Set-Location $android
Invoke-Checked "`"$gradle`" assembleDebug --console=plain --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata"
Get-Item (Join-Path $android 'app\build\outputs\apk\debug\app-debug.apk') | ForEach-Object {
  Write-Host "APK: $($_.FullName) $($_.Length) bytes $($_.LastWriteTime)"
}
