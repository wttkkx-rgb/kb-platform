#Requires -Version 5.1
<#
.SYNOPSIS
  kb-platform local service supervisor: start/stop/status/logs/watch for
  MySQL-dependent dev services (Ollama, kb-ai, kb-java, nginx).

.DESCRIPTION
  This machine runs four processes that used to be started by hand in four
  hidden windows, with no log files and no way to tell which one died:

      11434  ollama serve
       8000  kb-ai  (uvicorn app.main:app)
       8081  kb-java (mvn spring-boot:run via kb-java\run-dev.cmd)
         80  nginx  (serves kb-web\dist, reverse-proxies /api)

  MySQL84 is a Windows service (Automatic) and is NOT managed here. We only
  wait for 3306 before starting Java.

  Design choices that matter:
  - Every process writes stdout/stderr to logs\<name>.log and <name>.err.log.
    nginx keeps its own logs in nginx\logs\ (it is a daemon, not a child).
  - Start is idempotent: a listening port means "leave it alone". This is
    important because the old windows may still own the port.
  - Java is started through run-dev.cmd (Maven), not the stale target\*.jar:
    spring-boot:run recompiles, the jar is from an older commit.
  - Stop uses the PID file first, then falls back to the port owner. Both
    paths use `taskkill /T` because Java is cmd -> mvn -> java.
  - `watch` is a foreground loop intended for Task Scheduler / a terminal.
    It only restarts a service whose port is closed (not a slow health check),
    so a 40-second Maven startup is not treated as a crash.

  ASCII only on purpose: this file is also launched by Windows PowerShell 5.1
  from the Startup folder, which reads BOM-less UTF-8 as ANSI.

.EXAMPLE
  pwsh tools\ops\kb-services.ps1 status

.EXAMPLE
  pwsh tools\ops\kb-services.ps1 start

.EXAMPLE
  pwsh tools\ops\kb-services.ps1 logs -Name java -Tail 120

.EXAMPLE
  pwsh tools\ops\kb-services.ps1 watch -Interval 30
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet('start', 'stop', 'restart', 'status', 'logs', 'watch',
        'install-autostart', 'uninstall-autostart')]
    [string]$Action = 'status',

    # logs: java | kb-ai | ollama | nginx | supervisor (default: list paths)
    [string]$Name = '',

    [int]$Tail = 80,

    # watch: seconds between checks
    [int]$Interval = 30
)

$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$LogDir = Join-Path $Root 'logs'
$RunDir = Join-Path $LogDir 'run'
New-Item -ItemType Directory -Force -Path $LogDir, $RunDir | Out-Null

$Token = if ($env:KB_INTERNAL_TOKEN) {
    $env:KB_INTERNAL_TOKEN
} elseif ($env:KB_AI_INTERNAL_TOKEN) {
    $env:KB_AI_INTERNAL_TOKEN
} else {
    'kb-platform-dev-only-internal-token-please-replace-0123456789'
}

$AiPython = $env:KB_AI_PYTHON
if (-not $AiPython) {
    foreach ($candidate in @(
            'C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe',
            (Join-Path $Root 'kb-ai\.venv\Scripts\python.exe'))) {
        if (Test-Path -LiteralPath $candidate) {
            $AiPython = $candidate
            break
        }
    }
}
if (-not $AiPython) {
    $found = Get-Command python.exe -ErrorAction SilentlyContinue
    if ($found) { $AiPython = $found.Source }
}

$OllamaExe = 'D:\install\Ollama\ollama.exe'
if (-not (Test-Path -LiteralPath $OllamaExe)) {
    $found = Get-Command ollama.exe -ErrorAction SilentlyContinue
    if ($found) { $OllamaExe = $found.Source }
}

