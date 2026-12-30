. "$PSScriptRoot/k8s-common.ps1"
# One intentionally invalid job on the local lab. Do not consume existing dead letters.
$base='http://127.0.0.1:19672/api'
$entry=Get-Content infra/compose/.env | Where-Object {$_ -like 'ERM_BROKER_PASSWORD=*'}
if (!$entry) {throw 'Missing local RabbitMQ settings'}
$token=[Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("erm:"+$entry.Split('=',2)[1]))
$headers=@{Authorization="Basic $token"}
New-Item -ItemType Directory -Force .local | Out-Null
$proc=Start-Process (Get-Command kubectl).Source -ArgumentList @('--context','erm-java','-n','erm','port-forward','service/broker','19672:15672') -WindowStyle Hidden -PassThru -RedirectStandardOutput .local/broker-forward.log -RedirectStandardError .local/broker-forward.err
try {
    Kube-Wait {
        if ($proc.HasExited){throw 'Broker tunnel failed'}
        if (!(Select-String -Path .local/broker-forward.log -Pattern 'Forwarding from 127.0.0.1:19672')){return $false}
        try { (Invoke-RestMethod "$base/queues/%2F/matching.dlq" -Headers $headers -TimeoutSec 5).name -eq 'matching.dlq' }
        catch { return $false }
    } 'dead-letter queue'
    $before=(Invoke-RestMethod "$base/queues/%2F/matching.dlq" -Headers $headers).messages_ready
    $payload=@{properties=@{delivery_mode=2};routing_key='matching.work';payload='{"unexpected":true}';payload_encoding='string'}|ConvertTo-Json -Compress
    $result=Invoke-RestMethod "$base/exchanges/%2F/amq.default/publish" -Headers $headers -Method Post -Body $payload -ContentType application/json
    if (!$result.routed) {throw 'Message did not reach the work queue'}
    Kube-Wait { (Invoke-RestMethod "$base/queues/%2F/matching.dlq" -Headers $headers -TimeoutSec 5).messages_ready -gt $before } 'malformed job quarantined'
    Write-Output 'PASS: malformed job reached matching.dlq without blocking work.'
} finally {
    if (!$proc.HasExited){$proc.Kill()}
}
