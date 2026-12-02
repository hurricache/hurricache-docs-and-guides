# Operations

## Prometheus metrics

- A node exports metrics on `cache_stat_port` (default 8080), path `/metrics`.
- Ready-made Grafana dashboards in [../dashboards](../dashboards) — auto-provisioned by the compose example, or import manually:
  - `fastcache-overview.json` — cluster overview (throughput, latency, memory, partitions)
  - `fastcache-scalars.json` — scalar operations, atomics and locks
  - `fastcache-containers.json` — container lifecycle, head/tail, positional/range and map/set operations
  - `fastcache-replication.json` — replication queue depth per target, sender/receiver throughput and errors
  - `fastcache-resp.json` — RESP connector operations by data family
  - `fastcache-client-api.json` — smart-client / relay calls by operation type
- The compose example brings up Prometheus + Grafana with the cluster:
  [../cluster-compose](../cluster-compose).

What to watch first:

| Metric | What it tells you |
|---|---|
| operation latencies (avg/p99 per operation) | hot-path degradation |
| cache size / key count | data growth, memory pressure |
| snapshot counters | frequency and duration of background flushes |
| per-operation error counters | client/type problems |
| license status | printed in the stdout statistics stream |
| `replication_queue_pending_commands{target}` (gauge) | Replication commands queued per peer node. Growth = replica falling behind or unreachable; the main replication-lag alert |
| `cache_partition_last_snapshot_ts{partition}` (gauge) | Timestamp (epoch ms) of the partition's last snapshot. Lagging behind wall clock under active writes = snapshots can't keep up |

A partition snapshot is stamped **at the start** of serialization, so
`cache_partition_last_snapshot_ts` also defines the watermark for incremental migration
(in development): when a node recovers, only keys changed after this time will be
transferred.

### Verify the Compose metrics

