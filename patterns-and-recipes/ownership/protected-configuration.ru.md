# Рецепт 27. Protected Configuration: конфиг пишет только сервис конфигурации

## 1. Проблема

Конфигурация сервисов — центральный ключ, который читают многие, а писать
должен только сервис конфигурации. Ручная правка или баг чужого кода не
должны подменить конфиг, пока официальный владелец жив. При этом передача
управления (деплой нового инстанса сервиса конфигурации) должна происходить
без ручного вмешательства. Семантика `clientid` — в [преамбуле](README.ru.md).

## 2. Конкурентный сценарий

Сервис конфигурации (id=1) держит владение ключом и публикует версии 2 и 3.
Другой писатель (id=2) пытается захватить ключ и записать — `CANT_LOCK` и
`PermissionDenied`. Затем сервис замолкает (shutdown, re-lock прекращён).
Честный итог: после истечения удержания другой писатель захватывает ключ и
публикует версию 4; порядок версий не нарушен.

## 3. Наивное решение и почему оно ломается

```text
# "конфиг меняет только config-service" — конвенция + ACL на бумаге
write(config, new_version)   # из любого сервиса: технически проходит
```

Без движкового владения подмена конфига неотличима от штатной публикации, а
failover владельца требует ручного «сними блокировку». Правильный ответ:
**долгосрочное владение с периодическим re-lock** — владение живёт, пока жив
владелец, и умирает вместе с ним автоматически.

## 4. Решение на HurriCache

- Долгосрочное владение: `lock(config, WRITE_LOCK, duration, client_id=svc)` +
  периодический re-lock (чаще, чем `duration`). Владелец жив — ключ принадлежит
  ему: чужие захваты `CANT_LOCK`, чужие записи `PermissionDenied`.
- Передача управления: владелец замолчал → удержание истекает → новый
  инстанс захватывает ключ следующим `lock`. Явного «передай владение» нет.
- Публикация версий — обычные операции владельца под владением (здесь —
  `atomic_add` на номере версии; для защиты содержимого версий см. рецепт 19).
- Чтение конфига потребителями: под WRITE_LOCK чужие чтения разрешены —
  потребители читают текущую версию в любой момент. Если промежуточное
  состояние публикации никто не должен видеть — берите GLOBAL на время записи
  (закрывает и чтение).

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    S[Config service id=1] --> L["lock WRITE duration"]
    L --> R["re-lock по таймеру: владение живо"]
    R --> P["publish version+1"]
    P --> R
    X[Другой писатель id=2] --> C["lock → CANT_LOCK"]
    X --> D["write → PermissionDenied"]
    S -- замолчал --> E["hold истёк"]
    E --> T["Писатель: lock → OK, publish"]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant S as Config Svc (id=1)
    participant W as Writer (id=2)
    participant HC as HurriCache

    S->>HC: lock WRITE config client_id=1
    S->>HC: publish v2 → OK
    W->>HC: lock client_id=2
    HC-->>W: CANT_LOCK
    W->>HC: write client_id=2
    HC-->>W: PermissionDenied
    S->>HC: re-lock (продление)
    S->>HC: publish v3 → OK
    Note over S: сервис замолчал
    HC-->>HC: hold истёк
    W->>HC: lock client_id=2 → OK
    W->>HC: publish v4 → OK
```

## 7. Код Python

Полный пример: [`examples/python/protected-configuration/main.py`](../examples/python/protected-configuration/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
# the owner keeps the ownership alive while it works: periodic re-lock
assert cache.lock(CONFIG, lock_type=LockType.WRITE_LOCK, lock_duration=HOLD_S,
                  client_id=CFG_SVC) == LockStatus.OK
cache.add(CONFIG, delta=1, client_id=CFG_SVC)  # publish version 3

# the service goes silent (shutdown): no more re-lock, the hold expires
time.sleep(HOLD_S + 1.5)

# now another writer can take over
assert cache.lock(CONFIG, lock_type=LockType.WRITE_LOCK, lock_duration=HOLD_S,
                  client_id=OTHER) == LockStatus.OK
```

## 8. Код Go

Полный пример: [`examples/go/protected-configuration/main.go`](../examples/go/protected-configuration/main.go).
Запуск: `go run ./protected-configuration` из каталога `examples/go`.
Ключевой фрагмент:

```go
// the owner keeps the ownership alive while it works: periodic re-lock
if lock(ctx, client, cfgSvcID) != hurricache.LockOK {
    fmt.Fprintln(os.Stderr, "re-lock by the owner must succeed")
    os.Exit(1)
}
mustAdd(ctx, client, cfgSvcID, 1) // publish version 3
```

## 9. Разбор ошибок и граничных случаев

- **`CANT_LOCK` чужого захвата** — штатно: владелец жив и продлевает.
  Претендент ждёт молчания, а не штурмует.
- **Чужая запись** — `PermissionDeniedError` / `codes.PermissionDenied`:
  подмена конфига остановлена в момент попытки.
- **Пропуск re-lock** — владение истекает по `duration`: сервис обязан
  продлевать чаще, чем истекает удержание, иначе потеряет ключ при живой
  работе.
- **Замершая, но живая нода (GC pause, сеть)** — может потерять владение
  честно: после восстановления её записи отклонятся (защита от split-brain,
  как в рецепте 23).
- **Читатели во время удержания** — читают свободно (WRITE_LOCK закрывает
  только запись): опубликованное значение доступно всегда, писать может только
  владелец.

## 10. Ограничения и гарантии

- Передача управления — **по таймауту**: новый владелец ждёт истечения
  `duration` после молчания старого; мгновенной передачи нет.
- Это не ACL: `client_id` самозаявлен (см. преамбулу) — защита от случайной
  подмены, не от злонамеренного писателя.
- Версии в примере — номерной счётчик; содержимое конфига версионируйте по
  рецепту 19 (версия-страж), иначе «кто позже записал, того и версия».
- Пока владелец держит ключ непрерывно, чужие записи закрыты, а чтения
  открыты — канал чтения конфига потребителями работает всегда.
