# Рецепт 26. Workflow Step Ownership: каждый шаг делает ровно один сервис

## 1. Проблема

Документ (заказ, заявка) проходит цепочку шагов разными сервисами: валидация,
списание, отгрузка. Каждый шаг — «прочитать состояние, проверить, продвинуть»,
и в этот момент никто другой не должен трогать документ: иначе два сервиса
начнут один шаг одновременно или следующий шаг стартует на недоделанном.
Семантика `clientid` — в [преамбуле](README.ru.md).

## 2. Конкурентный сценарий

Сервис валидации (id=11) начал шаг `0→1` заказа и ещё работает; сервис
списания (id=22) в этот момент пытается захватить документ. Честный итог:
претендент получает `CANT_LOCK` и откладывается; после handover (`unlock`) он
делает шаг `1→2`. Итоговое состояние — строго 2, шаги не пересеклись.

## 3. Наивное решение и почему оно ломается

```text
state = read(doc)
if state == expected:
    write(doc, state + 1)   # между чтением и записью — окно гонки
```

Без владения два сервиса читают одно состояние и оба продвигают — шаг
выполняется дважды или поверх чужого. CAS на значении решает гонку записи,
но не покрывает «работа над шагом занимает время»: чужой сервис может
вклиниться между чтением и решением. Правильный ответ: шаг — **короткое
владение документом** с явной передачей.

## 4. Решение на HurriCache

- Шаг = burst владения: `lock(doc, WRITE_LOCK, duration, client_id=svc)` →
  прочитать/проверить состояние → продвинуть → `unlock` (передача следующему).
- Пока шаг принадлежит сервису, претенденты получают `CANT_LOCK` на захват и
  откладываются (в примере — ветка `busy`); если же кто-то попытается писать
  в документ без владения — `PermissionDenied`. Документ неделим на время
  шага.
- Проверка ожидаемого состояния внутри владения защищает от повторного шага:
  «не то состояние» — значит, шаг уже сделан или не настал.
- Смерть сервиса посреди шага — блокировка истекает по `duration`, документ
  освобождается для повторного захвата (политика повтора — на приложении).

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    S[Сервис шага] --> L["lock doc client_id=svc"]
    L -- CANT_LOCK --> B[busy: отложить и повторить позже]
    L -- OK --> C{"state == expected?"}
    C -- нет --> X[Шаг уже сделан/не настал]
    C -- да --> A["advance state +1"]
    A --> U["unlock: передача следующему"]
    X --> U
    B -. повтор .-> L
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant V as Svc Validate (id=11)
    participant C as Svc Charge (id=22)
    participant HC as HurriCache

    V->>HC: lock doc client_id=11
    HC-->>V: OK
    C->>HC: lock doc client_id=22
    HC-->>C: CANT_LOCK
    V->>HC: get → 0, add +1 → OK
    V->>HC: unlock: handover
    C->>HC: lock client_id=22 → OK
    C->>HC: get → 1, add +1 → OK
    C->>HC: unlock
    Note over V,C: состояние 0→1→2, шаги не пересеклись
```

## 7. Код Python

Полный пример: [`examples/python/workflow-step-ownership/main.py`](../examples/python/workflow-step-ownership/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
status = cache.lock(DOC, lock_type=LockType.WRITE_LOCK, lock_duration=5, client_id=svc)
if status != LockStatus.OK:
    return "busy"  # CANT_LOCK: another service owns the step right now
try:
    current = int(cache.get(DOC, client_id=svc).value)
    assert current == expect, f"unexpected state {current}"
    cache.add(DOC, delta=1, client_id=svc)  # advance the state
    return "done"
finally:
    cache.unlock(DOC, client_id=svc)  # handover
```

## 8. Код Go

Полный пример: [`examples/go/workflow-step-ownership/main.go`](../examples/go/workflow-step-ownership/main.go).
Запуск: `go run ./workflow-step-ownership` из каталога `examples/go`.
Ключевой фрагмент:

```go
res, err := c.LockObject(ctx, docKey, hurricache.WriteLock, 5*time.Second, withID(svc))
if err != nil {
    return "", err
}
if res.Status != hurricache.LockOK {
    return "busy", nil // CantLock: another service owns the step right now
}
defer func() { _, _ = c.Unlock(ctx, docKey, withID(svc)) }() // handover
```

## 9. Разбор ошибок и граничных случаев

- **`CANT_LOCK` претендента** — штатно: шаг занят. Политика — отложить и
  повторить (в примере — ретрай после handover), а не штурмовать.
- **Не то состояние при входе** — шаг уже выполнен или не настал: выходим с
  `unlock`, ничего не меняя. Проверка `expect` — защита от повторной
  обработки того же шага.
- **Падение сервиса посреди шага** — документ освобождается по `duration`;
  состояние «шаг начат, но не закончен» видно по значению: повторный захват
  увидит непродвинутое состояние и сможет пересделать шаг (идемпотентность
  шага — на приложении).
- **`PermissionDenied` чужих операций** — сигнал вклинения в чужой шаг;
  логируйте как ошибку маршрутизации.
- **Забытый `unlock`** — документ висит до истечения `duration`; снимайте
  явно (в Go — `defer`, в Python — `finally`).
- **Шаг дольше `duration`** — блокировка истекает посреди работы: операции
  владельца начнут получать `PermissionDenied`, а `unlock` вернёт не
  `LockOK`. Держите `duration` больше худшего времени шага (в примерах статус
  `unlock` не проверяется — там шаги заведомо короче).

## 10. Ограничения и гарантии

- Шаги сериализованы **на уровне одного документа**: разные документы
  обрабатываются параллельно свободно. Общая «остановка мира» не нужна и не
  используется.
- Порядок шагов обеспечивается проверкой `expect`, а не движком: движок даёт
  неделимость шага, маршрут и очерёдность — ваша логика.
- «Exactly once» шага не заявляется: после падения mid-step шаг может быть
  пересделан — делайте шаги идемпотентными или маркируйте выполнение отдельным
  значением (рецепт 9/12).
- Это не ACL: `client_id` самозаявлен (см. преамбулу) — защита от
  согласованных ошибок оркестрации.
