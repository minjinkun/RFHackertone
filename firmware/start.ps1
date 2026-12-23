# ESP32나 갤럭시를 꽂기를 기다렸다가, 보드에는 펌웨어를 넣고 폰에는 감독관 앱을 설치한다.
# 보드에 이미 최신 펌웨어(fw 3)가 있으면 다시 넣지 않는다.
# -Monitor를 붙이면 PC 화면(monitor.html)도 연다.
param([switch]$Reflash, [switch]$Monitor)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$cli = "$env:LOCALAPPDATA\Programs\Arduino IDE\resources\app\lib\backend\resources\arduino-cli.exe"
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$sketch = "$PSScriptRoot\hotspot_alarm"
$build = "$sketch\build"
$fqbn = 'esp32:esp32:esp32s3:CDCOnBoot=cdc,PartitionScheme=huge_app'
$apk = "$PSScriptRoot\..\app\mobile\build\outputs\apk\release\mobile-release.apk"

function Find-Board {
    # Espressif 단자를 먼저, 없으면 CH34x나 CP210x 변환 칩
    $all = Get-CimInstance Win32_PnPEntity -Filter "Name LIKE '%(COM%'" | Where-Object { $_.DeviceID -match 'VID_(303A|1A86|10C4)' }
    $one = $all | Sort-Object { $_.DeviceID -notmatch 'VID_303A' } | Select-Object -First 1
    if ($one -and $one.Name -match '\((COM\d+)\)') { $Matches[1] }
}

# 보드가 보내는 줄 가운데 약속한 형식인 것만 돌려준다.
function Read-Board([string]$name, [int]$seconds) {
    $port = New-Object IO.Ports.SerialPort $name, 115200
    $port.DtrEnable = $true; $port.RtsEnable = $true; $port.ReadTimeout = 500; $port.Encoding = [Text.Encoding]::UTF8
    $lines = @()
    try {
        $port.Open()
        $until = (Get-Date).AddSeconds($seconds)
        while ((Get-Date) -lt $until) {
            try { $line = $port.ReadLine().Trim() } catch [TimeoutException] { continue }
            if ($line -match '^\{"state":"(ok|searching)".*"fw":3,"band"') { $lines += $line }
        }
    } catch { Write-Host "  포트를 읽지 못함: $($_.Exception.Message)" } finally { $port.Dispose() }
    , $lines
}

$source = Get-Item "$sketch\hotspot_alarm.ino"
$binary = Get-Item "$build\hotspot_alarm.ino.bin" -ErrorAction SilentlyContinue
if (-not $binary -or $binary.LastWriteTime -lt $source.LastWriteTime) {
    Write-Host '펌웨어를 새로 만드는 중...'
    & $cli compile --fqbn $fqbn --output-dir $build $sketch
    if ($LASTEXITCODE) { throw '펌웨어를 만들지 못했습니다.' }
}

Write-Host '준비됨. ESP32나 갤럭시를 USB로 꽂으세요. 끝내려면 Ctrl+C'
$boardDone = $false; $phoneDone = $false
while (-not ($boardDone -and $phoneDone)) {
    if (-not $boardDone -and ($com = Find-Board)) {
        Write-Host "ESP32 발견: $com"
        $lines = if ($Reflash) { @() } else { Read-Board $com 5 }
        if ($lines.Count) { Write-Host '  이미 맞는 펌웨어가 들어 있어 그대로 씁니다.' }
        else {
            Write-Host '  펌웨어를 넣는 중...'
            & $cli upload -p $com --fqbn $fqbn --input-dir $build $sketch
            if ($LASTEXITCODE) {
                Write-Host '  넣지 못했습니다. BOOT 버튼을 누른 채 다시 꽂으세요. 10초 뒤 다시 합니다.'
                Start-Sleep 10; continue
            }
            Start-Sleep 3
            $com = Find-Board
            if ($com) { $lines = Read-Board $com 8 }
        }
        if ($lines.Count) { Write-Host "  보드가 보내는 값: $($lines[-1])" }
        else { Write-Host '  보드가 아직 값을 보내지 않습니다. RESET 버튼을 한 번 누르세요.' }
        if ($Monitor) { Start-Process chrome "`"$(([Uri]"$sketch\monitor.html").AbsoluteUri)`"" }
        Write-Host '  보드 준비 끝. PC에서 뽑아도 됩니다.'
        $boardDone = $true
    }
    if (-not $phoneDone) {
        $list = & $adb devices
        if ($list -match "`tunauthorized") { Write-Host '폰 화면에서 USB 디버깅을 허용하세요.'; Start-Sleep 3 }
        $phone = $list | Where-Object { $_ -match "`tdevice$" } | Select-Object -First 1
        if ($phone) {
            $serial = $phone.Split("`t")[0]
            Write-Host '폰 발견. 감독관 앱(세종냥이 잡기)을 설치하는 중...'
            & $adb -s $serial install -r $apk
            if ($LASTEXITCODE) { Write-Host '  설치하지 못했습니다. 5초 뒤 다시 합니다.'; Start-Sleep 5 }
            else { Write-Host '  설치됨. PC에서 뽑아도 됩니다.'; $phoneDone = $true }
        }
    }
    Start-Sleep 1
}
Write-Host '모두 준비됐습니다. 이제 ESP32를 갤럭시에 꽂으면 앱이 열립니다.'
