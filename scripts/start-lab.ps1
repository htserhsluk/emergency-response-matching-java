. "$PSScriptRoot/lab-common.ps1"
& docker build -t erm-java:local .
if ($LASTEXITCODE) {throw 'Build failed'}
# Compose runs with fixed primaries. Use Kubernetes for promotion and rejoin.
foreach ($i in 0..2) {
    $primary="${i}a"
    Compose up -d --wait "db-$primary"
    if ((Sql $primary 'SELECT pg_is_in_recovery()') -ne 'f') {throw 'Expected a primary; inspect recovery state'}
    Compose exec -T "db-$primary" bash /config/replication-primary.sh
}
foreach ($i in 0..2) {
    $primary="${i}a"
    $standby="${i}b"
    # A stale former primary must be rebuilt while fenced, never restarted by this helper.
    $volume="erm-java_db-$standby"
    & docker volume inspect $volume *> $null
    if ($LASTEXITCODE -eq 0) {
        & docker run --rm -v "${volume}:/target:ro" alpine:3.22@sha256:49340b346798875b5592e5d420241f2f9cfba5f47e62ebb1446a1b34734e898f sh -c 'test ! -s /target/PG_VERSION || test -f /target/standby.signal'
        if ($LASTEXITCODE) {throw "Former primary $standby is fenced; inspect the volume before startup"}
    }
    Compose up -d --wait "db-$standby"
    if ((Sql $standby 'SELECT pg_is_in_recovery()') -ne 't') {throw 'Expected standby role'}
    Enable-Sync $primary $standby
}
Compose up -d node-0a node-0b node-1a node-1b node-2a node-2b coordinator broker api matching
Wait-Condition {try {(Invoke-WebRequest http://127.0.0.1:19080/health/ready -TimeoutSec 3).StatusCode -eq 200} catch {$false}} 'all shard routes ready'
Write-Output 'Three synchronous pairs and request/resource services ready.'
