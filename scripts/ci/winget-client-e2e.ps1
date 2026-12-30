# Run in an elevated, disposable Windows session with an anonymous HTTPS source and a known test package.
[CmdletBinding()]
param(
  [Parameter(Mandatory)][uri]$Source,
  [Parameter(Mandatory)][string]$Package,
  [Parameter(Mandatory)][string]$Version,
  [Parameter(Mandatory)][ValidatePattern('^[0-9a-fA-F]{64}$')][string]$Sha256,
  [switch]$InstallFixture
)
$ErrorActionPreference = "Stop"
if ($Source.Scheme -ne 'https') { throw "Use a trusted HTTPS source" }
$name = "kkrepo-test-" + [guid]::NewGuid().ToString("N")
$folder = Join-Path ([IO.Path]::GetTempPath()) $name

function Invoke-WinGetCheck([string[]]$Arguments) {
  & winget @Arguments
  if ($LASTEXITCODE -ne 0) { throw "winget $($Arguments[0]) exited with $LASTEXITCODE" }
}

if ($InstallFixture -and ($Package -cne 'kkRepo.PortableTest' -or !$Source.IsLoopback)) {
  throw 'Only the local CI fixture can be installed'
}
$added = $false
try {
  Invoke-WinGetCheck @("--version")
  Invoke-WinGetCheck @("source", "add", "--name", $name, "--arg", $Source.AbsoluteUri, "--type", "Microsoft.Rest")
  $added = $true
  Invoke-WinGetCheck @("search", "--source", $name, "--query", $Package)
  Invoke-WinGetCheck @("show", "--source", $name, "--id", $Package, "--exact", "--versions")
  Invoke-WinGetCheck @("download", "--source", $name, "--id", $Package, "--exact", "--version", $Version,
    "--download-directory", $folder, "--skip-dependencies", "--disable-interactivity")
  $found = Get-ChildItem -Path $folder -Recurse -File | Get-FileHash -Algorithm SHA256 |
    Where-Object { $_.Hash -eq $Sha256 }
  if (-not $found) { throw "No downloaded file matched the expected SHA-256" }
  $found | Select-Object Path, Hash
  if ($InstallFixture) {
    $select = @("--source", $name, "--id", $Package, "--exact", "--disable-interactivity")
    Invoke-WinGetCheck (@("install") + $select + @("--version", $Version, "--scope", "user", "--silent",
      "--accept-source-agreements", "--accept-package-agreements"))
    try {
      Invoke-WinGetCheck (@("list") + $select)
      # The portable command points to the executable WinGet installed under the user profile.
      $exe = Join-Path $env:LOCALAPPDATA 'Microsoft\WinGet\Links\kkrepo-winget-test.exe'
      if (!(Test-Path -LiteralPath $exe) -or (Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash -ne $Sha256) {
        throw 'The installed command does not match the fixture'
      }
      if ((& $exe) -ne "kkrepo-winget-ok") { throw "Installed package did not run" }
    } finally {
      Invoke-WinGetCheck (@("uninstall") + $select + @("--silent"))
    }
    if (Test-Path -LiteralPath $exe) { throw "WinGet left the installed executable behind" }
  }
} finally {
  if ($added) { Invoke-WinGetCheck @("source", "remove", "--name", $name) }
  if (Test-Path -LiteralPath $folder) { Remove-Item -LiteralPath $folder -Recurse -Force }
}