# Ordered: Ollama (embeddings) -> kb-ai -> Java -> nginx.
$Definitions = @(
    [pscustomobject]@{ Name = 'ollama'; Port = 11434; Health = 'http://127.0.0.1:11434/api/tags'; Log = 'logs\ollama.log' },
    [pscustomobject]@{ Name = 'kb-ai'; Port = 8000; Health = 'http://127.0.0.1:8000/health'; Log = 'logs\kb-ai.log' },
    [pscustomobject]@{ Name = 'java'; Port = 8081; Health = 'http://127.0.0.1:8081/actuator/health'; Log = 'logs\java.log' },
    [pscustomobject]@{ Name = 'nginx'; Port = 80; Health = 'http://127.0.0.1/'; Log = 'nginx\logs\error.log' }
)

# ----------------------------------------------------------------------
# Small helpers
# ----------------------------------------------------------------------

function Write-Log([string]$Message) {
    $line = '{0:yyyy-MM-dd HH:mm:ss} {1}' -f (Get-Date), $Message
    Add-Content -LiteralPath (Join-Path $LogDir 'supervisor.log') -Value $line -Encoding utf8
    Write-Host $line
}

function Test-Port([int]$Port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $client.BeginConnect('127.0.0.1', $Port, $null, $null)
        if (-not $iar.AsyncWaitHandle.WaitOne(500)) { return $false }
        $client.EndConnect($iar)
        return $true
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

function Get-PortPid([int]$Port) {
    $conn = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($conn) { return [int]$conn.OwningProcess }
    return 0
}

function Test-Http([string]$Url) {
    try {
        $resp = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 3 -ErrorAction Stop
        return ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 300)
    } catch {
        return $false
    }
}

function Wait-Port([int]$Port, [int]$Seconds, [string]$What) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-Port $Port) { return $true }
        Start-Sleep -Milliseconds 800
    }
    Write-Log "TIMEOUT waiting for $What on port $Port (${Seconds}s)"
    return $false
}

function Wait-Http([string]$Url, [int]$Seconds, [string]$What) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-Http $Url) { return $true }
        Start-Sleep -Milliseconds 1000
    }
    Write-Log "TIMEOUT waiting for $What health: $Url (${Seconds}s)"
    return $false
}

function Wait-PortClosed([int]$Port, [int]$Seconds, [string]$What) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $deadline) {
        if (-not (Test-Port $Port)) { return $true }
        Start-Sleep -Milliseconds 500
    }
    Write-Log "TIMEOUT waiting for $What to release port $Port (${Seconds}s)"
    return $false
}

function Rotate-Log([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return }
    if ((Get-Item -LiteralPath $Path).Length -lt 10MB) { return }
    $old = "$Path.1"
    if (Test-Path -LiteralPath $old) { Remove-Item -LiteralPath $old -Force }
    Move-Item -LiteralPath $Path -Destination $old
    Write-Log "rotated $Path -> $old"
}

function Start-Child([string]$Service, [string]$File, [string[]]$Arguments,
    [string]$WorkDir, [hashtable]$Environment) {
    $out = Join-Path $LogDir "$Service.log"
    $err = Join-Path $LogDir "$Service.err.log"
    Rotate-Log $out
    Rotate-Log $err

    foreach ($key in $Environment.Keys) {
        Set-Item -Path "Env:$key" -Value $Environment[$key]
    }

    $proc = Start-Process -FilePath $File -ArgumentList $Arguments `
        -WorkingDirectory $WorkDir -RedirectStandardOutput $out `
        -RedirectStandardError $err -WindowStyle Hidden -PassThru

    Set-Content -LiteralPath (Join-Path $RunDir "$Service.pid") -Value $proc.Id -Encoding ascii
    Write-Log "$Service started pid=$($proc.Id) log=$out"
}

function Stop-ByPid([int]$ProcessId, [string]$Service) {
    if ($ProcessId -le 0) { return }
    $proc = Get-Process -Id $ProcessId -ErrorAction SilentlyContinue
    if (-not $proc) { return }
    Write-Log "$Service stopping pid=$ProcessId (tree)"
    & taskkill.exe /PID $ProcessId /T /F 2>&1 | Out-Null
}

