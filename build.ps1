param([string]$Java8Home, [string]$Maven)
$ErrorActionPreference='Stop'
Set-Location -LiteralPath $PSScriptRoot
$previousJavaHome=$env:JAVA_HOME
$previousPath=$env:PATH
try{
    if (!$Java8Home) {
        $jdk=Get-ChildItem -Path "$env:ProgramFiles\Eclipse Adoptium\jdk-8*", "$env:ProgramFiles\Java\jdk1.8*" -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($jdk) { $Java8Home=$jdk.FullName } else { $Java8Home=$env:JAVA_HOME }
    }
    if (!$Java8Home -or !(Test-Path -LiteralPath "$Java8Home\bin\javac.exe")){throw 'Set -Java8Home to a JDK 8 directory.'}
    $env:JAVA_HOME=$Java8Home
    $env:PATH="$Java8Home\bin;$env:PATH"
    if (!$Maven) {
        $command=Get-Command mvn.cmd -ErrorAction SilentlyContinue
        if ($command){$Maven=$command.Source}
        else { $Maven=(Get-ChildItem "$env:USERPROFILE\.m2\wrapper\dists\*\*\*\bin\mvn.cmd" -ErrorAction SilentlyContinue | Select-Object -First 1).FullName }
    }
    if (!$Maven){throw 'Supply -Maven with the path to mvn.cmd.'}
    & "$Java8Home\bin\java.exe" -version
    $report=& $Maven -version
    Write-Output $report
    if($LASTEXITCODE -ne 0 -or !(($report -join ' ') -match 'Java version: 1\.8\.')) { throw 'Maven must run with JDK 8.' }
    Push-Location -LiteralPath 'frontend'
    try{
        & npm.cmd ci --ignore-scripts --no-audit --no-fund
        if($LASTEXITCODE -ne 0){throw 'npm ci failed'}
        & node --test
        if($LASTEXITCODE -ne 0){throw 'Frontend tests failed'}
        & npm.cmd run build
        if($LASTEXITCODE -ne 0){throw 'UI build failed'}
    } finally { Pop-Location }
    & $Maven clean package
    if($LASTEXITCODE -ne 0){throw 'Maven build failed'}
    Copy-Item -Force -LiteralPath 'target\codex-insight.jar' -Destination 'codex-insight.jar'
} finally {
    $env:JAVA_HOME=$previousJavaHome
    $env:PATH=$previousPath
}
