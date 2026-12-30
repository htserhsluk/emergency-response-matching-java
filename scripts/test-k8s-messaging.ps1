. "$PSScriptRoot/k8s-common.ps1"
. "$PSScriptRoot/fixture-requests.ps1"
$api=$null;$coordinator=$null;$brokerStopped=$false
$tag=[Guid]::NewGuid().ToString('N')
try {
    $api=Start-KubeForward api 19080 8080
    $coordinator=Start-KubeForward coordinator 19081 8081
    $routes=Kube-Internal routes
    $workers=Kube get deployment matching -o 'jsonpath={.spec.replicas}'
    Kube scale deployment/matching --replicas=0
    Kube wait --for=delete pod -l service=matching --timeout=90s
    $requests=@()
    foreach($shard in 0..2) {
        $request=New-ShardRequest http://127.0.0.1:19080 $shard "messaging-$tag-$shard"
        $requests+=$request
        $primary=$routes[$shard].nodeId.Replace('node-','')
        $standby="$shard"+$(if($primary.EndsWith('a')){'b'}else{'a'})
        if((Kube-Sql $primary "SELECT count(*) FROM requests WHERE id='$($request.id)'") -ne '1'){throw 'Request missing from expected shard'}
        if((Kube-Sql $standby "SELECT count(*) FROM requests WHERE id='$($request.id)'") -ne '1'){throw 'Request missing from synchronous replica'}
        Kube-Wait { (Kube-Sql $primary "SELECT count(*) FROM outbox WHERE request_id='$($request.id)'") -eq '0' } 'confirmed outbox publication' 120
    }
    $resource=Invoke-RestMethod http://127.0.0.1:19080/resources -Method Post -Headers @{'Idempotency-Key'="resource-$tag"} -ContentType application/json -Body '{"type":"WATER","location":{"latitude":12.9,"longitude":77.6},"availability":true}' -TimeoutSec 8
    if($resource.status -ne 'AVAILABLE'){throw 'Resource registration failed'}
    # Stop only this project's broker, prove database acceptance, then recover it.
    Kube scale statefulset/broker --replicas=0
    $brokerStopped=$true
    Kube wait --for=delete pod/broker-0 --timeout=90s
    $outage=New-ShardRequest http://127.0.0.1:19080 0 "broker-outage-$tag"
    $primary=$routes[0].nodeId.Replace('node-','')
    if((Kube-Sql $primary "SELECT count(*) FROM outbox WHERE request_id='$($outage.id)'") -ne '1'){throw 'Broker outage lost the pending delivery'}
    Kube scale statefulset/broker --replicas=1
    Kube rollout status statefulset/broker --timeout=180s
    $brokerStopped=$false
    Kube-Wait { (Kube-Sql $primary "SELECT count(*) FROM outbox WHERE request_id='$($outage.id)'") -eq '0' } 'publication after broker recovery' 150
    Kube-Wait {
        $queues=(Kube exec broker-0 '--' rabbitmqctl -q list_queues name messages_ready --formatter json)|ConvertFrom-Json
        ($queues|Where-Object name -eq 'matching.work').messages_ready -ge 4
    } 'persistent queue after restart'
    Write-Output 'PASS: three shards, synchronous replicas, confirmed publication, broker outage recovery and durable queue.'
} finally {
    if($workers){Kube scale deployment/matching --replicas=$workers}
    if($brokerStopped){Kube scale statefulset/broker --replicas=1}
    foreach($p in @($api,$coordinator)){if($p -and !$p.HasExited){Stop-Process -Id $p.Id -ErrorAction SilentlyContinue}}
}