function Stop-ServicePort([string]$Service, [int]$Port) {
    $pidFile = Join-Path $RunDir "$Service.pid"
    if (Test-Path -LiteralPath $pidFile) {
        $saved = 0
        [int]::TryParse((Get-Content -LiteralPath $pidFile -Raw).Trim(), [ref]$saved) | Out-Null
        Stop-ByPid $saved $Service
        Remove-Item -LiteralPath $pidFile -Force -ErrorAction SilentlyContinue
    }
    # Fallback: the old hand-started window (or a process started elsewhere).
    $owner = Get-PortPid $Port
    if ($owner -gt 0) {
        Stop-ByPid $owner $Service
    }
    if (Wait-PortClosed $Port 10 "$Service stop") {
        Write-Log "$Service stopped (port $Port free)"
        return $true
    }
    Write-Log "WARN $Service still listening on $Port after stop"
    return $false
}

# ----------------------------------------------------------------------
# Start one service
# ----------------------------------------------------------------------

function Start-Ollama {
    if (Test-Port 11434) {
        Write-Log 'ollama already listening on 11434 - skip'
        return
    }
    if (-not (Test-Path -LiteralPath $OllamaExe)) {
        throw "ollama.exe not found (set OLLAMA path or install it): $OllamaExe"
    }
    Start-Child 'ollama' $OllamaExe @('serve') $Root @{}
    if (-not (Wait-Port 11434 45 'ollama')) {
        throw 'ollama did not open 11434; see logs\ollama.err.log'
    }
}

function Start-KbAi {
    if (Test-Port 8000) {
        Write-Log 'kb-ai already listening on 8000 - skip'
        return
    }
    if (-not $AiPython -or -not (Test-Path -LiteralPath $AiPython)) {
        throw "python.exe not found; set KB_AI_PYTHON (current: $AiPython)"
    }
    $envMap = @{
        KB_AI_INTERNAL_TOKEN       = $Token
        KB_AI_EMBEDDING_PROVIDER   = 'openai'
        KB_AI_EMBEDDING_MODEL      = 'qwen3-embedding:4b'
        KB_AI_EMBEDDING_BASE_URL   = 'http://127.0.0.1:11434/v1'
        KB_AI_JAVA_BASE_URL        = 'http://127.0.0.1:8081'
        KB_AI_DATA_DIR             = (Join-Path $Root 'kb-ai\data')
    }
    Start-Child 'kb-ai' $AiPython @(
        '-m', 'uvicorn', 'app.main:app', '--host', '127.0.0.1', '--port', '8000'
    ) (Join-Path $Root 'kb-ai') $envMap
    if (-not (Wait-Http 'http://127.0.0.1:8000/health' 90 'kb-ai')) {
        throw 'kb-ai health timeout; see logs\kb-ai.err.log'
    }
}

function Start-Java {
    if (Test-Port 8081) {
        Write-Log 'java already listening on 8081 - skip'
        return
    }
    if (-not (Test-Port 3306)) {
        # MySQL84 is Automatic but may still be starting when this runs at logon.
        if (-not (Wait-Port 3306 60 'MySQL 3306')) {
            throw 'MySQL 3306 is not listening; start the MySQL84 service first'
        }
    }
    Start-Child 'java' 'cmd.exe' @('/c', 'run-dev.cmd') (Join-Path $Root 'kb-java') @{ KB_INTERNAL_TOKEN = $Token }
    # First run compiles; 180s covers a cold Maven + Spring Boot start.
    if (-not (Wait-Http 'http://127.0.0.1:8081/actuator/health' 180 'java')) {
        throw 'java health timeout; see logs\java.log and logs\java.err.log'
    }
}

