. "$PSScriptRoot/k8s-common.ps1"
. "$PSScriptRoot/fixture-requests.ps1"
$api=$null
$control=$null
try {
    $api=Start-KubeForward api 19080 8080
    $control=Start-KubeForward coordinator 19081 8081
    $routes=Kube-Internal routes
    $tag=[Guid]::NewGuid().ToString('N')
    foreach ($shard in 0..2) {
        $created=New-ShardRequest http://127.0.0.1:19080 $shard "$tag-$shard"
        $same=New-ShardRequest http://127.0.0.1:19080 $shard "$tag-$shard"
        if ($created.id -notmatch '^[a-f0-9]{32}$' -or $same.id -ne $created.id) {throw 'Unstable request identity'}
        foreach ($node in '0a','0b','1a','1b','2a','2b') {
            $expected=if ($node.StartsWith([string]$shard)) {'1'} else {'0'}
            $count=Kube-Sql $node "SELECT count(*) FROM requests WHERE id='$($created.id)'"
            if ($count -ne $expected) {throw "Expected $expected row(s) on $node, found $count"}
        }
        $primary=$routes[$shard].nodeId.Replace('node-','')
        if ($primary -notmatch "^${shard}[ab]$" -or (Kube-Sql $primary 'SELECT pg_is_in_recovery()') -ne 'f'){throw "Invalid primary for shard $shard"}
        if ((Kube-Sql $primary 'SHOW synchronous_commit') -ne 'remote_apply'){throw 'Remote apply disabled'}
        Write-Output "PASS shard $shard, primary $primary, one row on each copy, request $($created.id)"
    }
} finally {
    foreach ($p in @($api,$control)) {if ($p -and !$p.HasExited) {$p.Kill()}}
}
