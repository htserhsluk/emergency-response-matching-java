$ErrorActionPreference = 'Stop'
$script:RepoRoot = Split-Path $PSScriptRoot -Parent
Set-Location $script:RepoRoot
function Compose {
    & docker compose --env-file infra/compose/.env -f infra/compose/compose.yaml @args
    if ($LASTEXITCODE) { throw "Compose operation failed (exit $LASTEXITCODE)" }
}
function Sql([string]$Node, [string]$Statement) {
    $result = Compose exec -T -e 'PGOPTIONS=-c statement_timeout=15000' "db-$Node" psql -U erm -d erm -At -v ON_ERROR_STOP=1 -c $Statement
    return ($result -join "`n").Trim()
}
function Wait-Condition([scriptblock]$Check, [string]$Description, [int]$Seconds=60) {
    $deadline=(Get-Date).AddSeconds($Seconds)
    do {if (& $Check) {return};Start-Sleep -Seconds 1} while ((Get-Date) -lt $deadline)
    throw "Timed out: $Description"
}
function Enable-Sync([string]$Primary,[string]$Standby) {
    Wait-Condition { (Sql $Primary "SELECT count(*) FROM pg_stat_replication WHERE application_name='node-$Standby' AND state='streaming'") -eq '1' } 'standby streaming'
    $sql = "ALTER SYSTEM SET synchronous_standby_names = 'FIRST 1 (`"node-$Standby`")';"
    $sql | & docker compose --env-file infra/compose/.env -f infra/compose/compose.yaml exec -T "db-$Primary" psql -U erm -d erm -v ON_ERROR_STOP=1 | Out-Null
    if ($LASTEXITCODE) {throw 'Failed to configure synchronous replication'}
    Sql $Primary 'ALTER SYSTEM SET synchronous_commit = remote_apply' | Out-Null
    Sql $Primary 'SELECT pg_reload_conf()' | Out-Null
    Wait-Condition { (Sql $Primary "SELECT count(*) FROM pg_stat_replication WHERE application_name='node-$Standby' AND sync_state='sync'") -eq '1' } 'synchronous standby'
}