function Start-Nginx {
    if (Test-Port 80) {
        Write-Log 'nginx already listening on 80 - skip'
        return
    }
    $nginxDir = Join-Path $Root 'nginx'
    # Do NOT use Start-Process -Wait here: it waits for the whole process tree,
    # and the nginx daemon it spawns never exits -> the supervisor hangs.
    # Redirect the launcher too: the daemon inherits these handles. Without it
    # nginx keeps the caller's stdout pipe open and `... | Out-String` never
    # returns, even though this script has already finished.
    $launchOut = Join-Path $LogDir 'nginx-launch.log'
    $launchErr = Join-Path $LogDir 'nginx-launch.err.log'
    Rotate-Log $launchOut
    Rotate-Log $launchErr
    $launcher = Start-Process -FilePath 'cmd.exe' -ArgumentList @('/c', 'nginx.cmd', 'start') `
        -WorkingDirectory $nginxDir -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput $launchOut -RedirectStandardError $launchErr
    $null = $launcher.WaitForExit(10000)
    if (-not (Wait-Port 80 20 'nginx')) {
        throw 'nginx did not open port 80; see nginx\logs\error.log'
    }
}

function Start-One([string]$Service) {
    switch ($Service) {
        'ollama' { Start-Ollama }
        'kb-ai' { Start-KbAi }
        'java' { Start-Java }
        'nginx' { Start-Nginx }
        default { throw "unknown service: $Service" }
    }
}

# ----------------------------------------------------------------------
# Actions
# ----------------------------------------------------------------------

function Invoke-Start {
    Write-Log '=== start ==='
    if (-not (Test-Port 3306)) {
        Write-Log 'WARN MySQL 3306 down; Java will fail. Start service MySQL84.'
    }
    foreach ($def in $Definitions) {
        Start-One $def.Name
    }
    Show-Status
}

function Invoke-Stop {
    Write-Log '=== stop ==='
    # Reverse dependency order. MySQL is a service and stays up.
    $null = Stop-Nginx
    $null = Stop-ServicePort 'java' 8081
    $null = Stop-ServicePort 'kb-ai' 8000
    $null = Stop-ServicePort 'ollama' 11434
    Show-Status
}

function Stop-Nginx {
    if (-not (Test-Port 80)) {
        Write-Log 'nginx already stopped'
        return $true
    }
    # nginx is a daemon: its master owns the listening socket, the port owner
    # reported by Windows is often a worker. Killing that worker just makes the
    # master respawn -> use the official stop command first.
    # Same trap as Start-Nginx: no -Wait, otherwise this waits for the daemon.
    $launchOut = Join-Path $LogDir 'nginx-stop.log'
    $launchErr = Join-Path $LogDir 'nginx-stop.err.log'
    $launcher = Start-Process -FilePath 'cmd.exe' -ArgumentList @('/c', 'nginx.cmd', 'stop') `
        -WorkingDirectory (Join-Path $Root 'nginx') -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput $launchOut -RedirectStandardError $launchErr
    $null = $launcher.WaitForExit(10000)
    if (Wait-PortClosed 80 15 'nginx stop') {
        Write-Log 'nginx stopped (port 80 free)'
        return $true
    }
    Write-Log 'nginx did not stop via nginx.cmd; falling back to port owner'
    return (Stop-ServicePort 'nginx' 80)
}

function Get-StatusRows {
    $rows = foreach ($def in $Definitions) {
        $listening = Test-Port $def.Port
        $owner = if ($listening) { Get-PortPid $def.Port } else { 0 }
        $healthy = if ($listening) { Test-Http $def.Health } else { $false }
        [pscustomobject]@{
            Service = $def.Name
            Port    = $def.Port
            Listen  = if ($listening) { 'UP' } else { 'DOWN' }
            Health  = if ($healthy) { 'UP' } else { '-' }
            PID     = $owner
            Log     = $def.Log
        }
    }
    return $rows
}

function Show-Status {
    $mysql = Get-Service -Name 'MySQL84' -ErrorAction SilentlyContinue
    $mysqlText = if ($mysql) { "$($mysql.Status)/$($mysql.StartType)" } else { 'not found' }
    Write-Host ''
    Write-Host "MySQL84: $mysqlText  (port 3306: $(if (Test-Port 3306) { 'UP' } else { 'DOWN' }))"
    Get-StatusRows | Format-Table -AutoSize | Out-String | Write-Host
    Write-Host "logs: $LogDir"
}

