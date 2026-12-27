param([switch]$Stop, [switch]$NoBrowser)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$jar=Join-Path $PSScriptRoot 'codex-insight.jar'
$launcher=Join-Path $PSScriptRoot 'Codex Insight.exe'
if (Test-Path -LiteralPath $launcher -PathType Leaf) {
    $options=@()
    if ($Stop) { $options+='--stop' }
    if ($NoBrowser) { $options+='--no-browser' }
    $options+='--quiet'
    # Wait for the launcher only. A pipeline or -Wait can also wait for its Java child.
    $entry=Start-Process -FilePath $launcher -ArgumentList $options -WindowStyle Hidden -PassThru
    $null=$entry.Handle
    $entry.WaitForExit()
    exit $entry.ExitCode
}
if (!$env:INSIGHT_TRAY) { $env:INSIGHT_TRAY='true' }
$port=17836
if ($env:INSIGHT_PORT) { $port=[int]$env:INSIGHT_PORT }
if ($port -lt 1 -or $port -gt 65535) { throw 'Invalid INSIGHT_PORT.' }
$url="http://127.0.0.1:$port"
$folder=Join-Path $PSScriptRoot 'data'
New-Item -ItemType Directory -Force -Path $folder | Out-Null
$pidFile=Join-Path $folder "server-$port.pid"
$log=Join-Path $folder "server-$port.log"
$err=Join-Path $folder "server-$port.err"
$owner=$null
if (Test-Path -LiteralPath $pidFile) {
    $saved=[int](Get-Content -LiteralPath $pidFile -Raw)
    $candidate=Get-CimInstance -ClassName Win32_Process -Filter "ProcessId=$saved"
    if ($candidate -and $candidate.Name -eq 'java.exe' -and $candidate.CommandLine -and $candidate.CommandLine.Contains('"' + $jar + '"')) {
        $owner=$saved
    }
}
if ($Stop) {
    if ($owner) {
        $ownedProcess=Get-Process -Id $owner -ErrorAction Stop
        if (!$ownedProcess.HasExited) {
            $status=Invoke-RestMethod "$url/api/status" -TimeoutSec 4 -MaximumRedirection 0
            $info=Invoke-RestMethod "$url/api/profiles" -TimeoutSec 4 -MaximumRedirection 0
            $payload=@{instance=$status.instance} | ConvertTo-Json -Compress
            Invoke-RestMethod "$url/api/tray/exit" -Method Post -TimeoutSec 6 -MaximumRedirection 0 -Headers @{'X-Insight-Token'=$info.token} -ContentType 'application/json' -Body $payload | Out-Null
            if (!$ownedProcess.WaitForExit(20000)) { throw 'Still waiting for the server to stop.' }
        }
        Set-Content -Encoding ASCII -LiteralPath $pidFile -Value 0
        Write-Output 'Codex Insight stopped.'
    } else { Write-Output 'No matching Codex Insight server is running here.' }
    exit 0
}
if (!$owner) {
    # The Microsoft Store app also bundles the CLI, even on machines without a PATH entry.
    if (!$env:INSIGHT_CODEX) {
        $cli=Get-Command codex.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cli) { $env:INSIGHT_CODEX=$cli.Source }
        elseif (Get-Command Get-AppxPackage -ErrorAction SilentlyContinue) {
            $package=Get-AppxPackage -Name OpenAI.Codex -ErrorAction SilentlyContinue | Select-Object -First 1
            if ($package) {
                $bundled=Join-Path $package.InstallLocation 'app\resources\codex.exe'
                if (Test-Path -LiteralPath $bundled -PathType Leaf) { $env:INSIGHT_CODEX=$bundled }
            }
        }
    }
    if (!(Test-Path -LiteralPath $jar)) { throw 'Source checkout. Run build.ps1 first or download the Windows runtime ZIP from GitHub Releases.' }
    $jdk=Get-ChildItem -Path "$env:ProgramFiles\Eclipse Adoptium\jdk-8*\bin\java.exe","$env:ProgramFiles\Java\jdk1.8*\bin\java.exe" -ErrorAction SilentlyContinue | Select-Object -First 1
    if (Test-Path -LiteralPath "$PSScriptRoot\runtime\bin\java.exe") { $java="$PSScriptRoot\runtime\bin\java.exe" }
    elseif ($env:INSIGHT_JAVA) { $java=$env:INSIGHT_JAVA }
    elseif ($jdk) { $java=$jdk.FullName }
    elseif ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin\java.exe")) { $java="$env:JAVA_HOME\bin\java.exe" }
    else { $java=(Get-Command java.exe -ErrorAction Stop).Source }
    $listener=New-Object Net.Sockets.TcpClient
    try { $listener.Connect('127.0.0.1',$port) } catch [System.Net.Sockets.SocketException] {} finally {
        $occupied=$listener.Connected
        $listener.Dispose()
    }
    if ($occupied) { throw 'Port already in use by a different process. Set INSIGHT_PORT or stop the other instance.' }
    $proc=Start-Process -FilePath $java -ArgumentList "-Xms32m -Xmx320m -Dfile.encoding=UTF-8 -jar ""$jar""" -WindowStyle Hidden -WorkingDirectory $PSScriptRoot -RedirectStandardOutput $log -RedirectStandardError $err -PassThru
    $owner=$proc.Id
    Set-Content -Encoding ASCII -LiteralPath $pidFile -Value $owner
}
for ($i=0; $i -lt 80; $i++){
    $current=Get-Process -Id $owner -ErrorAction SilentlyContinue
    if (!$current -or $current.HasExited) { throw "Server stopped. See $log and $err." }
    $resp=$null
    try { $resp=Invoke-RestMethod -Uri "$url/api/status" -TimeoutSec 2 } catch {}
    if ($null -ne $resp -and $resp.instance -and $null -ne $resp.healthy) {
        Write-Output "Codex Insight $url  PID $owner"
        if (!$resp.healthy) { Write-Warning 'The server is running but cannot read the source logs. Check CODEX_HOME.' }
        if (!$NoBrowser) { Start-Process -FilePath $url }
        exit 0
    }
    Start-Sleep -Milliseconds 350
}
throw "Startup timeout. Check $log."
