param([Parameter(Mandatory)][switch]$Live)
$ErrorActionPreference = 'Stop'
if (-not $Live) { throw 'Explicit -Live is required' }
if ([string]::IsNullOrWhiteSpace($env:SECKILL_V2_TEST_MYSQL_PASSWORD)) { throw 'Set the disposable-only SECKILL_V2_TEST_MYSQL_PASSWORD first' }
Push-Location (Join-Path $PSScriptRoot '../../backend')
try {
    & mvn -B '-Dtest=SeckillV2LiveIntegrationTest' '-DseckillV2.live=true' test
    if ($LASTEXITCODE -ne 0) { throw 'Live integration failed; inspect target/surefire-reports' }
} finally { Pop-Location }
