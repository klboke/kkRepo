# Exercise the release ZIP outside its working directory, including paths with spaces.
param(
    [Parameter(Mandatory)][string]$Archive,
    [string]$DatabaseUrl = 'jdbc:postgresql://127.0.0.1:5432/kkrepo',
    [string]$DatabaseUser = 'postgres'
)

$ErrorActionPreference = 'Stop'
$work = Join-Path ([IO.Path]::GetTempPath()) "kkRepo test $([guid]::NewGuid())"
Expand-Archive -LiteralPath $Archive -DestinationPath $work
$root = (Get-ChildItem -LiteralPath $work -Directory).FullName
$pidFile = Join-Path $root 'logs/kkrepo.pid'
$console = Join-Path $root 'logs/console.log'
$applicationLog = Join-Path $work 'kkRepo application.log'
$env:JAVA_OPTS = '-Xms128m -Dlogging.file.name="' + $applicationLog + '" -Xmx768m -XX:ActiveProcessorCount=3'
$env:SPRING_DATASOURCE_PASSWORD = $env:PGPASSWORD
Add-Content -LiteralPath (Join-Path $root 'conf/application.properties') -Value @"

server.address=127.0.0.1
server.port=19928
management.server.address=127.0.0.1
management.server.port=19929
kkrepo.database.type=postgresql
spring.datasource.url=$DatabaseUrl
spring.datasource.username=$DatabaseUser
kkrepo.version-update.enabled=false
kkrepo.security.encryption.credential-secret=windows-ci-credential-secret-for-tests-only
kkrepo.security.encryption.api-key-payload-secret=windows-ci-payload-secret-for-tests-only
"@

function Invoke-Launcher([string]$Action, [int]$Expected = 0) {
    if ($IsWindows) {
        $result = & (Join-Path $root "bin/$Action.cmd")
    } else {
        # Allow the same process lifecycle checks on a developer's JVM.
        $result = & java -jar (Join-Path $root 'lib/kkrepo-launcher.jar') $Action
    }
    if ($LASTEXITCODE -ne $Expected) { throw "$Action returned $LASTEXITCODE, expected $Expected" }
    Write-Host ($result -join ' ')
    return $result
}

function Wait-ForServer {
    $deadline = (Get-Date).AddSeconds(90)
    do {
        if (!(Get-Process -Id (Get-Content $pidFile) -ErrorAction SilentlyContinue)) {
            throw 'Server exited before readiness'
        }
        try {
            $response = Invoke-RestMethod 'http://127.0.0.1:19929/actuator/health/readiness' -TimeoutSec 3
            if ($response.status -eq 'UP') {
                $null = Invoke-RestMethod 'http://127.0.0.1:19928/internal/security/bootstrap' -TimeoutSec 3
                break
            }
        } catch { }
        if ((Get-Date) -gt $deadline) { throw 'Server readiness timed out' }
        Start-Sleep -Seconds 1
    } while ($true)
    if (!((Invoke-Launcher status) -match 'health=UP')) { throw 'Health check failed' }
}

try {
    Invoke-Launcher status 3 | Out-Null
    Invoke-Launcher stop | Out-Null
    $properties = Join-Path $root 'conf/application.properties'
    Move-Item $properties "$properties.saved"
    Invoke-Launcher start 1 | Out-Null
    if (Test-Path $pidFile) { throw 'Started with missing configuration' }
    Move-Item "$properties.saved" $properties
    New-Item -Path $pidFile -ItemType File -Value '99999999' | Out-Null
    Invoke-Launcher start | Out-Null
    $first = Get-Content $pidFile
    Invoke-Launcher start | Out-Null
    if ($first -ne (Get-Content $pidFile)) { throw 'Duplicate start replaced a running process' }
    Wait-ForServer
    if (!(Test-Path -LiteralPath $applicationLog)) { throw 'Quoted JAVA_OPTS log path was lost' }
    $savedOptions = $env:JAVA_OPTS
    $env:JAVA_OPTS = '-Dlogging.file.name="unterminated'
    Invoke-Launcher restart 1 | Out-Null
    $env:JAVA_OPTS = $savedOptions
    $env:KKREPO_JAR_FILE = Join-Path $root 'missing.jar'
    Invoke-Launcher restart 1 | Out-Null
    Remove-Item Env:KKREPO_JAR_FILE
    if ($first -ne (Get-Content $pidFile)) { throw 'Invalid restart stopped the server' }
    Invoke-Launcher restart | Out-Null
    if ($first -eq (Get-Content $pidFile)) { throw 'Restart did not replace the process' }
    Wait-ForServer
    Invoke-Launcher stop | Out-Null
    if (Test-Path $pidFile) { throw 'PID file left behind' }
    Invoke-Launcher status 3 | Out-Null
    if (!(Test-Path $console)) { throw 'Missing console log' }
    if (!(Select-String -Path $console -SimpleMatch 'Graceful shutdown complete' -Quiet)) {
        throw 'The server did not complete graceful shutdown'
    }
} catch {
    if (Test-Path $console) { Get-Content -LiteralPath $console -Tail 60 | Write-Host }
    throw
} finally {
    Invoke-Launcher stop | Out-Null
    Remove-Item -LiteralPath $work -Recurse -Force
}
