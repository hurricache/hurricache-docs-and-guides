# HurriCache recipes — Java (Spring Boot) examples

Runnable Java implementations of all 28 recipes from the
[patterns-and-recipes catalog](../README.md), mirroring the Python
([`examples/python/`](../python)) and Go ([`examples/go/`](../go)) versions.

The examples are a Spring Boot application built on
[`hurricache-spring-boot-starter`](https://github.com/hurricache/hurricache-java-sdk) —
the client is autoconfigured by the starter and injected into the runner as a bean.

## Build

Requires JDK 24. The starter comes from [JitPack](https://jitpack.io) — the pom
shows exactly how to consume it from the git tag (no local install):

```xml
<repository>
    <id>jitpack.io</id>
    <url>https://jitpack.io</url>
</repository>
```

```xml
<dependency>
    <groupId>com.github.hurricache.hurricache-java-sdk</groupId>
    <artifactId>hurricache-spring-boot-starter</artifactId>
    <version>hurricache-sdk-26.48</version>
</dependency>
```

```bash
mvn -q compile
```

## Run

```bash
# all 28 recipes sequentially
mvn spring-boot:run -Dspring-boot.run.arguments="all"

# a single recipe
mvn spring-boot:run -Dspring-boot.run.arguments="payment-state-machine"
```

Recipe ids match the catalog: `payment-state-machine`, `hierarchical-balance`,
`quota-escrow`, `rate-limiter`, `inventory-reservation`, `delayed-task-scheduler`,
`priority-work-distribution`, `leaderboards`, `distributed-fsm`,
`session-registry`, `usage-aggregation`, `idempotency-keys`, `job-scheduler`,
`worker-registry`, `task-claiming`, `frequency-capping`, `bidding-state`,
`service-discovery`, `configuration-state`, `tenant-resource-allocation`,
`per-key-ownership`, `multi-service-isolation`, `session-ownership`,
`tenant-write-protection`, `service-owned-counters`, `workflow-step-ownership`,
`protected-configuration`, `state-partitioning`.

## Configuration

The same env contract as `clients/python/hc.py`, via Spring relaxed binding
(`application.yml` defaults are for a local standalone node):

| Env | Property | Default | Meaning |
|---|---|---|---|
| `HURRICACHE_MODE` | `hurricache.mode` | `standalone` | `standalone` or `smart` (cluster) |
| `HURRICACHE_ENDPOINT` | `hurricache.endpoint` | `127.0.0.1:40000` | standalone server address |
| `HURRICACHE_COORDINATORS` | `hurricache.coordinators` | `127.0.0.1:51000` | comma-separated coordinator endpoints (smart mode) |
| `HURRICACHE_TLS_ENABLED` | `hurricache.tls.enabled` | `false` | enable TLS |
| `HURRICACHE_TLS_CA_FILE` | `hurricache.tls.ca-file` | — | root CA PEM |
| `HURRICACHE_TLS_CERT_FILE` | `hurricache.tls.cert-file` | — | client certificate PEM (mTLS) |
| `HURRICACHE_TLS_KEY_FILE` | `hurricache.tls.key-file` | — | client key PEM (mTLS) |
| `HURRICACHE_TLS_SERVER_NAME` | `hurricache.tls.server-name` | — | SNI/authority override |

Each recipe asserts its invariant and prints `INVARIANT OK` at the end —
any failure stops the runner with an assertion error.
