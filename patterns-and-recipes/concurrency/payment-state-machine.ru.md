# Рецепт 1. Payment State Machine: платёжный конечный автомат

## 1. Проблема

Платёж проходит стадии `NEW → AUTHORIZED → PAID`, а дальше возможен `REFUNDED`
(или `CANCELLED` из ранних стадий). События приходят из нескольких независимых
источников — платёжный шлюз, антифрод, биллинговый воркер возврата — и по сети
доставляются не в порядке отправки. Бизнес-правило: терминальные состояния
(`REFUNDED`, `CANCELLED`) необратимы — позднее событие `PAID` после `REFUNDED`
не должно «воскресить» платёж, иначе деньги спишутся дважды.

## 2. Конкурентный сценарий

Из состояния `AUTHORIZED` одновременно приходят два события: шлюз подтверждает
оплату (`PAID`), а антифрод-воркер инициирует возврат (`REFUNDED`). Допустимы
оба исхода — но только один порядок: либо `AUTHORIZED→PAID→REFUNDED`, либо
`AUTHORIZED→REFUNDED`. Недопустим вариант `REFUNDED→PAID`: позднее событие
не должно менять терминальное состояние. Ещё через секунду из шлюза приходит
дубликат `PAID` (ретрай доставки) — он обязан быть проигнорирован.

## 3. Наивное решение и почему оно ломается

```text
state = read(key)
if transition_allowed(state, event):
    write(key, event)
```

Между `read` и `write` проходит произвольное время: оба обработчика читают
`AUTHORIZED`, оба видят «переход разрешён» и оба пишут. Побеждает последний
записавший — и если это `PAID` после уже записанного `REFUNDED`, терминальное
состояние уничтожено. Проверка и запись должны быть **одной атомарной
операцией**, либо запись должна применяться только если состояние не менялось.

## 4. Решение на HurriCache

Состояние храним как типизированный `INT` в одном ключе и меняем только через
CAS (compare-and-set): записать новое значение, только если текущее равно
прочитанному ранее. При конфликте (кто-то уже сменил состояние) раунд
повторяется заново — на новом состоянии проверка пройдёт честно (например,
`PAID→REFUNDED` разрешён, а `REFUNDED→PAID` — нет). Важная деталь
эффективности: **неудачный CAS возвращает наблюдаемое старое значение**, поэтому
повторный раунд не требует нового чтения — на весь цикл ретраев достаточно
одного `get`. Создание автомата — `create` со значением первого допустимого
события; гонка создания разрешается ошибкой «уже существует».

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    A[Событие E для платежа] --> B[Прочитать состояние]
    B --> C{Ключ существует?}
    C -- нет --> D{E допустимо из NEW?}
    D -- нет --> R1[Отклонить событие]
    D -- да --> E[create: state = E]
    E -- создан --> F[Готово]
    E -- уже есть --> B
    C -- да --> G{Переход допустим из текущего состояния?}
    G -- нет --> R2[Отклонить: терминал или незаконный переход]
    G -- да --> H[CAS: ожидаем текущее, пишем E]
    H -- конфликт --> B
    H -- успех --> F
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant GW as Шлюз (событие PAID)
    participant AF as Антифрод (событие REFUNDED)
    participant HC as HurriCache

    GW->>HC: get(payment) → AUTHORIZED
    AF->>HC: get(payment) → AUTHORIZED
    AF->>HC: compare_and_set(expected=AUTHORIZED, new=REFUNDED)
    HC-->>AF: success=true (победитель)
    GW->>HC: compare_and_set(expected=AUTHORIZED, new=PAID)
    HC-->>GW: success=false, observed=REFUNDED (конфликт CAS)
    Note over GW: ретрай без повторного get: REFUNDED→PAID незаконен
    GW->>GW: отклонить событие (rejected)
    AF->>HC: get(payment) → REFUNDED
