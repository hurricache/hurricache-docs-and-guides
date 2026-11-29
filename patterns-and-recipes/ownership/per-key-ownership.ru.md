# Рецепт 21. Per-Key Ownership: один владелец на ключ

## 1. Проблема

Сервис должен быть единственным, кто меняет конкретный ключ (его состояние
сессии, его счётчик, его конфиг). Остальные клиенты — даже читающие — не
должны наблюдать промежуточное состояние, пока владелец работает. Общий
контракт «кто вправе трогать ключ» должен соблюдаться движком, а не
договорённостями между сервисами. Семантика `clientid` и матрица доступа — в
[преамбуле](README.ru.md); там же оговорка «это не ACL».

## 2. Конкурентный сценарий

Клиент с `client_id=100` объявляет себя владельцем ключа `state`. Пока
владение активно, клиент `200` пытается прочитать и изменить ключ, а также
захватить владение сам. Честный итог: чтение разрешено (владение — это
контроль записи), запись отклонена (`PermissionDenied`), попытка захвата —
`CANT_LOCK`; владелец работает свободно. После `unlock` доступ возвращается
всем.

## 3. Наивное решение и почему оно ломается

```text
# договорённость: "эти ключи пишет только сервис A"
if my_service == "A":
    write(key, value)
```

Договорённость ничего не стоит на практике: баг в другом сервисе, ручная
операция или забытый джоб пишут в тот же ключ, и владелец даже не узнает.
Правильный ответ: право должно **проверяться движком на каждой операции** —
владение через блокировку с `client_id`.

## 4. Решение на HurriCache

- Владение = `lock(key, WRITE_LOCK, duration, client_id=owner)`. Пока
  блокировка активна: владелец читает и пишет; остальные читают свободно, а на
  запись получают `PermissionDenied` (матрица — в преамбуле; полная изоляция,
  включая чтение, — это GLOBAL).
- Конкурирующий `lock` другого клиента — `CANT_LOCK`: это штатный ответ, а не
  ошибка; претендент ждёт истечения или `unlock`.
- Владелец продлевает владение повторным `lock` (re-lock) — блокировка сама
  истекает через `duration`, мёртвый владелец ключ не удерживает.
- Снятие — `unlock` владельцем (или системным id); после снятия доступ
  возвращается всем.

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    O[Владелец 100] --> L["lock WRITE duration client_id=100"]
    L --> S{Захвачен?}
    S -- CANT_LOCK --> W[Ключ чужой: ждать истечения]
    S -- OK --> W1["read/write с client_id=100"]
    W1 --> R["unlock owner"]
    R --> A[Доступ возвращён всем]
    X[Чужой клиент 200] --> D["get/add client_id=200"]
    D --> P[PermissionDenied]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant O as Owner (id=100)
    participant X as Other (id=200)
    participant HC as HurriCache

    O->>HC: lock WRITE client_id=100
    HC-->>O: OK: владение назначено
    X->>HC: get client_id=200
    HC-->>X: OK: чтение открыто
    X->>HC: add client_id=200
    HC-->>X: PermissionDenied
    X->>HC: lock WRITE client_id=200
    HC-->>X: CANT_LOCK
    O->>HC: add +5 client_id=100 → OK
    O->>HC: unlock client_id=100
    X->>HC: add +1 client_id=200 → OK
```

## 7. Код Python

Полный пример: [`examples/python/per-key-ownership/main.py`](../examples/python/per-key-ownership/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
status = cache.lock(KEY, lock_type=LockType.WRITE_LOCK, lock_duration=10, client_id=OWNER)
assert status == LockStatus.OK
# while owned, the other client can neither write nor even read
try:
    cache.add(KEY, delta=1, client_id=OTHER)
    raise AssertionError("other client must be denied while the key is owned")
except PermissionDeniedError:
    pass
```

## 8. Код Go

Полный пример: [`examples/go/per-key-ownership/main.go`](../examples/go/per-key-ownership/main.go).
Запуск: `go run ./per-key-ownership` из каталога `examples/go`.
Ключевой фрагмент:

```go
if _, err := client.Add(ctx, stateKey, 1, withID(otherID)); status.Code(err) != codes.PermissionDenied {
    fmt.Fprintln(os.Stderr, "other write must be denied, got:", err)
    os.Exit(1)
}
```

## 9. Разбор ошибок и граничных случаев

- **`PermissionDenied` чужих записей** — штатная реакция на нарушение
  владения, а не сбой: `PermissionDeniedError` (Python) /
  `codes.PermissionDenied` (Go). Чужие чтения под WRITE_LOCK — разрешены.
- **`CANT_LOCK` претендента** — нормальный исход захвата: ключ чей-то.
  Политика — ждать истечения (`duration`), а не долбить в цикле без паузы.
- **Смерть владельца** — блокировка истекает по `duration`, ключ освобождается
  сам; вечной блокировки мёртвым владельцем нет. Долгосрочное владение —
  периодический re-lock, см. рецепт 27.
- **Захват на несуществующий ключ** — `KeyNotFoundError` / `codes.NotFound`:
  сначала создайте ключ.
- **`client_id=0`** — не может быть владельцем; операции с нулевым id на
  чужом ключе отклоняются как чужие. Передавайте осмысленный ненулевой id.

## 10. Ограничения и гарантии

- Это **не ACL и не безопасность**: `client_id` — самозаявленное число;
  любой клиент может назваться любым id (см. преамбулу). Механизм — от
  согласованных ошибок, не от злоумышленника.
- Владение действует **пока активна блокировка**: истечение `duration` —
  конец владения, без уведомления владельца.
- Под WRITE_LOCK остальные читают свободно: владение контролирует запись.
  Если никто не должен наблюдать промежуточное состояние владельца — берите
  GLOBAL (закрывает и чтение).
- `SYSTEM_ADMIN_ID (0x3FFFFFFF)` имеет полный доступ всегда — для операций
  обслуживания; не используйте его в штатных потоках.
