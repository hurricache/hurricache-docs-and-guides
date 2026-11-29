# Рецепт 23. Distributed Session Ownership: сессию пишет одна нода, failover по истечению

## 1. Проблема

Сессию пользователя обслуживает конкретная нода (на неё привязан стикер).
Только она вправе менять состояние сессии: параллельная запись с другой ноды
(балансировщик ошибся, retry ушёл не туда) разрушит данные. При смерти ноды
другая должна подхватить сессию — но не раньше, чем старая точно замолчала,
иначе split-brain: две ноды пишут одну сессию. Семантика `clientid` — в
[преамбуле](README.ru.md).

## 2. Конкурентный сценарий

Нода-1 владеет сессией и пишет в неё. Нода-2 (резерв) пытается захватить
владение и записать — отказано (`CANT_LOCK` + `PermissionDenied`). Нода-1
умирает молча (перестаёт продлевать владение). Честный итог: после истечения
блокировки нода-2 захватывает сессию и пишет; запоздавшая нода-1, «ожившая»
со своим устаревшим владением, на запись получает отказ — двух писателей не
бывает ни в один момент.

## 3. Наивное решение и почему оно ломается

```text
if i_am_the_sticky_node(session):
    write(session_key, state)   # а кто проверит, что я ещё актуальна?
```

«Я думаю, что я актуальная нода» не проверяется: после переключения
балансировщика старая нода продолжает писать параллельно с новой. Правильный
ответ: право записи — **движковое владение ключом с автоистечением**, а
передача — через естественное истечение при молчании владельца.

## 4. Решение на HurriCache

- Владение сессией = `lock(session, WRITE_LOCK, duration, client_id=node)`:
  пока активно, пишет только владелец; остальные получают `CANT_LOCK` на
  захват и `PermissionDenied` на записи (чтение под WRITE_LOCK открыто).
- Живая нода продлевает владение периодическим re-lock (реже `duration`).
- Failover: владелец замолчал → блокировка истекает сама → резервная нода
  захватывает её следующим `lock` и продолжает работу. Явной «команды
  переключения» не нужно.
- Защита от split-brain: «ожившая» старая нода пишет с чужим теперь
  `client_id` — её операции отклоняются, пока новый владелец активен.

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    N1[Нода-1] --> L["lock WRITE client_id=101"]
    L --> W["Работа с сессией + re-lock по таймеру"]
    N2[Нода-2 резерв] --> T["lock → CANT_LOCK"]
    T --> WT[Ждать истечения]
    N1 -- умерла --> E["Блокировка истекла по duration"]
    E --> T2["Нода-2: lock → OK"]
    T2 --> W2["Нода-2 пишет сессию"]
    N1 -- ожила --> D["write client_id=101 → PermissionDenied"]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant N1 as Node 1 (id=101)
    participant N2 as Node 2 (id=102)
    participant HC as HurriCache

    N1->>HC: lock WRITE session client_id=101
    HC-->>N1: OK
    N1->>HC: add +1 → OK
    N1->>HC: re-lock: продление владения
    HC-->>N1: OK
    N2->>HC: lock client_id=102
    HC-->>N2: CANT_LOCK
    N2->>HC: add client_id=102
    HC-->>N2: PermissionDenied
    Note over N1: node-1 умерла, re-lock прекратился
    HC-->>HC: блокировка истекла по duration
    N2->>HC: lock client_id=102 → OK
    N2->>HC: add +1 → OK
    N1->>HC: add client_id=101 (запоздалая)
    HC-->>N1: PermissionDenied
```

## 7. Код Python

Полный пример: [`examples/python/session-ownership/main.py`](../examples/python/session-ownership/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
# node-1 dies: it stops re-locking, the ownership expires by itself
time.sleep(OWNERSHIP_S + 1.5)

# node-2 takes over — and the late node-1 loses its write rights too
assert take_over(cache, NODE2) == LockStatus.OK
cache.add(SESSION, delta=1, client_id=NODE2)
try:
    cache.add(SESSION, delta=1, client_id=NODE1)
    raise AssertionError("late old owner must be denied after takeover")
except PermissionDeniedError:
    pass
```

## 8. Код Go

Полный пример: [`examples/go/session-ownership/main.go`](../examples/go/session-ownership/main.go).
Запуск: `go run ./session-ownership` из каталога `examples/go`.
Ключевой фрагмент:

```go
// node-1 dies: it stops re-locking, the ownership expires by itself
time.Sleep(ownership + 1500*time.Millisecond)

// node-2 takes over — and the late node-1 loses its write rights too
if takeOver(ctx, client, node2) != hurricache.LockOK {
    fmt.Fprintln(os.Stderr, "node-2 must take over after expiry")
    os.Exit(1)
}
```

## 9. Разбор ошибок и граничных случаев

- **`CANT_LOCK` резервной ноды** — штатно: владелец жив. Претендент ждёт
  истечения, а не штурмует.
- **Запись резервной ноды до истечения** — `PermissionDeniedError` /
  `codes.PermissionDenied`: это сигнал неправильной маршрутизации, логируйте.
- **Истечение по `duration`** — единственный механизм failover: если владелец
  жив, но сетевой разрыв мешает re-lock, он потеряет владение, а потом его
  записи будут отклонены — это и есть защита от split-brain, а не сбой.
- **Гранулярность истечения** — секунды (время блокировки — в секундах);
  берите `duration` с запасом относительно интервала re-lock и не
  переиспользуйте ключи сразу после смерти ноды без ожидания.
- **Посадка после прошлого прогона** — остаточное владение блокирует
  create/remove: дождитесь истечения (в примере — ретрай-цикл посадки).

## 10. Ограничения и гарантии

- Failover — **по таймауту, не мгновенный**: до истечения `duration` сессия
  недоступна для записи новым владельцем. Выбирайте `duration` как компромисс
  между ложными переключениями (короткий) и простоем (длинный).
- Это не ACL: `client_id` самозаявлен — злонамеренный клиент может назваться
  любым id (см. преамбулу). Механизм — от согласованных ошибок маршрутизации.
- «Exactly once» записи в сессию не заявляется: защита — «ровно один писатель
  в каждый момент», а не дедупликация бизнес-операций (для неё — рецепт 12).
- Пока владелец активен, чужие чтения сессии разрешены (WRITE_LOCK закрывает
  только запись); читатели не замечают failover, писатели отсекаются. Если
  промежуточное состояние failover никто не должен видеть — GLOBAL.