function Show-Logs {
    $targets = @{}
    $targets['java'] = @('java.log', 'java.err.log')
    $targets['kb-ai'] = @('kb-ai.log', 'kb-ai.err.log')
    $targets['ollama'] = @('ollama.log', 'ollama.err.log')
    $targets['nginx'] = @(
        (Join-Path $Root 'nginx\logs\error.log'),
        (Join-Path $Root 'nginx\logs\access.log')
    )
    $targets['supervisor'] = @('supervisor.log')

    $names = if ($Name) { @($Name) } else { @($targets.Keys | Sort-Object) }
    foreach ($key in $names) {
        if (-not $targets.ContainsKey($key)) {
            Write-Host "unknown log '$key'; choose: $($targets.Keys -join ', ')"
            continue
        }
        foreach ($file in $targets[$key]) {
            $path = if ([System.IO.Path]::IsPathRooted($file)) { $file } else { Join-Path $LogDir $file }
            if (-not (Test-Path -LiteralPath $path)) {
                Write-Host "--- $path (missing) ---"
                continue
            }
            Write-Host "--- $path (last $Tail lines) ---"
            Get-Content -LiteralPath $path -Tail $Tail -Encoding utf8
        }
    }
}

function Invoke-Watch {
    Write-Log "=== watch (interval ${Interval}s) ==="
    while ($true) {
        foreach ($def in $Definitions) {
            if (Test-Port $def.Port) { continue }
            Write-Log "watch: $($def.Name) is DOWN (port $($def.Port)) -> restart"
            try {
                Start-One $def.Name
            } catch {
                Write-Log "watch: restart $($def.Name) failed: $($_.Exception.Message)"
            }
        }
        Start-Sleep -Seconds $Interval
    }
}

function Install-Autostart {
    $startup = [Environment]::GetFolderPath('Startup')
    $cmdPath = Join-Path $startup 'kb-platform-services.cmd'
    $scriptPath = Join-Path $PSScriptRoot 'kb-services.ps1'
    $autostartLog = Join-Path $LogDir 'autostart.log'
    $lines = @(
        '@echo off',
        'REM generated by tools\ops\kb-services.ps1 install-autostart',
        ('powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "{0}" start >> "{1}" 2>&1' -f $scriptPath, $autostartLog)
    )
    Set-Content -LiteralPath $cmdPath -Value $lines -Encoding ascii
    Write-Log "autostart installed: $cmdPath"
    Write-Host "It runs at logon for the current user; remove with:"
    Write-Host "  pwsh tools\ops\kb-services.ps1 uninstall-autostart"
}

function Uninstall-Autostart {
    $startup = [Environment]::GetFolderPath('Startup')
    $cmdPath = Join-Path $startup 'kb-platform-services.cmd'
    if (Test-Path -LiteralPath $cmdPath) {
        Remove-Item -LiteralPath $cmdPath -Force
        Write-Log "autostart removed: $cmdPath"
    } else {
        Write-Host 'autostart entry not found (nothing to do)'
    }
}

# ----------------------------------------------------------------------
# Entry
# ----------------------------------------------------------------------

try {
    switch ($Action) {
        'start' { Invoke-Start }
        'stop' { Invoke-Stop }
        'restart' { Invoke-Stop; Invoke-Start }
        'status' {
            Show-Status
            $down = Get-StatusRows | Where-Object { $_.Listen -ne 'UP' }
            if ($down) { exit 1 }
        }
        'logs' { Show-Logs }
        'watch' { Invoke-Watch }
        'install-autostart' { Install-Autostart }
        'uninstall-autostart' { Uninstall-Autostart }
    }
} catch {
    Write-Log "ERROR: $($_.Exception.Message)"
    Write-Host "ERROR: $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
