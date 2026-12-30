# Emergency Response Matching · Java

A local distributed-systems lab for matching urgent requests to available resources. Java 21 and Spring Boot serve a Leaflet dashboard, route requests across three replicated PostgreSQL shards and process assignments through RabbitMQ.

[Installation and recovery](docs/deploy.md) · [HTTP API](docs/api.md) · [Viva walkthrough](docs/viva.md)

## Try it

Follow the [first install](docs/deploy.md#first-install) once. For an existing Java installation, start Docker Desktop and run these commands in PowerShell.

```powershell
minikube start -p erm-java --keep-context
kubectl --context erm-java -n erm port-forward service/api 19080:8080
```

Open [localhost:19080](http://localhost:19080/). Register WATER at 15, 76. Request WATER at 14, 75.5. If this is the only eligible supply, tracking shows the assignment after the expanding search reaches it. Check the directory's allocation history, mark the notification read and complete the request. The resource stays allocated. For an offline demo use [the tile-free view](http://localhost:19080/?tiles=off).

Press Ctrl+C in the forwarding terminal and run `minikube stop -p erm-java` to preserve the lab for next time.

## How an assignment works

One Maven artifact runs in four roles selected by `ROLE`. Each has its own process, network identity and lifecycle.

1. **API** serves the dashboard and forwards public operations to the coordinator. Only the gateway adds the internal secret. The browser supplies a unique operation key for each change.
2. **Coordinator** hashes the entity ID to choose a shard and uses JDBC to contact its active primary. A transaction stores the request, original operation response and outbox entry. RabbitMQ downtime leaves the entry available for publication.
3. **Matching workers** consume persistent messages from `matching.work`. A worker invokes a bounded matching operation on the coordinator and acknowledges on success. The coordinator owns cross-shard decisions and runs the matching SQL. Parallel consumers can process different requests concurrently.
4. **Storage agents** colocated with PostgreSQL report role, reachability and WAL position. Routes require a fresh primary heartbeat. With paired replication, a successful write waits for replay on the standby.

### Guarantees and limits

- The hash uses the first eight bytes of SHA-256 of the ID text, unsigned big-endian, modulo three. Each primary has a physical standby. Routing changes use an expected version and a persistent control file.
- Delivery is at least once. Publisher confirmations and mandatory routing protect the outbox. Reconciliation retries stalled work. When the request shard is reachable, failed matching attempts persist delays of 2, 4, 8, 16, 32, 60 and 60 seconds. The eighth failure pauses the request and routes the event to `matching.dlq`. Malformed jobs go there directly. If the request shard is unreachable, the worker requeues the delivery. Old generations and completed assignments are safe to replay.
- Each search starts at zero, then expands through 1, 5, 10, 25, 50, 100, 250, 500, 1,000, 2,500 and 4,000 km. All three shards must answer. The nearest available same-type resource wins, with ascending ID breaking ties. A missing shard interrupts work. Only a complete search can mark a request unmatched.
- A committed request intent identifies the resource before its row is locked and allocated. If the resource commits first and the caller loses the acknowledgement, recovery checks the same owner. Finalization atomically writes the request and inbox notice. This is a recoverable sequence of local transactions. Intermediate states are visible.
- Promotion needs an operator, fencing and WAL checks. Normal writes may block during standby loss. Explicit single-copy service during recovery carries a risk of data loss on a second failure. One coordinator, one broker and one Minikube host remain failure domains.
- The dashboard has a shared demonstration inbox and no end-user authentication. Keep the lab local and use fictional data. External map tiles depend on the provider. Matching runs independently of tiles.
- The dashboard, Leaflet assets and operational scripts derive from the [Go project](https://github.com/htserhsluk/emergency-response-matching). This edition uses a separate schema, cluster, ports and volumes. Never point it at the Go data directory. There is no automatic import of historical Go records.

## Verification

```powershell
mvn clean verify
node --test --test-concurrency=1 src/test/web/*test.cjs
python -B -m unittest discover -s scripts
```

For database integration tests, set `ERM_TEST_JDBC`, `ERM_TEST_USER` and `ERM_TEST_PASSWORD` for a disposable PostgreSQL database before Maven. The tests create and remove unique schemas and skip without a JDBC URL. CI supplies a temporary PostgreSQL instance. For live replication, messaging and fault injection, follow [the operator checks](docs/deploy.md#checks-and-demonstrations).
