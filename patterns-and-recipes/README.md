# HurriCache: каталог рецептов (patterns & recipes)

Каталог ведёт разработчика **от бизнес-проблемы к правильному API HurriCache**.
Каждый рецепт существует в двух полноценных версиях: русской (`.ru.md`) и
английской (`.en.md`); код примеров ([`examples/python/`](examples/python),
[`examples/go/`](examples/go), [`examples/java/`](examples/java)) общий для обеих.

The catalog takes you **from a business problem to the right HurriCache API**.
Every recipe ships in two full versions: Russian (`.ru.md`) and English
(`.en.md`); the example code ([`examples/python/`](examples/python),
[`examples/go/`](examples/go), [`examples/java/`](examples/java)) is shared by both.

Преамбула по Key Ownership (семантика `clientid`, матрица доступа, сравнение
CAS/Locks/Key Ownership, оговорка «не ACL») — обязательна перед рецептами
21–28: [ownership/README.ru.md](ownership/README.ru.md) ·
[ownership/README.en.md](ownership/README.en.md).

## Содержание / Contents

| № | Рецепт | Механизмы | RU | EN |
|---|--------|-----------|----|----|
| 1 | Payment State Machine | CAS, versioning, FSM | [ru](concurrency/payment-state-machine.ru.md) | [en](concurrency/payment-state-machine.en.md) |
| 2 | Hierarchical Balance Management | MAP, WRITE lock, sub_in_container | [ru](counters-and-quotas/hierarchical-balance.ru.md) | [en](counters-and-quotas/hierarchical-balance.en.md) |
| 3 | Distributed Quota & Escrow | atomic counters, CAS | [ru](counters-and-quotas/quota-escrow.ru.md) | [en](counters-and-quotas/quota-escrow.en.md) |
| 4 | Distributed Rate Limiter | atomic_add, TTL window | [ru](counters-and-quotas/rate-limiter.ru.md) | [en](counters-and-quotas/rate-limiter.en.md) |
| 5 | Concurrent Inventory Reservation | CAS, TTL reservations | [ru](workflows/inventory-reservation.ru.md) | [en](workflows/inventory-reservation.en.md) |
| 6 | Delayed Task Scheduler | ORDERED_SET, atomic get_and_delete range | [ru](collections/delayed-task-scheduler.ru.md) | [en](collections/delayed-task-scheduler.en.md) |
| 7 | Priority Work Distribution | ORDERED_SET composite key (weight+name), atomic pop | [ru](collections/priority-work-distribution.ru.md) | [en](collections/priority-work-distribution.en.md) |
| 8 | Real-time Leaderboards | ORDERED_SET, increment_order, reverse range | [ru](collections/leaderboards.ru.md) | [en](collections/leaderboards.en.md) |
| 9 | Distributed FSM | packed seq+state, CAS observed-value retry | [ru](concurrency/distributed-fsm.ru.md) | [en](concurrency/distributed-fsm.en.md) |
| 10 | Distributed Session Registry | TTL, CAS version, set_ttl heartbeat | [ru](workflows/session-registry.ru.md) | [en](workflows/session-registry.en.md) |
| 11 | Usage Aggregation | atomic_add/sub, typed scalars | [ru](counters-and-quotas/usage-aggregation.ru.md) | [en](counters-and-quotas/usage-aggregation.en.md) |
| 12 | Idempotency Keys | create-if-absent, TTL, atomic_add | [ru](concurrency/idempotency-keys.ru.md) | [en](concurrency/idempotency-keys.en.md) |
| 13 | Distributed Job Scheduler | ORDERED_MAP, atomic claim range, re-queue | [ru](workflows/job-scheduler.ru.md) | [en](workflows/job-scheduler.en.md) |
| 14 | Distributed Worker Registry | ORDERED_SET, increment_order heartbeat, staleness window | [ru](collections/worker-registry.ru.md) | [en](collections/worker-registry.en.md) |
| 15 | Concurrent Task Claiming | QUEUE, atomic pop_head | [ru](concurrency/task-claiming.ru.md) | [en](concurrency/task-claiming.en.md) |
| 16 | Frequency Capping | atomic counters, TTL window, tenant key space | [ru](counters-and-quotas/frequency-capping.ru.md) | [en](counters-and-quotas/frequency-capping.en.md) |
| 17 | Real-Time Bidding State | packed bid, CAS observed-value retry | [ru](workflows/bidding-state.ru.md) | [en](workflows/bidding-state.en.md) |
| 18 | Service Discovery & Health | SET, per-instance TTL key, exist_key filter | [ru](collections/service-discovery.ru.md) | [en](collections/service-discovery.en.md) |
| 19 | Distributed Configuration State | version CAS guard, consistent re-read | [ru](workflows/configuration-state.ru.md) | [en](workflows/configuration-state.en.md) |
| 20 | Multi-Tenant Resource Allocation | two CAS guards + compensation, tenant key space | [ru](counters-and-quotas/tenant-resource-allocation.ru.md) | [en](counters-and-quotas/tenant-resource-allocation.en.md) |
| 21 | Per-Key Ownership | clientid WRITE lock | [ru](ownership/per-key-ownership.ru.md) | [en](ownership/per-key-ownership.en.md) |
| 22 | Multi-Service State Isolation | clientid WRITE lock per service | [ru](ownership/multi-service-isolation.ru.md) | [en](ownership/multi-service-isolation.en.md) |
| 23 | Distributed Session Ownership | clientid lock + failover by expiry | [ru](ownership/session-ownership.ru.md) | [en](ownership/session-ownership.en.md) |
| 24 | Tenant Data Write Protection | clientid WRITE lock per tenant | [ru](ownership/tenant-write-protection.ru.md) | [en](ownership/tenant-write-protection.en.md) |
| 25 | Service-Owned Counters | clientid lock bursts | [ru](ownership/service-owned-counters.ru.md) | [en](ownership/service-owned-counters.en.md) |
| 26 | Workflow Step Ownership | clientid lock + handover | [ru](ownership/workflow-step-ownership.ru.md) | [en](ownership/workflow-step-ownership.en.md) |
| 27 | Protected Configuration | clientid long hold + re-lock | [ru](ownership/protected-configuration.ru.md) | [en](ownership/protected-configuration.en.md) |
| 28 | State Partitioning by Owner | clientid lock per partition | [ru](ownership/state-partitioning.ru.md) | [en](ownership/state-partitioning.en.md) |
| 29 | Reliable Queue Handoff with MOVE | atomic queue/scalar handoff, optional returned value, retry | [ru](concurrency/reliable-queue-move.ru.md) | [en](concurrency/reliable-queue-move.en.md) |