Use a disposable copy of the repository that includes `cluster-compose/`, `dashboards/`,
and `grafana/`. The demo rewrites `cluster-compose/configs/` at startup. It uses host
networking and fixed container names, so run one copy at a time with the required ports
available. Keep LF line endings in `entrypoint.sh`. See the
[Docker host networking requirements](https://docs.docker.com/engine/network/drivers/host/#platform-support).

In the copy's `cluster-compose/` directory, save the following as `.env.ops`. These
settings use loopback addresses and 32 partitions per node. The first node's
gRPC port is `55000`, leaving the Getting Started port `50000` available.
The image override works on CPUs without AVX-512. On a host with AVX-512,
you can omit `HURRICACHE_CLUSTER_IMAGE` to use the Compose default,
`alexaborisov/fastcache:26.48`.

```dotenv
NODE0_IP=127.0.0.1
NODE1_IP=127.0.0.1
NODE2_IP=127.0.0.1
NODE0_CACHE_PORT=55000
CLUSTER_PARTITIONS=32
HURRICACHE_CLUSTER_IMAGE=alexaborisov/fastcache-noavx512:26.48
```

```sh
docker compose --env-file .env.ops -p hurricache-ops-check config --quiet
docker compose --env-file .env.ops -p hurricache-ops-check up -d
docker compose --env-file .env.ops -p hurricache-ops-check logs --follow fastcache-node-0 fastcache-node-1 fastcache-node-2
```

Once all three nodes log `FastCache Server started`, press Ctrl+C to exit the log
view, then run the checks from inside the Prometheus container.

```sh
docker compose --env-file .env.ops -p hurricache-ops-check exec -T prometheus wget -qO- http://127.0.0.1:8080/metrics
docker compose --env-file .env.ops -p hurricache-ops-check exec -T prometheus wget -qO- http://127.0.0.1:8081/metrics
docker compose --env-file .env.ops -p hurricache-ops-check exec -T prometheus wget -qO- http://127.0.0.1:8082/metrics
docker compose --env-file .env.ops -p hurricache-ops-check exec -T prometheus wget -qO- 'http://127.0.0.1:9090/api/v1/query?query=up%7Bjob%3D%22fastcache%22%7D'
```

Each `/metrics` request should print Prometheus metrics. The last command queries
`up{job="fastcache"}`. Expect one result for each port, with `"1"` as the second
element of each `value` array. If an instance shows `"0"` or is missing, wait for
another five-second scrape and check the node's logs if the result persists.

Stop the disposable stack when finished.

```sh
docker compose --env-file .env.ops -p hurricache-ops-check down
```

## Snapshots

- `snapshot_interval_sec` controls how often snapshots are checked (default 300 s).
  `snapshot_change_threshold` sets the per-partition change threshold (default 1000).
- Snapshots are background-only — they do not affect the request hot path.
- Files are written to `storage_directory`; on restart a node restores its data from them.

### Verify snapshot recovery

From the repository root, start a disposable standalone node. It checks every five
seconds, uses a one-change threshold, and stores snapshots in a dedicated Docker
volume. See the [snapshot check config](snapshot-check.yaml).

Use a fresh container and volume for the exercise. If the names below are in use,
pick unused names and substitute them throughout.

```sh
docker run -d --name hurricache-snapshot-check -v "${PWD}/operations/snapshot-check.yaml:/app/cache-config.yaml:ro" -v hurricache-snapshot-check-data:/snapshots alexaborisov/fastcache-standalone-noavx512:latest
docker run --rm --network container:hurricache-snapshot-check redis:7-alpine redis-cli PING
```

Repeat `PING` until it returns `PONG`. Write a marker and wait until the second
command lists a nonempty snapshot file.

```sh
docker run --rm --network container:hurricache-snapshot-check redis:7-alpine redis-cli SET ops:snapshot-check restored-from-snapshot
docker exec hurricache-snapshot-check find /snapshots -type f -size +0
```

The write should return `OK`. After a snapshot file appears, restart the node.
Wait for `PING` to return `PONG` again, then read the marker.

```sh
docker restart hurricache-snapshot-check
docker run --rm --network container:hurricache-snapshot-check redis:7-alpine redis-cli PING
docker run --rm --network container:hurricache-snapshot-check redis:7-alpine redis-cli --raw GET ops:snapshot-check
```

The read should print `restored-from-snapshot`. Remove the exercise container
and its dedicated volume when finished.

```sh
docker rm -f hurricache-snapshot-check
docker volume rm hurricache-snapshot-check-data
```

## Cluster operations

- Adding a node is one coordinator API call (automatable over HTTP).
- Hot node replacement: data is copied inside the cluster.
- A 30–120 s stability window absorbs short restarts without false migrations — p99 stays
  steady during deploys.
- A three-node cluster comes up in under a minute.

## CPU pinning

- The `cpu_pinning` config section: explicit core lists per thread group —
  `cache_workers_cpu_ids`, `replication_server_workers_cpu_ids`,
  `replication_client_workers_cpu_ids`, `redis_proxy_workers_cpu_ids` and
  `defer_deleter_cpu_id`. Cores are given as a comma-separated string (`"0,1,2"`)
  or a YAML list; an empty list means no pinning; more threads than cores wraps
  around round-robin. See `server-config/server_config_en.md` for details.
- **`HURRICACHE_WORKER_CORES`** (env, e.g. `HURRICACHE_WORKER_CORES=1,2,3`):
  pins the **internal gRPC event-engine worker threads** (library threads) to the listed
  cores. The server prints a confirmation on startup. Use it to separate the gRPC network
  stack from the cache worker threads.

## Licensing

- Without a license file, community limits apply: up to 3 nodes, 1024 partitions,
  2 worker threads per node.
- A license is an Ed25519-signed YAML file bound to the cluster config fingerprint;
  it is verified at startup, no license server is needed.
- After expiry there is a 30-day soft period with the same limits, then a fall back to
  community limits. No sudden shutdowns.
- Format details: `doc/licensing.md` in the server repository.
