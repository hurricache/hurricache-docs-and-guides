# Rehearse a Redis migration to HurriCache

Copy a small dataset through HurriCache's Redis-compatible endpoint, verify
the copy, then switch the same read-only client to HurriCache and back.
The rehearsal uses Docker with Compose. The servers have no published host ports.
[Compose file](compose.yaml) · [Migration client](rehearsal/migrate.py)

## 1. Start the demo

Run all commands from this repository's root. The client image installs
`redis-py` when you build it.

```sh
docker compose -f migration/compose.yaml up -d redis cache
docker compose -f migration/compose.yaml build client
docker compose -f migration/compose.yaml logs --follow cache
```

Wait for `FastCache Server started`, then press Ctrl+C to exit the log view.
Both checks below should print `PONG`.

```sh
docker compose -f migration/compose.yaml exec -T redis redis-cli -h redis -e PING
docker compose -f migration/compose.yaml exec -T redis redis-cli -h cache -e PING
```

## 2. Seed Redis and copy the keys

```sh
docker compose -f migration/compose.yaml run --rm -T client seed
docker compose -f migration/compose.yaml run --rm -T client read redis
```

| Redis key | Type and value | Expiration |
|---|---|---|
| `migration:banner` | String `Welcome` | Persistent |
| `migration:session` | String `active` | Five minutes from seeding |
| `migration:profile` | Hash with `name=Ada` and `plan=basic` | Persistent |
| `migration:expired` | String seeded with a deadline in the past | Already expired |

Pause source writes after seeding and leave them paused through the cutover
and rollback rehearsal. Redis serves the demo client's reads until verification passes.

```sh
docker compose -f migration/compose.yaml run --rm -T client copy
```

Expect three `Copied` lines and `Skipped migration:expired: absent or expired`.
The client reads the Redis expiration deadline with `PEXPIRETIME` and uses
`SET … PXAT` on HurriCache to preserve it. If the session has already expired
when the client copies it, expect it to be skipped as well.
[Redis PEXPIRETIME reference](https://redis.io/docs/latest/commands/pexpiretime/)

The sample keys must be absent from the destination before copying. After a failed copy
or to repeat the rehearsal from scratch, run the cleanup command below and
start the demo again.

## 3. Verify, switch reads, and rehearse rollback

```sh
docker compose -f migration/compose.yaml run --rm -T client verify
```

Continue after `Verification passed.` The client checks key types and values,
including all hash fields. `PTTL` should return `-1` for the persistent keys
and `-2` for the expired key on both servers. While the session is live,
both servers should report a positive remaining TTL. The check allows up to
one second of difference between the two samples.

Switch the read-only client to HurriCache, then switch it back to Redis.

```sh
docker compose -f migration/compose.yaml run --rm -T client read cache
docker compose -f migration/compose.yaml run --rm -T client read redis
```

The output starts with `Reading from cache:6379` and `Reading from redis:6379`,
respectively. Both reads show the same dataset as long as the session has the
same expiration state at both reads. Keep Redis available through the
rollback window. If writes have resumed on HurriCache, reconcile those
changes in Redis before sending traffic back, including deletions and TTL changes.

## 4. Clean up

Remove the demo containers and their volumes.

```sh
docker compose -f migration/compose.yaml down --volumes
```
