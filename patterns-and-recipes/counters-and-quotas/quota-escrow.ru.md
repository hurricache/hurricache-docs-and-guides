# Рецепт 3. Distributed Quota & Escrow: квоты с резервированием

## 1. Проблема

У корпоративного аккаунта есть общий дневной лимит (например, 100 000 единиц
трафика). Десятки сервисных нод (дочерние аккаунты) потребляют его с высокой
частотой. Обращаться к «мастер-счёту» за каждой единицей — тысячи RPC в
секунду на одном ключе — узкое место и источник джиттера. Нужно, чтобы узлы
тратили лимит локально, а к центральному счёту обращались редко — только за
очередным «куском» (escrow) и за возвратом неизрасходованного остатка.

## 2. Конкурентный сценарий

В пуле осталось 1500 единиц, размер escrow-куска — 1000. Две ноды одновременно
запрашивают резерв. Обе читают 1500, обе решают «хватает» и обе списывают по
1000 — итог пула −500. Классическая двойная продажа квоты: прошло 2000 из 1500
доступных. Второе проявление гонки — возврат остатка: две ноды одновременно
доначисляют куски, и при неатомарном чтение-записи часть возврата теряется.

## 3. Наивное решение и почему оно ломается

```text
pool = read(pool_key)
if pool >= CHUNK:
    write(pool_key, pool - CHUNK)
```

Между чтением и записью пула другая нода успевает списать свой кусок — обе
проходят проверку по устаревшему значению. Окно гонки ровно то же, что в
рецепте 1: проверка и изменение должны быть неделимы.

## 4. Решение на HurriCache

- **Пул** — типизированный `INT`-счётчик; резерв делается CAS: списать
  `pool - CHUNK` только если текущее значение равно прочитанному. Конфликт →
  повтор с наблюдаемым значением из ответа CAS (лишний `get` на ретрае не
  нужен). Пул никогда не уходит ниже нуля.
- **Локальный escrow** — отдельный `INT`-ключ на ноду: тратим его атомарным
  `sub` без обращения к пулу на каждую операцию (десятки тысяч дешёвых
  локальных списаний на один резерв).
- **Возврат** остатка — атомарный `add` к пулу (рост пула безопасен без CAS:
  добавки коммутируют) и обнуление escrow через `exchange`.

Инвариант системы: `pool + Σ escrow + Σ consumed = const`.

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    A[Нужна квота на ноде] --> B{Есть локальный escrow?}
    B -- да --> C["sub(escrow, 1): потратить"]
    B -- нет --> D[Прочитать pool]
    D --> E{pool >= CHUNK?}
    E -- нет --> F[Отказ: квота исчерпана]
    E -- да --> G[CAS: pool, cur -> cur - CHUNK]
    G -- конфликт --> D
    G -- успех --> H["add(escrow, CHUNK)"]
    H --> C
    C --> I[Операция выполнена локально]
    J[Нода завершила работу] --> K["add(pool, leftover); exchange(escrow, 0)"]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant N1 as Нода 1 (резерв 1000)
    participant N2 as Нода 2 (резерв 1000)
    participant HC as HurriCache

    N1->>HC: get(pool) → 1500
    N2->>HC: get(pool) → 1500
    N1->>HC: compare_and_set(pool, 1500, 500)
    HC-->>N1: success=true (резерв получен)
    N2->>HC: compare_and_set(pool, 1500, 500)
    HC-->>N2: success=false, observed=500 (конфликт)
    Note over N2: ретрай без повторного get: 500 < CHUNK → квота исчерпана
    N1->>HC: sub(escrow:n1, 1) ×250 — локально, без пула
    N1->>HC: add(pool, 750), exchange(escrow:n1, 0)
    HC-->>N1: pool = 1250
```

## 7. Код Python

Полный пример: [`examples/python/quota-escrow/main.py`](../examples/python/quota-escrow/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент — резерв через CAS:

```python
def step() -> bool:
    if not pool["read"]:
        # exactly one read per retry loop; conflicts reuse the observed value
        pool["value"] = int(cache.get(POOL).value)
        pool["read"] = True
    current = pool["value"]
    if current < CHUNK:
        return True  # decision: pool exhausted
    res = cache.compare_and_set(POOL, expected_value=current, new_value=current - CHUNK)
    if res.success:
        cache.add(key, delta=CHUNK)  # local escrow balance, atomic
        won["value"] = True
        return True
    if res.expected_value is None:
        # CAS saw no current value (e.g. the key vanished): re-read on the next step
        pool["read"] = False
    else:
        # CAS returns the observed old value: retry without an extra get
        pool["value"] = int(res.expected_value)
    return False

hc.cas_retry(step)
return won["value"]
```

## 8. Код Go

Полный пример: [`examples/go/quota-escrow/main.go`](../examples/go/quota-escrow/main.go).
Запуск: `go run ./quota-escrow` из каталога `examples/go`.
Ключевой фрагмент:

```go
res, err := c.CompareAndSet(ctx, poolKey, pool, pool-chunk, hurricache.Options{})
if err != nil {
    return false, err
}
if !res.Swapped {
    if res.Expected != nil {
        // CAS returns the observed old value: retry without an extra Get
        if v, verr := res.Expected.Int64(); verr == nil {
            pool = v
        }
    } else {
        // CAS saw no current value (e.g. the key vanished): re-read
        read = false
    }
    return false, nil
}
if _, err := c.Add(ctx, key, chunk, hurricache.Options{}); err != nil {
    return false, err
}
won = true
return true, nil
```

## 9. Разбор ошибок и граничных случаев

- **Конфликт CAS при резерве** — штатно: используем наблюдаемое значение пула
  из ответа неудачного CAS и повторяем операцию при необходимости; лимит
  честно исчерпывается ровно один раз.
- **Падение ноды с непотраченным escrow** — её кусок «заморожен»:
  `pool + Σ escrow` остаётся меньше номинала. Лечение — TTL на escrow-ключ и
  периодический сборщик протухших резервов, возвращающий остатки в пул
  (приложение обязано реализовать само).
- **Падение ноды между CAS и `add(escrow)`** — резерв списан с пула, но не
  зачислен локально: узкая потеря куска. Митигируется тем же сборщиком /
  журналом резервов.
- **Гонка возврата** — `add` к пулу коммутативен и атомарен; обнуление
  escrow после `add` может «потерять» параллельно зачисленный новый резерв —
  поэтому в примере возврат выполняется только когда нода завершила работу.

## 10. Ограничения и гарантии

- Escrow **не является транзакцией** «списать с пула + зачислить ноде»:
  это две операции, между которыми возможен отказ (см. разбор ошибок).
- Квота недоиспользуется, но **никогда не перепродажена**: честный пол ниже
  нуля не уходит — CAS по пулу это гарантирует. Переизбыток невозможен,
  возможны только «замороженные» куски.
- Сборка протухших резервов и журналирование escrow — зона ответственности
  приложения; HurriCache даёт примитивы (CAS, атомарные счётчики, TTL), но не
  оркестрирует их сам.
- `exchange(escrow, 0)` не атомарен относительно `add(pool, leftover)` —
  при повторном запуске возврата возможен двойной возврат. Идемпотентность
  возврата обеспечивайте идентификатором резерва в журнале приложения.
