# Manage only this workspace's already initialized portable PostgreSQL cluster.
param([ValidateSet('start','status','stop')][string]$Action='start')
$ErrorActionPreference = 'Stop'
$pg = Join-Path $PSScriptRoot '.tools\pg'
$ctl = Join-Path $pg 'bin\pg_ctl.exe'
$data = Join-Path $pg 'data'
if (!(Test-Path $ctl) -or !(Test-Path (Join-Path $data 'PG_VERSION'))) {
    throw 'Portable cluster not found. Configure TRAVEL_DB_URL for your existing PostgreSQL server instead.'
}
if ($Action -eq 'start') {
    & $ctl -D $data status | Out-Null
    if ($LASTEXITCODE -eq 0) {
        Write-Host 'PostgreSQL is already running.'
        return
    }
    & $ctl -D $data -l (Join-Path $pg 'server.log') -o '-h 127.0.0.1 -p 55433' -w start
} else {
    & $ctl -D $data $Action
}
if ($LASTEXITCODE -ne 0) { throw "pg_ctl $Action failed" }
