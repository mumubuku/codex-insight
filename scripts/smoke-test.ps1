# Standalone integration test. All input, the database, and the process logs live in a new temp folder.
param([string]$Jar = (Join-Path $PSScriptRoot '..\codex-insight.jar'))
$ErrorActionPreference='Stop'
$root=Join-Path ([IO.Path]::GetTempPath()) ('insight-test-' + [guid]::NewGuid().ToString('N'))
$homeDir=Join-Path $root 'fixtures'
$sessions=Join-Path $homeDir 'sessions'
$utf8=New-Object System.Text.UTF8Encoding($false)
$java=if ($env:INSIGHT_JAVA) { $env:INSIGHT_JAVA } elseif ($env:JAVA_HOME) { "$env:JAVA_HOME\bin\java.exe" } else { (Get-Command java.exe).Source }
$source=(Resolve-Path -LiteralPath $Jar).Path
New-Item -Path $sessions -ItemType Directory -Force | Out-Null
$sid=[guid]::NewGuid().ToString()
$rollout=Join-Path $sessions "rollout-$sid.jsonl"
$listener=New-Object Net.Sockets.TcpListener([Net.IPAddress]::Loopback,0)
$listener.Start()
$port=$listener.LocalEndpoint.Port
$listener.Stop()
$url="http://127.0.0.1:$port"
function Write-TestEvent([string]$kind,[hashtable]$payload) {
    $record=@{timestamp=[datetime]::UtcNow.ToString('o');type=$kind;payload=$payload}
    [IO.File]::AppendAllText($rollout,($record | ConvertTo-Json -Depth 10 -Compress)+"`n",$utf8)
}
function Wait-TestSample([long]$expected,[long]$used) {
    for($attempt=0;$attempt -lt 100;$attempt++){
        if($process.HasExited){throw "Server exited. See $root"}
        $v=$null
        try{ $v=Invoke-RestMethod "$url/api/overview" -TimeoutSec 2 }catch{}
        if ($v.status.ready -and $v.sessions.Count -eq 1) {
            $session=$v.sessions[0]
            if ($session.id -ne $sid) { throw 'Unexpected test source.' }
            if ($session.total -eq $expected -and $session.used -eq $used) {return $session}
        }
        Start-Sleep -Milliseconds 250
    }
    throw "Timed out waiting for total=$expected and used=$used."
}
$process=$null
try {
    $r=@{response_id="r1";usage=@{input_tokens=900;output_tokens=100;cached_input_tokens=450;reasoning_output_tokens=10}}
    Write-TestEvent 'token_usage_record' $r
    Write-TestEvent 'event_msg' @{type='token_count';info=@{last_token_usage=@{total_tokens=7500};model_context_window=10000}}
    $arguments="-Dfile.encoding=UTF-8 -jar ""$source"" --server.port=$port --insight.home=""$homeDir"" --insight.data=""$root\index"" --insight.interval=250"
    $process=Start-Process -WindowStyle Hidden -FilePath $java -ArgumentList $arguments -WorkingDirectory $root -RedirectStandardOutput "$root\app.log" -RedirectStandardError "$root\app.err" -PassThru
    $first=Wait-TestSample 1000 7500
    if ($first.calls -ne 1 -or $first.window -ne 10000) {throw 'Incorrect initial sample'}
    $html=(Invoke-WebRequest -UseBasicParsing $url).Content
    if ($html -notmatch 'Codex Insight' -or $html -notmatch 'src="(/assets/[^"]+\.js)"') { throw 'Frontend not bundled' }
    $asset=$Matches[1]
    if ((Invoke-WebRequest -UseBasicParsing "$url$asset").StatusCode -ne 200) {throw 'Missing bundled script'}
    Write-TestEvent 'token_usage_record' $r
    $r.response_id='r2'
    Write-TestEvent 'token_usage_record' $r
    Write-TestEvent 'compacted' @{}
    Write-TestEvent 'event_msg' @{type='token_count';info=@{last_token_usage=@{total_tokens=900};model_context_window=10000}}
    $last=Wait-TestSample 2000 900
    if ($last.calls -ne 2 -or $last.cached -ne 900 -or $last.reasoning -ne 20) {throw 'Duplicate response or incorrect subtotals'}
    $detail=Invoke-RestMethod "$url/api/session/$sid"
    if ($detail.responses.Count -ne 2 -or $detail.samples.Count -ne 2) {throw 'Unexpected session details'}
    Write-Output 'PASS: bundled UI, initial import, append, response deduplication, context reset and session detail'
} finally {
    if ($process -and !$process.HasExited) {
        $process.Kill()
        $process.WaitForExit()
    }
    $candidate=(Resolve-Path -LiteralPath $root).Path
    $parent=[IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\')
    if ((Split-Path -Parent $candidate) -eq $parent -and (Split-Path -Leaf $candidate) -match '^insight-test-[a-f0-9]{32}$' -and !(Get-Item -LiteralPath $candidate).LinkType) {
        Remove-Item -LiteralPath $candidate -Force -Recurse
    }
}