```

## 7. Код Python

Полный пример: [`examples/python/payment-state-machine/main.py`](../examples/python/payment-state-machine/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент — CAS-цикл «прочитать → проверить → CAS», ретрай на наблюдаемом значении:

```python
def apply_event(cache, event: int) -> str:
    outcome = {"value": "contention"}
    current = {"value": None, "read": False}

    def step() -> bool:
        if not current["read"]:
            # exactly one read per retry loop; conflicts reuse the observed value
            current["value"] = read_state(cache)
            current["read"] = True
        state = current["value"]
        if state is None:
            if event not in TRANSITIONS[NEW]:
                outcome["value"] = "rejected"
                return True
            try:
                cache.create(PAYMENT, value=Variant.of_long(event))
                outcome["value"] = "applied"
                return True
            except HurriCacheRpcError as e:
                # duplicate create means somebody created first -> re-read the state
                if e.code != grpc.StatusCode.ALREADY_EXISTS:
                    raise
                current["read"] = False
                return False
        elif event not in TRANSITIONS.get(state, set()):
            outcome["value"] = "rejected"  # late event or illegal transition
            return True
        res = cache.compare_and_set(PAYMENT, expected_value=state, new_value=event)
        if res.success:
            outcome["value"] = "applied"
            return True
        if res.expected_value is None:
            # CAS saw no current value (e.g. the key vanished): re-read on the next step
            current["read"] = False
        else:
            # CAS returns the observed old value: next round needs no extra get
            current["value"] = int(res.expected_value)
        return False

    hc.cas_retry(step)
    return outcome["value"]
```

## 8. Код Go

Полный пример: [`examples/go/payment-state-machine/main.go`](../examples/go/payment-state-machine/main.go).
Запуск: `go run ./payment-state-machine` из каталога `examples/go`.
Ключевой фрагмент:

```go
res, err := c.CompareAndSet(ctx, paymentKey, current, event, hurricache.Options{})
if err != nil {
    return false, err
}
if res.Swapped {
    outcome = "applied"
    return true, nil
}
if res.Expected == nil {
    // CAS saw no current value (e.g. the key vanished): re-read on the next step
    read = false
} else if v, verr := res.Expected.Int64(); verr == nil {
    // CAS returns the observed old value: retry without an extra Get
    current = v
}
return false, nil
```

## 9. Разбор ошибок и граничных случаев

- **Конфликт CAS** — штатная ветка, а не ошибка: берём наблюдаемое значение
  из ответа неудачного CAS и повторяем операцию с ним — без лишнего чтения.
- **Дубликат события (ретрай доставки)** — отклоняется таблицей переходов, если
  состояние уже терминальное; если ещё нет — применяется законно (это и есть
  «доставлено ровно один раз» с точки зрения конечного состояния, см. ограничения).
- **Гонка создания ключа** — второй `create` даёт ошибку «уже существует»,
  обработчик просто продолжает с наблюдаемого состояния.
- **Падение обработчика между чтением и CAS** — состояние не портится: ключ либо
  стар, либо обновлён; повторный обработчик продолжит с фактического состояния.
- **Исчерпание попыток CAS** при экстремальной конкуренции — приложение получает
  `contention` и решает само (бэкофф, очередь повторной доставки, алерт).

## 10. Ограничения и гарантии

- HurriCache **не гарантирует exactly-once доставку событий**. CAS гарантирует
  линейизуемость изменения одного ключа: конечное состояние автомата всегда
  корректно, но бизнес-эффект события (списание, возврат) приложение обязано
  выполнять идемпотентно и фиксировать в собственном долговечном журнале.
- `REFUNDED → PAID` запрещён таблицей переходов в коде приложения; движок
  проверяет только равенство значения при CAS, семантика переходов — забота
  вызывающей стороны.
- CAS — локальная (per-key) атомарность: защита одного ключа, а не транзакция
  по нескольким. Для мультизаписных операций смотрите рецепт «Hierarchical
  Balance Management».
- В кластере Active-Active запись уходит мастеру партиции; асинхронная
  репликация означает, что чтение с реплики в узком окне может вернуть прежнее
  состояние — для решений о переходах используйте чтение с мастера.
