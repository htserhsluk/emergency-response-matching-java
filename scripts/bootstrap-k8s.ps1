. "$PSScriptRoot/k8s-common.ps1"
# Initial installation only. Subsequent starts preserve saved StatefulSet replica counts.
$existing = & kubectl --context erm-java -n erm get pvc --ignore-not-found -o name
if ($LASTEXITCODE) {throw 'Cannot establish whether this cluster is initialized; refusing bootstrap'}
if ($existing) {throw 'Cluster already initialized; use upgrade-k8s.ps1 or inspect an interrupted initial installation'}
& kubectl --context erm-java create namespace erm --dry-run=client -o yaml | & kubectl --context erm-java apply -f -
if ($LASTEXITCODE){throw 'Namespace failed'}
& kubectl --context erm-java -n erm create secret generic erm-config --from-env-file=infra/compose/.env --dry-run=client -o yaml | & kubectl --context erm-java -n erm apply -f -
if ($LASTEXITCODE){throw 'Secret failed'}
& kubectl --context erm-java -n erm create configmap postgres-scripts --from-file=infra/postgres --dry-run=client -o yaml | & kubectl --context erm-java -n erm apply -f -
if ($LASTEXITCODE){throw 'Postgres config failed'}
Kube apply -f infra/k8s/storage.yaml
foreach ($i in 0..2){
    Kube scale "statefulset/node-${i}a" --replicas=1
    Kube rollout status "statefulset/node-${i}a" --timeout=600s
    Kube exec "node-${i}a-0" -c db '--' bash /config/replication-primary.sh
    Kube scale "statefulset/node-${i}b" --replicas=1
    Kube rollout status "statefulset/node-${i}b" --timeout=600s
    Kube-Sync "${i}a" "${i}b"
}
Kube apply -f infra/k8s/broker.yaml
Kube rollout status statefulset/broker --timeout=600s
Kube apply -f infra/k8s/apps.yaml
Kube rollout status deployment/coordinator --timeout=120s
Kube rollout status deployment/api --timeout=120s
Kube apply -f infra/k8s/matching.yaml
Kube rollout status deployment/matching --timeout=120s
Kube get 'pods,pvc'
Write-Output 'Kubernetes: three synchronous storage pairs and API/coordinator ready.'
