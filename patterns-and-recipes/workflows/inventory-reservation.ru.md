# Рецепт 5. Concurrent Inventory Reservation: резерв последних единиц товара

## 1. Проблема

Интернет-магазин продаёт товар, остаток которого хранится как число на складе.
Корзина оформляет временный резерв: оплата отдельно, поэтому резерв имеет TTL —
неоплаченные брони сами истекают. Главный инвариант: остаток никогда не уходит
ниже нуля, даже когда за последние единицы борются десятки покупателей
одновременно. Перепродажа (oversell) последнего товара — классический источник
инцидентов с возвратами и ручной работой поддержки.

## 2. Конкурентный сценарий

Остаток SKU — 5 единиц. Два покупателя одновременно резервируют по 4. Честный
исход: один резервирует (`reserved`), второй получает `soldout`, остаток
становится 1. Наивный «прочитал → проверил → записал» даёт обоим «зарезервировано»
и остаток −3: оба прочитали 5, оба увидели «хватает», оба записали 1.

## 3. Наивное решение и почему оно ломается

```text
stock = read(stock_key)
if stock >= qty:
    write(stock_key, stock - qty); write(reservation, qty, ttl)
```

Два окна гонки: (1) между чтением и списанием остатка — оба покупателя видят
«хватает»; (2) между списанием остатка и записью резерва — при падении
обработчика единицы «утекают» без резерва. Первое окно закрывается CAS на
остаток; второе — TTL на записи резерва (см. ограничения).

## 4. Решение на HurriCache

- **Остаток** — типизированный `INT`-счётчик; изменяется только через CAS:
  списать `stock - qty`, только если значение равно прочитанному. Конфликт →
  повтор с наблюдаемым значением из ответа CAS (лишний `get` на ретрае не
  нужен). Отрицательный остаток невозможен по построению.
- **Запись резерва** — отдельный ключ `resv:<id>` с `ttl`: неоплаченная
  бронь исчезает сама; компенсирующий возврат остатка — ответственность
  приложения (см. ограничения).
- **Ключ резерва — ключ идемпотентности**: повторный запрос с тем же `id`
  отсекается проверкой ключа до CAS (`duplicate`, остаток не трогается), а
  одновременная подача с тем же `id` проигрывает на `create` («уже
  существует» — тоже `duplicate`, а не новый резерв).

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    A[Резерв qty по SKU] --> B[Прочитать stock]
    B --> C{stock >= qty?}
    C -- нет --> D[soldout]
    C -- да --> E[CAS: stock, cur -> cur - qty]
    E -- конфликт --> B
    E -- успех --> F["create(resv:id, qty, ttl)"]
    F --> G[reserved]
    H[TTL резерва истёк] --> I[Бронь аннулирована движком]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant B1 as Покупатель 1 (резерв 4)
    participant B2 as Покупатель 2 (резерв 4)
    participant HC as HurriCache

    B1->>HC: get(stock) → 5
    B2->>HC: get(stock) → 5
    B1->>HC: compare_and_set(stock, 5, 1)
    HC-->>B1: success=true (резерв получен)
    B2->>HC: compare_and_set(stock, 5, 1)
    HC-->>B2: success=false, observed=1 (конфликт)
    Note over B2: ретрай без повторного get: 1 < 4 → soldout
    B1->>HC: "create(resv:buyer-1, 4, ttl=60s)"
    HC-->>B1: OK
```

## 7. Код Python

Полный пример: [`examples/python/inventory-reservation/main.py`](../examples/python/inventory-reservation/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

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

## 8. Код Go

Полный пример: [`examples/go/inventory-reservation/main.go`](../examples/go/inventory-reservation/main.go).
Запуск: `go run ./inventory-reservation` из каталога `examples/go`.
Ключевой фрагмент:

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

## 9. Разбор ошибок и граничных случаев

- **Конфликт CAS** — штатно: берём наблюдаемое значение остатка из ответа
  неудачного CAS и повторяем операцию с ним — без лишнего чтения.
- **Падение между CAS остатка и созданием резерва** — единицы списаны, резерв
  не создан: «утечка» до возврата. Митигация: периодический сверщик
  `остаток + активные резервы` против исходного объёма, или запись
  «намерения» резерва до CAS (см. ограничения).
- **Истёкший TTL резерва** — запись исчезает сама; приложение обязано вернуть
  единицы в остаток (движок сам остаток не восстанавливает).
- **Дубликат запроса (ретрай клиента с тем же resv_id)** — ключ резерва и есть
  ключ идемпотентности: повторная подача отсекается проверкой ключа до CAS и
  возвращает `duplicate`, не трогая остаток; одновременная подача с тем же
  `id` проигрывает на `create` («уже существует» → `duplicate`). Оговорка:
  при строго одновременном дубле проигравший уже успел списать остаток — это
  узкое окно покрывается тем же сверщиком остатка (см. ограничения).
- **Ключ stock отсутствует** — для рецепта это ошибка посадки каталога (ключ
  создаётся при заведении SKU): `KeyNotFoundError`/`NotFound` на чтении
  остатка не маскируется и идёт наверх.
- **CAS вернул пустое наблюдаемое значение** — значит, текущего значения не
  было (ключ пропал): не переиспользуйте его, а перечитайте остаток на
  следующем шаге ретрая.
- **Резерв qty > остатка при старте** — честный `soldout` без записи резерва.

## 10. Ограничения и гарантии

- CAS защищает **только остаток**: связка «остаток + запись резерва» не является
  транзакцией — между ними есть узкое окно отказа (см. разбор ошибок).
- TTL резерва аннулирует запись, но **не возвращает остаток автоматически** —
  восстановление выполняет приложение (сверщик/обработчик истечения).
- HurriCache не гарантирует exactly-once для бизнес-эффектов (оплата,
  списание со склада): движок координирует состояние резервов, финансовый
  учёт ведётся отдельно.
- Для массового резервирования по многим SKU в одной корзине — резервируйте
  последовательно с компенсацией (откат уже зарезервированных позиций);
  транзакции по нескольким ключам в движке нет.
