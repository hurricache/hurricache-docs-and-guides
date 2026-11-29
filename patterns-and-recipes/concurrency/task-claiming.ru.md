# Рецепт 15. Concurrent Task Claiming: разбор общей очереди без дублей

## 1. Проблема

Пул worker'ов разбирает задачи из общей очереди: каждая задача должна
достаться ровно одному исполнителю. Producer'ы добавляют задачи в любой момент,
в том числе пока worker'ы работают. Классическая ошибка — «прочитать голову →
взять в работу → удалить» — даёт двойное выполнение на гонке двух worker'ов
за одной головой очереди.

## 2. Конкурентный сценарий

В очереди три задачи, producer добавляет ещё три прямо во время разбора. Два
worker'а конкурируют за голову очереди. Честный итог: все шесть задач
обработаны, каждая ровно одним worker'ом, очередь пуста. Наивная реализация
«peek головы → обработать → delete головы» пропускает двойное взятие: оба
worker'а читают одну и ту же голову до удаления.

## 3. Наивное решение и почему оно ломается

```text
task = peek_head(queue)
execute(task)
delete_head(queue)
```

Между чтением и удалением — окно гонки: второй worker читает ту же голову.
Правильный ответ: **«вернуть и удалить голову» должно быть одной атомарной
операцией** — выхваченная задача исчезает для остальных в момент забора.

## 4. Решение на HurriCache

- Один `QUEUE`-контейнер на очередь задач — FIFO по построению.
- Producer: `push_tail` — добавление в хвост (одно или пачкой).
- Worker: `pop_head` — атомарно возвращает и удаляет голову. Два worker'а,
  вызвавшие pop одновременно, получают разные задачи: вторая голова — уже
  следующая.
- Пустая очередь — не ошибка: `pop_head` возвращает пустое значение (или
  `NotFound`, если ключа нет) — это сигнал «работы нет», worker ждёт следующего
  poll-цикла.

Заметка о семантике: pop — это at most once на задачу: выхваченная задача для
других уже удалена, но упавший после забора worker теряет её. Для надёжной
обработки см. рецепт 13 (job scheduler с явным re-queue) и ограничения ниже.

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    P[Producer] --> T["push_tail задачи"]
    T --> Q[QUEUE FIFO]
    W[Worker] --> R[pop_head]
    R --> E{Очередь пуста?}
    E -- нет --> X["Обработать задачу"]
    X --> R
    E -- да --> Z["Нет работы: следующий poll"]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant P as Producer
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant HC as HurriCache

    P->>HC: push_tail(task-4..task-6)
    par гонка за головой
        W1->>HC: pop_head
        W2->>HC: pop_head
    end
    HC-->>W1: task-1
    HC-->>W2: task-2
    Note over W1,W2: разные задачи, дублей нет
    W1->>HC: pop_head → task-3
    W2->>HC: pop_head → task-4
    W1->>HC: pop_head → пусто
    Note over HC: очередь исчерпана
```

## 7. Код Python

Полный пример: [`examples/python/task-claiming/main.py`](../examples/python/task-claiming/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
try:
    task = cache.pop_head(TASKS)
except KeyNotFoundError:
    task = None
if task is None or task.value is None:
    idle += 1  # empty queue is a normal outcome, not an error
    time.sleep(0.05)
    continue
idle = 0
done.append(task.value.decode())
```

## 8. Код Go

Полный пример: [`examples/go/task-claiming/main.go`](../examples/go/task-claiming/main.go).
Запуск: `go run ./task-claiming` из каталога `examples/go`.
Ключевой фрагмент:

```go
task, err := c.PopHead(ctx, tasksKey, hurricache.Options{})
if err != nil {
    if status.Code(err) == codes.NotFound {
        idle++
        time.Sleep(50 * time.Millisecond)
        continue
    }
    return nil, fmt.Errorf("%s pop: %w", name, err)
}
if task.IsNone() {
    idle++ // empty queue is a normal outcome, not an error
    time.Sleep(50 * time.Millisecond)
    continue
}
```

## 9. Разбор ошибок и граничных случаев

- **Двойное взятие одной задачи** — исключено: `pop_head` атомарен, голову
  получает ровно один вызов; второй получает следующую (или пусто).
- **Пустая очередь** — штатная ветка: пустое значение из `pop_head`, а не
  ошибка; отсутствующий ключ — `KeyNotFoundError` / `codes.NotFound` (очередь
  ещё не создана). Различайте их: первое — «работы нет», второе — «очереди нет».
- **Падение worker'а после pop** — задача потеряна: pop удалил её до
  исполнения. Если потеря недопустима, используйте подход рецепта 13
  (in-flight записи + возврат по таймауту).
- **Producer добавляет во время разбора** — штатно: новые задачи встают в
  хвост и будут взяты следующими pop'ами; гонки «добавление vs забор» нет.
- **Первое создание очереди** — `create_queue` с начальным набором; `push_tail`
  без контейнера вернёт `KeyNotFoundError` / `codes.NotFound`.

## 10. Ограничения и гарантии

- Семантика — **at most once на задачу**: атомарный pop убирает дубли, но не
  восстанавливает задачу после падения worker'а. «Exactly once» не заявляется.
- Это не замена durable-брокеру: HurriCache координирует атомарный забор из
  оперативной очереди; долговечность задач и результатов — на хранилище
  приложения.
- Порядок — FIFO по времени добавления; приоритетов у QUEUE нет — для
  приоритетных очередей см. рецепт 7.
- `pop_head` по одной задаче за вызов; для пачек используйте диапазонные
  операции над LIST/VECTOR (get_and_delete range), сохраняя ту же атомарность
  забора.
