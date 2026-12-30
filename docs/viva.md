# Nine demonstrations

Start with the Java cluster running. Open the dashboard once for steps 1–3. Use fresh test data. Close the port-forward with Ctrl+C before the scripts. The scripts open their own tunnels and retain their records.

| Item | What to do | Evidence and explanation |
|---|---|---|
| 1. Create and retrieve | Submit a MEDICINE request and copy its ID into tracking. | The POST returns 201 before processing finishes. GET reads its durable status. |
| 2. Register | Select the same coordinates and register MEDICINE. | The resource ID identifies a specific supply. Availability controls eligibility. |
| 3. Match | Watch tracking and open allocation history. | The worker processes an event. The resource owner and assigned resource ID agree. If other supply exists, compare using unique coordinates. |
| 4. Distribution | Run `./scripts/test-k8s-distribution.ps1`. | Each key maps to one shard. Both members have the same request. The other four nodes have none for that ID. |
| 5. Async work | Run `./scripts/test-k8s-matching.ps1` once for 5, 8 and 9. | Zero workers leave messages ready in RabbitMQ. Restarting consumers drains the queue and saves assignments. |
| 6. Storage failure | Run `./scripts/test-k8s-recovery.ps1 -Shard 0` once for 6 and 7. | The script records a request, fences the current primary and promotes its caught-up standby. A second write succeeds in explicit single-copy mode. |
| 7. Node recovery | Continue watching the same run. | A Job rebuilds the old primary as standby. The test reads both request IDs on that replica, restores synchronous operation and verifies the API. |
| 8. Kubernetes recovery | In the matching run, point to worker deletion and replacement. | A Deployment recreates a pod with a different UID. This is automatic. Database promotion is controlled separately. |
| 9. Scaling | In the matching run, show one worker becoming two. | Each has a separate consumer. Row locks, persistent intents and ownership protect against duplicate allocation. |

In a second PowerShell window use `kubectl --context erm-java -n erm get pods -w`. Before and after recovery inspect the role of both nodes.

```powershell
foreach ($side in 'a','b') {
    Write-Host "Node 0$side"
    kubectl --context erm-java -n erm exec "node-0$side-0" -c db -- psql -U erm -d erm -Atc "SELECT pg_is_in_recovery();"
}
```

False means primary, true means standby. The promoted node remains primary. A restart of the coordinator must retain that choice.

## Where to look in the Java code

- Application selects the role. Gateway exposes the dashboard and public endpoints. Commands validates input and stores operation results.
- Util derives a deterministic entity ID from the operation and key. It hashes the ID again to determine the shard.
- Storage sends heartbeats every 1.5 seconds after the previous call finishes. Cluster rejects stale sequences, rejects heartbeats from retired boots and stops using observations older than nine seconds.
- Events writes the outbox in the request transaction. A publisher sends messages with confirmations. The worker submits a generation to Workflow. Duplicate delivery cannot replace an existing assignment.
- Workflow saves intent before attempting reservation. Reconciliation retries incomplete work and reopens exhausted searches when eligible resources appear.
- Views and ResourceQuery merge filtered shard results. The map visualizes saved records. The server computes distances.

Only use the failure scripts on the dedicated Java lab. A successful demonstration ends with three synchronous pairs. If interrupted, inspect roles and saved routes before taking recovery actions.
