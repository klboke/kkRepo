# Run only on a disposable Windows runner. The certificate, database and package belong to this job.
[CmdletBinding()]
param(
  [Parameter(Mandatory)][ValidateSet("mysql", "postgresql")][string]$Database,
  [Parameter(Mandatory)][string]$Jar
)
$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $true
$started = Get-Date
$artifacts = New-Item -ItemType Directory -Force artifacts/winget-windows
$work = New-Item -ItemType Directory (Join-Path $env:RUNNER_TEMP ("winget-" + [guid]::NewGuid().ToString("N")))
$env:KKREPO_DATABASE_TYPE = $Database
$env:SPRING_DATASOURCE_USERNAME = "kkrepo"
$env:SPRING_DATASOURCE_PASSWORD = [guid]::NewGuid().ToString("N")
$env:KKREPO_CREDENTIAL_SECRET = [guid]::NewGuid().ToString("N")
$env:KKREPO_API_KEY_PAYLOAD_SECRET = [guid]::NewGuid().ToString("N")
$env:KKREPO_FILE_BASE_DIR = Join-Path $work 'blobs'
$env:KKREPO_VERSION_UPDATE_ENABLED = 'false'
$env:KKREPO_COMPAT_BASE_URL = 'https://localhost:18090'
# No tenant credentials on hosted runners. Give only the private fixture an ephemeral resource.
$env:KKREPO_WINGET_ENTRA_SOURCES = 'winget-private'
$env:KKREPO_WINGET_ENTRA_RESOURCE = 'api://' + [guid]::NewGuid().ToString()
$env:KKREPO_WINGET_ENTRA_SCOPE = 'packages.read'
$env:KKREPO_COMPAT_USERNAME = 'admin'
$env:KKREPO_COMPAT_PASSWORD = "Fixture!" + [guid]::NewGuid().ToString("N")
$env:SERVER_SSL_KEY_STORE_PASSWORD = [guid]::NewGuid().ToString("N")
$env:SERVER_SSL_KEY_STORE = ([uri](Join-Path $work 'server.p12')).AbsoluteUri
$server = $null
$mysql = $null
$cert = $null
try {
  if (-not (Get-Command winget.exe -ErrorAction SilentlyContinue)) {
    Install-Module Microsoft.WinGet.Client -Scope CurrentUser -Repository PSGallery -Force
    Repair-WinGetPackageManager -AllUsers -Latest
  }
  $client = winget.exe --version
  Write-Host "WinGet $client on $Database"
  if ($Database -eq 'postgresql') {
    $service = Get-Service postgresql-x64-* | Select-Object -First 1
    Set-Service -Name $service.Name -StartupType Manual
    Start-Service $service.Name
    $env:PGPASSWORD = 'root'
    & "$env:PGBIN\psql.exe" -h 127.0.0.1 -U postgres -d postgres -v ON_ERROR_STOP=1 -c "CREATE ROLE kkrepo WITH LOGIN PASSWORD '$env:SPRING_DATASOURCE_PASSWORD'"
    & "$env:PGBIN\createdb.exe" -h 127.0.0.1 -U postgres -O kkrepo kkrepo
    $env:SPRING_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:5432/kkrepo'
  } else {
    $daemon = Get-ChildItem "$env:ProgramFiles\MySQL" -Filter mysqld.exe -Recurse | Select-Object -First 1
    $data = Join-Path $work 'mysql'
    & $daemon.FullName --no-defaults --initialize-insecure "--datadir=$data"
    $mysql = Start-Process $daemon.FullName -PassThru -ArgumentList @('--no-defaults', "--datadir=$data",
      '--port=13306', '--bind-address=127.0.0.1', '--mysqlx=0')
    $sql = "CREATE DATABASE kkrepo CHARACTER SET utf8mb4; CREATE USER 'kkrepo'@'localhost' IDENTIFIED BY '$env:SPRING_DATASOURCE_PASSWORD'; GRANT ALL ON kkrepo.* TO 'kkrepo'@'localhost';"
    for ($i = 0; $i -lt 60; $i++) {
      try {
        & "$($daemon.DirectoryName)\mysql.exe" --no-defaults -h 127.0.0.1 -P 13306 -u root -e $sql
        break
      } catch { if ($mysql.HasExited -or $i -eq 59) { throw }; Start-Sleep 1 }
    }
    $env:SPRING_DATASOURCE_URL = 'jdbc:mysql://127.0.0.1:13306/kkrepo?allowPublicKeyRetrieval=true&useSSL=false'
  }
  $store = Join-Path $work 'server.p12'
  $public = Join-Path $work 'localhost.cer'
  keytool -genkeypair -alias localhost -storetype PKCS12 -keystore $store -storepass:env SERVER_SSL_KEY_STORE_PASSWORD -keyalg RSA -keysize 2048 -validity 2 -dname CN=localhost -ext SAN=dns:localhost,ip:127.0.0.1 -ext EKU=serverAuth
  keytool -exportcert -alias localhost -keystore $store -storepass:env SERVER_SSL_KEY_STORE_PASSWORD -file $public
  $cert = Import-Certificate -FilePath $public -CertStoreLocation Cert:\LocalMachine\Root
  $server = Start-Process java -PassThru -ArgumentList @('-jar', ('"' + $Jar + '"'), '--server.port=18090',
    '--server.address=127.0.0.1', '--server.ssl.enabled=true', '--server.ssl.key-store-type=PKCS12',
    '--management.server.port=18091', '--management.server.ssl.enabled=false', '--management.server.address=127.0.0.1') `
    -RedirectStandardOutput "$artifacts\server.log" -RedirectStandardError "$artifacts\server-error.log"
  for ($i = 0; $i -lt 120; $i++) {
    try {
      Invoke-RestMethod "$env:KKREPO_COMPAT_BASE_URL/internal/security/bootstrap" -TimeoutSec 5 | Out-Null
      break
    } catch { if ($server.HasExited -or $i -eq 119) { throw }; Start-Sleep 1 }
  }

  # Compile a local portable app so the test never installs a moving third-party release.
  $fixture = Join-Path $work 'kkrepo-winget-test.exe'
  'class Tool { static void Main() { System.Console.WriteLine("kkrepo-winget-ok"); } }' |
    Set-Content "$work\Tool.cs" -Encoding ascii
  & "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /target:exe "/out:$fixture" "$work\Tool.cs"
  $hash = (Get-FileHash $fixture -Algorithm SHA256).Hash
  python "$PSScriptRoot\winget-matrix.py" --windows-fixture $fixture
  & "$PSScriptRoot\winget-client-e2e.ps1" -Source "$env:KKREPO_COMPAT_BASE_URL/repository/winget-group" `
    -Package 'kkRepo.PortableTest' -Version '1.2.3' -Sha256 $hash -InstallFixture
  @{ database = $Database; client = $client; sha256 = $hash; installed = $true; uninstalled = $true;
     seconds = [int]((Get-Date) - $started).TotalSeconds } | ConvertTo-Json | Set-Content "$artifacts\winget-result.json"
} finally {
  foreach ($proc in @($server, $mysql)) {
    if ($proc -and !$proc.HasExited) { $proc.Kill($true); $proc.WaitForExit() }
  }
  if ($cert) { Remove-Item -LiteralPath "Cert:\LocalMachine\Root\$($cert.Thumbprint)" }
  for ($i = 0; $i -lt 10; $i++) {
    try {
      Remove-Item -LiteralPath $work -Recurse -Force
      break
    } catch {
      if ($i -eq 9) { Write-Warning "Runner still has a file open in the temporary directory" }
      Start-Sleep 1
    }
  }
}
