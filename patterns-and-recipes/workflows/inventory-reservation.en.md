# Recipe 5. Concurrent Inventory Reservation

## 1. Problem

An online store sells items whose stock is kept as a number. A shopping cart
places a temporary reservation: payment happens separately, so the reservation
carries a TTL — unpaid reservations expire by themselves. The main invariant:
stock never goes below zero, even when dozens of buyers race for the last
units at the same time. Overselling the last item is a classic source of
refund incidents and manual support work.

## 2. Concurrent scenario

The SKU has 5 units left. Two buyers reserve 4 each simultaneously. The honest
outcome: one reserves (`reserved`), the other gets `soldout`, and stock ends
at 1. A naive "read → check → write" lets both succeed and stock ends at −3:
both read 5, both see "enough", both write 1.

## 3. Naive solution and why it breaks

```text
stock = read(stock_key)
if stock >= qty:
    write(stock_key, stock - qty); write(reservation, qty, ttl)
```

Two race windows: (1) between reading and decrementing stock — both buyers see
"enough"; (2) between decrementing stock and writing the reservation — a
handler crash leaks units with no reservation attached. The first window is
closed by a CAS on stock; the second by the TTL on the reservation record
(see limitations).

## 4. HurriCache solution

- **Stock** — a typed `INT` counter mutated only via CAS: write `stock - qty`
  only if the current value still equals what was read. On conflict, retry with
  the observed value from the CAS response (no extra `get` per retry). Negative
  stock is impossible by construction.
- **Reservation record** — a separate `resv:<id>` key with a `ttl`: an unpaid
  reservation disappears by itself; the compensating stock return is the
  application's job (see limitations).
- **The reservation key is the idempotency key**: a retried request with the
  same `id` is cut off by a key check before the CAS (`duplicate`, stock
  untouched), and a concurrent submission with the same `id` loses on
  `create` ("already exists" — also `duplicate`, not a new reservation).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Reserve qty for SKU] --> B[Read stock]
    B --> C{stock >= qty?}
    C -- no --> D[soldout]
    C -- yes --> E[CAS: stock, cur -> cur - qty]
    E -- conflict --> B
    E -- success --> F["create(resv:id, qty, ttl)"]
    F --> G[reserved]
    H[Reservation TTL expired] --> I[Booking cancelled by the engine]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant B1 as Buyer 1 (reserve 4)
    participant B2 as Buyer 2 (reserve 4)
    participant HC as HurriCache

    B1->>HC: get(stock) → 5
    B2->>HC: get(stock) → 5
    B1->>HC: compare_and_set(stock, 5, 1)
    HC-->>B1: success=true (reserved)
    B2->>HC: compare_and_set(stock, 5, 1)
    HC-->>B2: success=false, observed=1 (conflict)
    Note over B2: retry without a fresh get: 1 < 4 → soldout
    B1->>HC: "create(resv:buyer-1, 4, ttl=60s)"
    HC-->>B1: OK
```

## 7. Python code

Full example: [`examples/python/inventory-reservation/main.py`](../examples/python/inventory-reservation/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
# idempotency: a retried request with the same resv_id sees the existing record
try:
    cache.get(resv_key)
    return "duplicate"
except KeyNotFoundError:
    pass

def step() -> bool:
    # ... one read per retry loop ...
    res = cache.compare_and_set(STOCK, expected_value=current, new_value=current - qty)
    if res.success:
        try:
            cache.create(resv_key, value=Variant.of_long(qty), ttl=RESERVATION_TTL_MS)
        except HurriCacheRpcError as e:
            # a concurrent request with the same resv_id created the record first
            if e.code != grpc.StatusCode.ALREADY_EXISTS:
                raise
            outcome["value"] = "duplicate"
            return True
        outcome["value"] = "reserved"
        return True
    if res.expected_value is None:
        # CAS saw no current value (e.g. the key vanished): re-read, not reuse None
        stock["read"] = False
    else:
        # CAS returns the observed old value: retry without an extra get
        stock["value"] = int(res.expected_value)
    return False

hc.cas_retry(step)
```

## 8. Go code

Full example: [`examples/go/inventory-reservation/main.go`](../examples/go/inventory-reservation/main.go).
Run: `go run ./inventory-reservation` from the `examples/go` directory.
Key fragment:

```go
res, err := c.CompareAndSet(ctx, stockKey, stock, stock-qty, hurricache.Options{})
if err != nil {
    return false, err
}
if !res.Swapped {
    if res.Expected != nil {
        // CAS returns the observed old value: retry without an extra Get
        if v, verr := res.Expected.Int64(); verr == nil {
            stock = v
        }
    } else {
        // CAS saw no current value (e.g. the key vanished): re-read
        read = false
    }
    return false, nil
}
ttl := reservationTTL
if _, err := c.Create(ctx, resvKey, hurricache.Int(qty),
    hurricache.Options{TTL: &ttl}); err != nil {
    // a concurrent request with the same resv_id created the record first
    if status.Code(err) == codes.AlreadyExists {
        outcome = "duplicate"
        return true, nil
    }
    return false, err
}
```

## 9. Error and edge-case analysis

- **CAS conflict** — normal: retry with the observed stock value returned by
  the failed CAS — no extra read needed.
- **Crash between the stock CAS and the reservation create** — units are
  decremented but no reservation exists: a "leak" until a return. Mitigation:
  a periodic reconciler of `stock + active reservations` against the original
  volume, or an "intent" record written before the CAS (see limitations).
- **Expired reservation TTL** — the record disappears by itself; the
  application must return the units to stock (the engine does not restore
  stock on its own).
- **Duplicate request (client retry with the same resv_id)** — the reservation
  key is the idempotency key: a retried submission is cut off by the key check
  before the CAS and returns `duplicate` without touching stock; a concurrent
  submission with the same `id` loses on `create` ("already exists" →
  `duplicate`). Caveat: with a strictly concurrent duplicate the loser has
  already decremented stock — that narrow window is covered by the same stock
  reconciler (see limitations).
- **Stock key missing** — for the recipe this is a catalog-seeding error (the
  key is created when the SKU is registered): `KeyNotFoundError`/`NotFound` on
  the stock read is not masked and propagates up.
- **CAS returned an empty observed value** — there was no current value (the
  key vanished): do not reuse it, re-read the stock on the next retry step.
- **qty above stock at start** — an honest `soldout` with no reservation
  written.

## 10. Limitations and guarantees

- CAS protects **stock only**: the "stock + reservation record" pair is not a
  transaction — there is a narrow failure window between them (see above).
- A reservation TTL cancels the record but does **not** return stock
  automatically — recovery is the application's job (reconciler / expiry
  handler).
- HurriCache does not guarantee exactly-once business effects (payment,
  warehouse fulfillment): the engine coordinates reservation state, financial
  accounting belongs elsewhere.
- For multi-SKU carts, reserve sequentially with compensation (roll back
  already reserved positions); there is no multi-key transaction in the
  engine.
