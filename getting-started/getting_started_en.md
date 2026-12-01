# Getting Started: HurriCache in 5 minutes

Path: start a standalone node → connect the Java client → first write, read and CAS.

You need Docker, JDK 16 or newer, and Maven. Install the
[HurriCache Java client](https://github.com/hurricache/hurricache-java-client) by running
`mvn install -DskipTests` from its checkout. The quickstart uses the resulting
`com.hurricache:hurricache-client:1.0-SNAPSHOT` in your local Maven repository.

## 1. Start a node

```bash
docker run -d --name hurricache-dev \
  -p 127.0.0.1:50000:50000 \
  alexaborisov/fastcache-standalone-noavx512:latest
```

The gRPC API listens on `127.0.0.1:50000`. No config needed — a default one is baked
into the image (1024 partitions, RESP connector on 6379, snapshots enabled).

Check `docker logs hurricache-dev` and wait for `FastCache Server started`
before running the example.

## 2. Run the Java quickstart

From the root of this repository, build and run
[Quickstart.java](java/src/main/java/com/hurricache/examples/Quickstart.java).

```bash
mvn -f getting-started/java/pom.xml compile exec:java
```

The program connects to `127.0.0.1:50000` by default. Set `HURRICACHE_HOST`
or `HURRICACHE_PORT` to connect to a different standalone endpoint.

The example waits for each asynchronous call with `.get()` so you can follow the
operations in order. A successful run prints the following results.

- `Read int64: 1` after creating and reading a typed scalar.
- `After increment: 2` and `After CAS: 10` after two atomic updates.
- `First queued job: job-1` after enqueuing two items and popping the head.
- `Remaining data TTL:` followed by a value between 1 and 300,000 ms.

Each run uses its own key prefix and creates keys with a five-minute data TTL.

## 3. Try snapshot recovery

Snapshots are enabled by default in the standalone image. To check recovery,
create a separate key without a TTL, wait for a snapshot, then run
`docker restart hurricache-dev` and read the same key. See the
[snapshot guide](../operations/operations_en.md#snapshots) for the snapshot interval.

## Next steps

- Data types and their APIs: [../datatypes](../datatypes/README.md)
- Redis command mapping: [../redis-mapping](../redis-mapping/README.md)
- A 3-container cluster: [../cluster-compose](../cluster-compose)
