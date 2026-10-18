param([switch]$Start)
$ErrorActionPreference = 'Stop'
$task6Project = 'hm-sk-v2-test-20261013'
$task6Compose = Join-Path $PSScriptRoot 'compose.yml'
$task6WslComposeOutput = & wsl -d Ubuntu-24.04 --exec wslpath -a -u ($task6Compose.Replace('\','/'))
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($task6WslComposeOutput)) { throw 'WSL compose path resolution failed' }
$task6WslCompose = $task6WslComposeOutput.Trim()
& wsl -d Ubuntu-24.04 -- docker compose -p $task6Project -f $task6WslCompose config --quiet
if ($LASTEXITCODE -ne 0) { throw 'Disposable compose validation failed' }
if ($Start) {
    & wsl -d Ubuntu-24.04 -- docker compose -p $task6Project -f $task6WslCompose up -d
    if ($LASTEXITCODE -ne 0) { throw 'Disposable dependency startup failed' }
}
foreach ($task6Port in @(23307,26379,29876,20911)) {
    $task6Client = [System.Net.Sockets.TcpClient]::new()
    try { $task6Client.Connect('127.0.0.1', $task6Port) } finally { $task6Client.Dispose() }
}
foreach ($task6Topic in @('hm-seckill-v2-create','hm-seckill-v2-timeout','hm-seckill-v2-mail')) {
    & wsl -d Ubuntu-24.04 -- docker exec hm-sk-v2-test-20261013-broker-1 sh mqadmin updateTopic -n namesrv:9876 -c SeckillV2Test -t $task6Topic
    if ($LASTEXITCODE -ne 0) { throw "Disposable topic preparation failed: $task6Topic" }
}
foreach ($task6Group in @('hm-seckill-v2-create-consumer','hm-seckill-v2-timeout-consumer','hm-seckill-v2-mail-consumer','hm-seckill-v2-timer-probe')) {
    $task6Broadcast = if ($task6Group -eq 'hm-seckill-v2-timer-probe') { 'true' } else { 'false' }
    & wsl -d Ubuntu-24.04 -- docker exec hm-sk-v2-test-20261013-broker-1 sh mqadmin updateSubGroup -n namesrv:9876 -b 127.0.0.1:20911 -g $task6Group -d $task6Broadcast
    if ($LASTEXITCODE -ne 0) { throw "Disposable group preparation failed: $task6Group" }
}
