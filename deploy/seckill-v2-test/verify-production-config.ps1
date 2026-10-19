$ErrorActionPreference = 'Stop'
$task6Compose = (Resolve-Path (Join-Path $PSScriptRoot '../docker-compose.yml')).Path.Replace('\','/')
$task6WslCompose = (& wsl -d Ubuntu-24.04 --exec wslpath -a -u $task6Compose).Trim()
if ($LASTEXITCODE -ne 0) { throw 'Production compose path resolution failed' }
function Invoke-Task6Config([string[]]$Injected) {
    $task6Arguments = @('-d','Ubuntu-24.04','--exec','env','-u','MYSQL_ROOT_PASSWORD','-u','MINIO_ROOT_USER','-u','MINIO_ROOT_PASSWORD') + $Injected + @('docker','compose','--env-file','/dev/null','-f',$task6WslCompose,'config','--format','json')
    $task6Start = [System.Diagnostics.ProcessStartInfo]::new('wsl.exe')
    $task6Start.UseShellExecute=$false; $task6Start.CreateNoWindow=$true
    $task6Start.RedirectStandardOutput=$true; $task6Start.RedirectStandardError=$true
    foreach ($task6Argument in $task6Arguments) { if ($null -ne $task6Argument) { $task6Start.ArgumentList.Add($task6Argument) } }
    $task6Process=[System.Diagnostics.Process]::Start($task6Start)
    try {
        $task6Output=$task6Process.StandardOutput.ReadToEndAsync()
        $task6Error=$task6Process.StandardError.ReadToEndAsync()
        if (-not $task6Process.WaitForExit(30000)) { $task6Process.Kill($true); throw 'Compose config exceeded the 30-second diagnostic budget' }
        return @{ Exit=$task6Process.ExitCode; Output=$task6Output.GetAwaiter().GetResult(); Text=($task6Error.GetAwaiter().GetResult()+$task6Output.GetAwaiter().GetResult()) }
    } finally { $task6Process.Dispose() }
}
$task6Missing = Invoke-Task6Config @('MINIO_ROOT_USER=configvalidationuser','MINIO_ROOT_PASSWORD=config-validation-only-minio')
if ($task6Missing.Exit -eq 0 -or $task6Missing.Text -notmatch 'MYSQL_ROOT_PASSWORD') { throw "Empty production secret configuration must fail closed for MySQL: exit=$($task6Missing.Exit), diagnostic=$($task6Missing.Text)" }
$task6MissingMinio = Invoke-Task6Config @('MYSQL_ROOT_PASSWORD=config-validation-only-mysql','MINIO_ROOT_USER=configvalidationuser')
if ($task6MissingMinio.Exit -eq 0 -or $task6MissingMinio.Text -notmatch 'MINIO_ROOT_PASSWORD') { throw 'Missing MinIO password must fail closed' }
$task6MissingMinioUser = Invoke-Task6Config @('MYSQL_ROOT_PASSWORD=config-validation-only-mysql','MINIO_ROOT_PASSWORD=config-validation-only-minio')
if ($task6MissingMinioUser.Exit -eq 0 -or $task6MissingMinioUser.Text -notmatch 'MINIO_ROOT_USER') { throw 'Missing MinIO user must fail closed' }
$task6Configured = Invoke-Task6Config @('MYSQL_ROOT_PASSWORD=config-validation-only-mysql','MINIO_ROOT_USER=configvalidationuser','MINIO_ROOT_PASSWORD=config-validation-only-minio')
if ($task6Configured.Exit -ne 0) { throw "Injected disposable configuration did not render: $($task6Configured.Text)" }
$task6Json = $task6Configured.Output | ConvertFrom-Json
if ($task6Json.services.mysql.environment.MYSQL_ROOT_PASSWORD -ne 'config-validation-only-mysql') { throw 'MySQL secret injection mismatch' }
foreach ($task6Service in @('minio','minio-init')) {
    if ($task6Json.services.$task6Service.environment.MINIO_ROOT_USER -ne 'configvalidationuser' -or $task6Json.services.$task6Service.environment.MINIO_ROOT_PASSWORD -ne 'config-validation-only-minio') { throw 'MinIO server/init secret injection mismatch' }
}
$task6Health = $task6Json.services.mysql.healthcheck.test -join ' '
if ($task6Health -notmatch 'MYSQL_ROOT_PASSWORD' -or $task6Health -match 'config-validation-only-mysql|123456') { throw 'MySQL healthcheck must use the injected container secret without a literal credential' }
& wsl -d Ubuntu-24.04 --exec sh -n -c $task6Json.services.'rocketmq-init'.entrypoint[2]
if ($LASTEXITCODE -ne 0) { throw 'Rendered RocketMQ init shell syntax failed' }
'Production config negative/partial/positive injection and rendered init syntax: PASS (no deployment)'
