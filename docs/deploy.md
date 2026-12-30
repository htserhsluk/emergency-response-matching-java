# Running the Java lab

Use PowerShell 7.4 or later on Windows, JDK 21, Maven, Docker Desktop in Linux container mode, Minikube with its Docker driver, kubectl and the OpenSSH client. Run commands from this repository root. A single Minikube node simulates storage failures and cannot protect against host loss. Allow at least 6 GiB for the node and space for nine 2 GiB volume claims plus images and snapshots.

## First install

```powershell
mvn clean package
./scripts/init-env.ps1
minikube start -p erm-java --driver=docker --cpus=4 --memory=6144 --keep-context
docker build -t erm-java:local .
minikube -p erm-java image load erm-java:local --overwrite=true
./scripts/bootstrap-k8s.ps1
./scripts/open-dashboard.ps1
```

Open [the dashboard](http://127.0.0.1:19080/). Ctrl+C closes the tunnel. The tunnel uses the Minikube container's SSH port and verified host key to reach the API Service even during API pod replacement. For a simple single-pod connection, use `kubectl --context erm-java -n erm port-forward service/api 19080:8080`.

The setup creates fresh random credentials in ignored `infra/compose/.env`. Retain this file with the installation. Regenerating it would break access to existing databases and RabbitMQ. The Docker build copies only the packaged JAR. The same image starts as API (8080), coordinator (8081), storage agent (8082) or matching worker (8083) according to `ROLE`.

The bootstrap script refuses existing claims. It creates three PostGIS primaries, builds their standbys with physical base backups, waits for synchronous streaming and enables `remote_apply`. Only then does it start the broker and the applications. The coordinator maintains routes on `coordinator-control` at `/control/routes.json`, connects through the internal `db-0a` through `db-2b` services on 5432 and initializes schema on active primaries. No separate schema job is required. The API Service uses liveness to allow healthy-shard traffic during a partial outage.

## Checks and demonstrations

Close any dashboard tunnel before these scripts. Run one at a time on a disposable lab with no external traffic. They use ports 19080 and 19081, create persistent records, interrupt services and may change the active primary. Recovery tests discover the current primary automatically. A completed promotion keeps the new primary in place.

```powershell
./scripts/test-k8s-public-api.ps1
./scripts/test-k8s-dashboard.ps1
./scripts/test-k8s-dead-letter.ps1
./scripts/test-k8s-distribution.ps1
./scripts/test-k8s-matching.ps1
./scripts/test-k8s-messaging.ps1
./scripts/test-k8s-partial-availability.ps1
./scripts/test-k8s-recovery.ps1 -Shard 0
./scripts/test-k8s-recovery.ps1 -Shard 1 -TestInterruptedRejoin
./scripts/test-k8s-inbox-recovery.ps1
./scripts/test-k8s-failure-matrix.ps1
```

The dead-letter test adds one malformed message to the local broker and leaves its copy in the dead-letter queue. Distribution checks duplicate submission and both copies of each shard. Matching checks queue buildup with zero consumers, scaling to two workers, worker replacement, broker and coordinator restarts, unique allocation and completion. Messaging inspects pending outbox rows while RabbitMQ is down and checks the restored queue. The failure matrix deliberately disables synchronous replication temporarily and pauses replay to exercise promotion refusal.

Offline checks need no running cluster.

```powershell
./scripts/test-manifests.ps1
./scripts/test-bootstrap-guard.ps1
./scripts/test-recovery-journal.ps1
./scripts/test-k8s-rejoin-retry.ps1
python -B -m unittest discover -s scripts
```

For a measured run, start the dashboard tunnel and run `python scripts/workload.py --count 30 --concurrency 5` in another terminal. The report goes to `.local/workload.json`. This workload adds resources and requests each time.

## Recovery procedure

Stop client writes before planned promotion. The failover helper requires a reachable old primary to establish a WAL checkpoint before fencing unless resuming from a saved journal. Preserve `.local/recovery` and the archive claim. Check the active route before selecting a side. This example assumes shard 0 is active on node-0a.

```powershell
. ./scripts/k8s-common.ps1
$control = Start-KubeForward coordinator 19081 8081
try {
    $route = (Kube-Internal routes)[0]
    if ($route.nodeId -ne 'node-0a') {throw 'Unexpected source'}
    ./scripts/k8s-failover.ps1 -Shard 0 -From a
    ./scripts/k8s-rejoin.ps1 -Shard 0 -Target a
} finally {
    if (!$control.HasExited) {$control.Kill()}
}
```

The failover helper records the database identity and flush LSN, scales the old controller to zero, waits for its pod to disappear and checks replay before promotion. It waits for the old heartbeat to expire and updates the route using the expected version. Writes have one copy until rejoin finishes. Rejoin checks the fenced PVC identity, archives the old data, installs a new base backup and restores synchronous replication. A failed rejoin can be retried with the same target while the controller is still stopped. Inspect the recovery job and route first. Never manually start a former primary or recreate the route volume to repair a failed promotion.

## Restart and update

```powershell
minikube stop -p erm-java
minikube start -p erm-java --keep-context
kubectl --context erm-java -n erm get pods,pvc
```

A normal restart preserves the volumes and replica counts. For an application update, package and rebuild the image as above, then run `./scripts/upgrade-k8s.ps1` during a maintenance window. It checks for three synchronous pairs before restarting pods. It resets application replicas to one, preserves storage counts and leaves the existing database configuration and secrets in place. Do not reapply the storage manifest to a running installation. Its initial replica counts are zero.

## Compose option

Use separate Compose volumes with fixed A primaries for local development. Stop any tunnel using 19080 or 19081 first. After packaging and creating the environment file once, run `./scripts/start-lab.ps1`. The helper builds the local image and configures replication before starting the applications. Use [the dashboard](http://127.0.0.1:19080/) directly. The coordinator is bound to loopback on 19081. Stop with `docker compose --env-file infra/compose/.env -f infra/compose/compose.yaml down`. Keep the volumes. Use the Minikube setup for the Kubernetes demonstrations and promotion tools.
