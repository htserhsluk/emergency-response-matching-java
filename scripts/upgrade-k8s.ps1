. "$PSScriptRoot/k8s-common.ps1"
# Refresh the local image in running pods without changing any storage replica count.
$control=$null
try {
    $control=Start-KubeForward coordinator 19081 8081
    $routes=Kube-Internal routes
    if ($routes.Count -ne 3) {throw 'Incomplete routing table'}
    foreach ($shard in 0..2) {
        $primary=$routes[$shard].nodeId.Replace('node-','')
        if ($primary -notmatch "^${shard}[ab]$" -or (Kube-Sql $primary 'SELECT pg_is_in_recovery()') -ne 'f') {throw "Invalid primary on shard $shard"}
        if ((Kube-Sql $primary "SELECT count(*) FROM pg_stat_replication WHERE state='streaming' AND sync_state='sync'") -ne '1') {throw "Restore the pair on shard $shard before upgrading"}
    }
} finally {
    if ($control -and !$control.HasExited) {$control.Kill()}
}
Kube scale deployment/matching deployment/api deployment/coordinator --replicas=0
foreach ($role in 'matching','api','coordinator') {
    Kube wait --for=delete pod -l "service=$role" --timeout=120s
}
foreach ($node in '0a','0b','1a','1b','2a','2b') {
    Kube rollout restart "statefulset/node-$node"
    Kube rollout status "statefulset/node-$node" --timeout=180s
}
Kube apply -f infra/k8s/apps.yaml
Kube apply -f infra/k8s/matching.yaml
foreach ($role in 'coordinator','api','matching') {
    Kube scale "deployment/$role" --replicas=1
    Kube rollout status "deployment/$role" --timeout=180s
}
