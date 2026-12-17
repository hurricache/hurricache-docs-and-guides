# Рецепт 29. Надёжная передача задачи из очереди через MOVE

## 1. Проблема

Воркеру нужно взять задачу из очереди и сохранить её в видимом слоте
`current_job` на время обработки. Клиентская последовательность `pop → store`
содержит окно отказа: между этими вызовами задача не существует нигде. Нескольким
воркерам также нужен атомарный захват задачи.

## 2. MOVE как примитив передачи

`moveData` удаляет значение из источника и вставляет его в назначение одной
операцией. Для воркера:

```text
MOVE queue[0] → current_job
process(current_job)
REMOVE current_job
```

Если задачу нужно повторить, скаляр перемещается обратно в очередь по индексу
`UINT64_MAX` (в хвост). Приложение не выполняет read/delete/insert и не создаёт
промежуточного состояния, в котором задача продублирована или отсутствует в обоих
местах.

Тот же примитив работает для захвата ресурсов вне очередей:
`MOVE AVAILABLE_RESOURCES → WORKER_RESERVED_RESOURCE`. Два воркера не могут получить
один ресурс, занятое назначение остаётся без изменений, а `return_value` возвращает
зарезервированное значение. Это универсальная атомарная передача типизированного
состояния между структурами данных.

## 3. Правила партишнов и размещения

- По умолчанию оба ключа должны принадлежать одному логическому партишну; один
  write-lock партишна покрывает всю передачу.
- `allow_cross_partition=true` разрешает два партишна на одной ноде и захватывает
  оба лока в порядке индексов. MOVE между нодами отклоняется.
- Скаляр назначения должен отсутствовать. Существующий скаляр или ключ MAP даёт
  `MOVE_DST_ALREADY_EXIST` без удаления источника.
- SET поддерживается только как назначение. Его селектор — пустой
  `dstContainerKey`. MOVE из SET возвращает `MOVE_NOT_APPLICABLE`.
- TTL переносится вместе со значением. TTL контейнера назначения не изменяется.
- Placement назначения задаётся key hint destination endpoint. Weak hash выбирает
  логический партишн; незаданный strong hash сервер вычисляет из фактического ключа.
  Возвращённый `destinationKeyHint` нужно повторно использовать для каждого
  последующего чтения, удаления или MOVE этого ключа, особенно при custom placement.
- `MOVE_OK` подтверждает атомарное применение на владельце партишна. Репликация на
  backup асинхронна: ответ не означает, что backup уже применил MOVE, и не является
  гарантией сохранности при отказе ноды.

## 4. Очередь → скаляр → завершение

```mermaid
flowchart LR
    Q[QUEUE ожидания] -->|MOVE головы| C[Скаляр current_job]
    C -->|обработка| W[Воркер]
    W -->|успех: REMOVE| D[Задача подтверждена; слот удалён]
    C -->|повтор: MOVE в хвост| Q
```

Исходная очередь остаётся существовать, когда становится пустой. Отсутствие
исходного ключа или элемента даёт `MOVE_SRC_NOT_FOUND`; отсутствие контейнера
назначения — `MOVE_DST_NOT_FOUND`.

## 5. Несколько воркеров

```mermaid
sequenceDiagram
    participant P as Продюсер
    participant W1 as Воркер 1
    participant W2 as Воркер 2
    participant HC as HurriCache

    P->>HC: push_tail(job-1, job-2)
    W1->>HC: MOVE queue[0] → current:worker-1
    W2->>HC: MOVE queue[0] → current:worker-2
    HC-->>W1: MOVE_OK + job-1
    HC-->>W2: MOVE_OK + job-2
    W1->>HC: REMOVE current:worker-1
    W2->>HC: MOVE current:worker-2 → queue[UINT64_MAX]
```

Каждому воркеру нужен собственный скаляр назначения. `return_value=true` помещает
перемещённое значение в `MoveResponse` и избавляет от дополнительного `GET`. Полный
`destinationKeyHint` доступен как `result.hint` в Python, `result.Hint` в Go,
`result.getHint()` в Java и `result.hint` в C++; сохраняйте его для последующих
операций с ключом назначения.

## 6. Python

Полный пример: [`examples/python/reliable-queue-move/main.py`](../examples/python/reliable-queue-move/main.py).

```python
result = cache.move(QUEUE, CURRENT, src_selector=0, return_value=True)
if result.status == MoveStatus.SRC_NOT_FOUND:
    return False  # нет ожидающей задачи
if not result.success:
    raise RuntimeError(result.message)
process(result.value.require_bytes())
cache.remove(CURRENT, hint=result.hint)
```

Запуск из каталога примера:

```bash
PYTHONPATH=/ext/hurricache-python-client python3 main.py
```

## 7. Go

Полный пример: [`examples/go/reliable-queue-move/main.go`](../examples/go/reliable-queue-move/main.go).

```go
result, err := client.Move(ctx,
    hurricache.MoveEndpoint{Key: queueKey, Selector: uint64(0)},
    hurricache.MoveEndpoint{Key: currentKey},
    hurricache.MoveOptions{ReturnValue: true})
if err != nil {
    return err
}
if result.Status == hurricache.MoveSrcNotFound {
    return nil // нет ожидающей задачи
}
if !result.Success() {
    return fmt.Errorf("move: %s", result.GetMessage())
}
currentHint = result.Hint // для следующих MOVE/REMOVE currentKey
```

Запуск: `go run ./reliable-queue-move` из `patterns-and-recipes/examples/go`.

## 8. Повтор вместо завершения

После успеха удалите `current_job`. Для повтора переместите значение обратно:

- Python: `dst_selector=(1 << 64) - 1`.
- Go: `Selector: uint64(math.MaxUint64)`.
- Java: `MoveEndpoint.atTail(queueKey)`.

Решение о повторе и вставка в очередь объединяются в один атомарный MOVE.
Отдельный вызов продюсера не нужен.

### Восстановление после падения воркера

```text
Воркер упал
    → current_job остаётся доступным
        → владелец восстановления определяет недоступность воркера
        → MOVE current_job → queue[UINT64_MAX]   # явный повтор
        → или очистка по TTL                     # только удаление
```

Определить, умер ли воркер, временно недоступен или просто работает медленно, должна
политика восстановления приложения. Истечение TTL не является механизмом retry: оно
лишь удаляет просроченную запись. Если нужна история завершённых задач, переместите
значение в принадлежащее приложению хранилище завершённых вместо REMOVE.

## 9. Обработка ошибок

`MoveResult` отделён от транспортного успеха. Перед использованием опционального
значения проверяйте `MOVE_OK`. Поле `message` поясняет отказ на уровне результата.
Ошибки протокола, доступа под локом и маршрутизации однопартишнной операции
используют обычные gRPC-статусы. Применяйте уникальные идентификаторы задач, если
их payload может совпадать, особенно перед добавлением в SET.

## 10. Гарантии и ограничения

MOVE гарантирует атомарное удаление из источника и вставку в назначение под
локом или локами партишнов. Он не даёт exactly-once выполнения: воркер может
упасть после внешнего побочного эффекта. Восстановление, лимит повторов,
идемпотентность эффектов и долговечность результата остаются за приложением.
Скаляр, оставшийся после падения воркера, доступен для явного повтора или очистки
по TTL; сам по себе TTL не возвращает задачу в очередь. `MOVE_OK` подтверждает
применение на владельце; применение на backup асинхронно и не является гарантией
сохранности при отказе нескольких нод.
