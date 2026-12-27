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
    $arguments="-Dfile.encoding=UTF-8 -jar ""$source"" --server.port=$port --insight.home=""$homeDir"" --insight.data=""$root\index"" --insight.interval=250 --insight.tray=false"
    $process=Start-Process -WindowStyle Hidden -FilePath $java -ArgumentList $arguments -WorkingDirectory $root -RedirectStandardOutput "$root\app.log" -RedirectStandardError "$root\app.err" -PassThru
    # Windows PowerShell needs a live handle before the child exits to retain its exit code.
    $null=$process.Handle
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
    $before=Invoke-RestMethod "$url/api/overview"
    Write-TestEvent 'event_msg' @{type='task_started';turn_id='t1'}
    Write-TestEvent 'event_msg' @{type='item_completed';turn_id='t1';item=@{type='UserMessage';id='u1';content=@(@{type='text';text='Please continue'})}}
    Write-TestEvent 'event_msg' @{type='item_completed';turn_id='t1';item=@{type='FileChange';id='f1';status='completed';changes=@(@{path='/example/demo.java';diff='SECRET_CONTENT'})}}
    Write-TestEvent 'event_msg' @{type='task_complete';turn_id='t1';error=@{codex_error_info='usage_limit_exceeded'}}
    for ($i=0; $i -lt 50; $i++) {
        $page=Invoke-RestMethod "$url/api/turns?after=$($before.turnSeq)"
        $found=@($page.turns | Where-Object {$_.key -eq 't1' -and $_.status -eq 'failed'})
        if($found.Count){break}
        Start-Sleep -Milliseconds 250
    }
    if ($found.Count -ne 1 -or !$found[0].resume -or $found[0].category -ne 'limit' -or $found[0].files -ne 1) {throw 'Turn summary did not update'}
    if (($page | ConvertTo-Json -Depth 12) -match 'SECRET_CONTENT|demo.java|Please continue') {throw 'Turn API leaked source content'}
    $files=Invoke-RestMethod "$url/api/session/$sid/changes?turn=t1"
    if($files.Count -ne 1 -or $files[0] -ne 'demo.java'){throw 'Unexpected file preview'}
    $registry=Invoke-RestMethod "$url/api/profiles"
    $headers=@{'X-Insight-Token'=$registry.token}
    function Send-InsightTestRequest([string]$endpoint,[hashtable]$data) {
        $body=$utf8.GetBytes(($data | ConvertTo-Json -Compress))
        Invoke-RestMethod "$url/api/$endpoint" -Headers $headers -Method Post -ContentType 'application/json;charset=UTF-8' -Body $body
    }
    $report=Invoke-RestMethod "$url/api/desk?minutes=5"
    if($report.profiles[0].pulse[0].fresh -ne 900 -or $report.profiles[0].pulse[0].calls -ne 2){throw 'Unexpected recent usage'}
    $p=Send-InsightTestRequest 'search' @{query='please continue';kind='user';profile=$registry.profiles[0].id}
    for ($i=0; $i -lt 40 -and !$p.done; $i++) {
        Start-Sleep -Milliseconds 150
        $p=Send-InsightTestRequest 'search/page' @{job=$p.job;offset=0}
    }
    if(!$p.done -or $p.count -ne 1 -or $p.hits[0].turn -ne 't1' -or $p.hits[0].excerpt){throw 'Unexpected history search result'}
    Send-InsightTestRequest 'search/cancel' @{job=$p.job} | Out-Null
    $tray=Invoke-RestMethod "$url/api/tray"
    if($tray.requested -or $tray.available -or $tray.enabled){throw 'Unexpected tray state in headless smoke test'}
    $rules=Send-InsightTestRequest 'tray' @{options=@{minutes=30;fresh=12345}}
    if($rules.options.minutes -ne 30 -or $rules.options.fresh -ne 12345){throw 'Tray rule did not persist'}
    $primary=$registry.profiles[0].id
    $state=Invoke-RestMethod "$url/api/search/index?profile=$primary"
    if($state.enabled -or $state.state -ne 'off' -or $state.bytes){throw 'Index must be opt-in'}
    $state=Send-InsightTestRequest 'search/index' @{profile=$primary;action='enable'}
    for($i=0;$i -lt 80 -and $state.state -ne 'ready';$i++){
        Start-Sleep -Milliseconds 150
        $state=Invoke-RestMethod "$url/api/search/index?profile=$primary"
    }
    if($state.state -ne 'ready' -or $state.indexed -ne 1 -or $state.records -lt 1){throw 'Index build failed'}
    $p=Send-InsightTestRequest 'search' @{query='please continue';kind='user';profile=$primary}
    for ($i=0; $i -lt 40 -and !$p.done; $i++) {
        Start-Sleep -Milliseconds 150
        $p=Send-InsightTestRequest 'search/page' @{job=$p.job;offset=0}
    }
    if(!$p.done -or $p.count -ne 1 -or $p.indexed -ne 1 -or $p.hits[0].turn -ne 't1' -or $p.hits[0].excerpt){throw 'Index/scan mismatch'}
    Send-InsightTestRequest 'search/cancel' @{job=$p.job} | Out-Null
    $state=Send-InsightTestRequest 'search/index' @{profile=$primary;action='disable'}
    if($state.enabled -or $state.state -ne 'off' -or $state.bytes -or !(Test-Path -LiteralPath $rollout)){throw 'Index removal failed'}
    $other=Join-Path $root 'another home'
    $logs=New-Item -ItemType Directory -Path (Join-Path $other 'sessions') -Force
    Copy-Item -LiteralPath $rollout -Destination $logs.FullName
    $extra=Send-InsightTestRequest 'profiles' @{action='attach';name='Example';home=$other}
    for ($i=0;$i -lt 40;$i++) {
        $more=Invoke-RestMethod "$url/api/overview?profile=$($extra.id)"
        if($more.status.ready){break}
        Start-Sleep -Milliseconds 150
    }
    if($more.sessions[0].total -ne 2000 -or $more.status.instance -eq $before.status.instance){throw 'Profile isolation failed'}
    Send-InsightTestRequest 'profiles' @{action='remove';id=$extra.id} | Out-Null
    if(!(Test-Path -LiteralPath (Join-Path $logs.FullName "rollout-$sid.jsonl"))){throw 'Disconnect removed source files'}
    Send-InsightTestRequest 'tray/exit' @{instance=$before.status.instance} | Out-Null
    if(!$process.WaitForExit(20000)){throw 'Graceful shutdown timed out'}
    if($process.ExitCode -ne 0){throw "Unexpected server exit code: $($process.ExitCode)"}
    Write-Output 'PASS: bundled UI, ingestion, deduplication, context resets, turn delta, private file preview, rolling usage, profile isolation, history scan, index lifecycle, tray rules and graceful shutdown'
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
