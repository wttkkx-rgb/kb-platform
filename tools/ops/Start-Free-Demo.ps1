#Requires -Version 5.1
<# Start the prepared demo through Windows WMI, independently of this terminal's process tree. #>
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$demoRepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$demoStateFile = Join-Path $demoRepoRoot '.data\free-demo\state.json'
if (-not (Test-Path -LiteralPath $demoStateFile)) {
    throw 'Demo has not been prepared. See deploy/free-demo.md.'
}
$demoPython = (Get-Command python.exe -ErrorAction Stop).Source
$demoController = Join-Path $PSScriptRoot 'free-demo-background.py'
$demoEnvNames = @('SystemRoot', 'SystemDrive', 'WINDIR', 'TEMP', 'TMP', 'PATH',
    'PATHEXT', 'USERPROFILE', 'HOMEDRIVE', 'HOMEPATH', 'USERNAME', 'USERDOMAIN',
    'APPDATA', 'LOCALAPPDATA', 'PROGRAMDATA', 'PROGRAMFILES', 'PROGRAMFILES(X86)',
    'JAVA_HOME', 'OLLAMA_MODELS', 'KB_AI_PYTHON', 'KB_DEMO_JAVA')
$demoEnvironment = @($demoEnvNames | ForEach-Object {
    $demoEnvValue = [Environment]::GetEnvironmentVariable($_)
    if ($null -ne $demoEnvValue) { $_ + '=' + $demoEnvValue }
}) + @('PYTHONIOENCODING=utf-8', 'PYTHONDONTWRITEBYTECODE=1')
# WMI supports DETACHED_PROCESS + CREATE_UNICODE_ENVIRONMENT + CREATE_BREAKAWAY_FROM_JOB.
$demoStartup = New-CimInstance -ClassName Win32_ProcessStartup -ClientOnly -Property @{
    ShowWindow = [uint16]0
    CreateFlags = [uint32]16778248
    EnvironmentVariables = [string[]]$demoEnvironment
}
$demoCommand = '"' + $demoPython + '" -u "' + $demoController + '"'
$demoCreated = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
    CommandLine = $demoCommand
    CurrentDirectory = $demoRepoRoot
    ProcessStartupInformation = $demoStartup
}
if ($demoCreated.ReturnValue -ne 0) {
    throw ('Windows could not launch the demo: code ' + $demoCreated.ReturnValue)
}
Write-Output 'Demo is starting in the background. Logs: .data/free-demo/logs/'
$demoDeadline = (Get-Date).AddSeconds(90)
while ((Get-Date) -lt $demoDeadline) {
    try {
        $demoResponse = Invoke-WebRequest -Uri 'http://127.0.0.1:18083/api/health' -UseBasicParsing -TimeoutSec 3
        if ($demoResponse.StatusCode -eq 200) {
            Write-Output 'Demo ready: http://127.0.0.1:18083'
            exit 0
        }
    } catch { }
    Start-Sleep -Seconds 1
}
throw 'Demo startup timed out. Inspect its private logs and run free-demo.py status.'
