# Key Ownership by clientid: phase 4 preamble

Phase 4 (recipes 21–28) is built on key ownership by `clientid`. This file is
the single description of the semantics that all phase 4 recipes refer to.

## What key ownership is

Every key carries an atomic lock structure: an owner (`lockedBy`, 30 bits — up
to 2^30 client ids), a lock type, and an expiry time. A client appoints itself
the owner with `lock(key, lock_type, duration, client_id)`; while the lock is
active, other clients' rights on the key are restricted per the table below.
The `client_id` is passed with every key operation and must be non-zero: zero
can never be an owner.

Important: `client_id` is a **logical identifier in the request**, not bound
to the transport connection or session. The lock belongs to the identifier,
not to a TCP connection: one client (application) may work under its id
through many connections and threads, and a connection drop by itself does not
release the lock — it lives until `duration` or `unlock`.

Lock types (observed access matrix):

| Type | Owner | Other clients |
|------|-------|---------------|
| `READ_LOCK` | read only (even the owner cannot write) | read only |
| `WRITE_LOCK` | read + write | read only (writes get PermissionDenied) |
| `GLOBAL` | read + write | nothing (PermissionDenied on both read and write) |
| no lock | — | full access for everyone |

Mechanism properties:

- **Acquire**: `lock` on a free/expired key succeeds; on somebody else's
  active lock it returns `CANT_LOCK` (a normal outcome, not an error). The
  owner may extend its own lock with a repeated `lock` (re-lock).
- **Expiry**: a lock lives `duration` seconds and expires by itself — a dead
  owner does not hold the key forever. Long-term ownership = periodic re-lock.
  The client computes the absolute expiry moment (epoch seconds) at `lock`
  time, and the server compares it against its own clock; without `duration`
  the lock is perpetual (do not use that in regular flows).
- **Release**: `unlock` is allowed only to the owner or the system id
  (`SYSTEM_ADMIN_ID = 0x3FFFFFFF`, which always has full access).
- **Missing key**: `lock` returns `NOT_FOUND` — create the key first.
- **Access denial**: a write with a foreign `client_id` on a locked key gets
  `PermissionDeniedError` (Python) / `codes.PermissionDenied` (Go);
  under GLOBAL, reads too. Under WRITE_LOCK, foreign reads are allowed.

## Three coordination mechanisms — when to use which

| | CAS | Locks (READ/WRITE/GLOBAL) | Key Ownership (clientid) |
|---|---|---|---|
| What it gives | protection from concurrent modification of one value | coordination of key access over time | control of a specific client's right to modify the key |
| Who "wins" | whoever's expected value matched | the first to acquire (or the extending owner) | the holder of the active lock |
| Duration | one operation | duration + extension | duration + extension |
| Refusal | value mismatch (retry) | `CANT_LOCK` / `PermissionDenied` | `PermissionDenied` for foreign writes |
| Typical use | counters, versions, FSMs | critical sections, multi-key read-write | service/tenant isolation, ownership handover |

CAS answers "did the value change since I read it", a lock answers "who may
touch the key right now", ownership answers "which client is allowed to
modify this key at all". Ownership is implemented on top of client_id locks:
the "owner" is the client holding a WRITE/GLOBAL lock.

## Important disclaimer: this is not an ACL or a security system

Key Ownership is **not** an access control system and not a security
mechanism:

- `client_id` is just a number the client itself supplies in the request; the
  engine does not authenticate clients and does not check whether they may use
  a given id. Any client may claim any id. The identifier is not bound to a
  connection: anyone can present a foreign id from any connection, and the
  engine cannot tell.
- The mechanism protects against **benign coordination mistakes** (two
  services accidentally writing to the same key, a tenant corrupting another
  tenant's data via a bug), not against a malicious client.
- Under WRITE_LOCK foreign reads stay open: ownership is write control, not
  secrecy. GLOBAL closes reads too — not for secrecy, but so that nobody
  observes the owner's intermediate state.
- Real security isolation requires authentication and authorization at the
  cluster access layer — outside the engine and this catalog.

## Phase 4 recipes

| № | Recipe | RU | EN |
|---|--------|----|----|
| 21 | Per-Key Ownership | [ru](per-key-ownership.ru.md) | [en](per-key-ownership.en.md) |
| 22 | Multi-Service State Isolation | [ru](multi-service-isolation.ru.md) | [en](multi-service-isolation.en.md) |
| 23 | Distributed Session Ownership | [ru](session-ownership.ru.md) | [en](session-ownership.en.md) |
| 24 | Tenant Data Write Protection | [ru](tenant-write-protection.ru.md) | [en](tenant-write-protection.en.md) |
| 25 | Service-Owned Counters | [ru](service-owned-counters.ru.md) | [en](service-owned-counters.en.md) |
| 26 | Workflow Step Ownership | [ru](workflow-step-ownership.ru.md) | [en](workflow-step-ownership.en.md) |
| 27 | Protected Configuration | [ru](protected-configuration.ru.md) | [en](protected-configuration.en.md) |
| 28 | State Partitioning by Owner | [ru](state-partitioning.ru.md) | [en](state-partitioning.en.md) |
