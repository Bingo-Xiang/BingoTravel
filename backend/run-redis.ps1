# Run in the foreground. Stop with Ctrl+C.
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $portable = Get-ChildItem '.tools/redis/*/redis-server.exe' -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($portable) {
        & $portable.FullName redis-local.conf
    } elseif (Get-Command redis-server.exe -ErrorAction SilentlyContinue) {
        & redis-server.exe redis-local.conf
    } else {
        throw 'Redis not found. Install Redis locally or use docker compose -f compose.redis.yml up -d.'
    }
    if ($LASTEXITCODE) { throw 'Redis failed to start. Check whether port 6379 is in use.' }
} finally { Pop-Location }
