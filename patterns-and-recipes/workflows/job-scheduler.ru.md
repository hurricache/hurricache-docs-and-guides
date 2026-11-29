# Рецепт 13. Distributed Job Scheduler: задания с payload, ретрай при сбое

## 1. Проблема

Фоновые задания (отправка письма, отчёт, синхронизация) ставятся в расписание
несколькими producer'ами и разбираются пулом worker'ов. Задание должно быть
выполнено ровно один раз, но при сбое исполнения его нужно вернуть в очередь с
отсрочкой — иначе теряется работа. Отличие от простого отложенного списка: у
задания есть payload (что именно делать), и worker должен получить его вместе
с забором задачи.

## 2. Конкурентный сценарий

Четыре задания: три доступны сразу, одно (`job-c`) через 300 мс, и `job-flaky`,
который падает при первом выполнении. Два worker'а конкурируют за просроченные
задания. Честный итог: каждое задание выполнено ровно одним worker'ом ровно
один раз; `job-flaky` после сбоя возвращён в очередь с backoff'ом и завершён
со второй попытки; очередь пуста. Наивное «прочитать список → выполнить →
удалить выполненное» даёт двойное выполнение на гонке.

## 3. Наивное решение и почему оно ломается

```text
due = read_due(queue, now)
for job in due:
    execute(job)
    delete(queue, job)
```

Чтение и удаление разнесены — два worker'а читают один диапазон и выполняют
одни задания дважды. Правильный ответ: **забор и удаление должны быть одной
атомарной операцией**, а payload задания должен приходить вместе с забором —
иначе за ним потребуется отдельный (незащищённый) поход.

## 4. Решение на HurriCache

- Один `ORDERED_MAP` на расписание: ключ — id задания, weight — `execute_at`
  (epoch ms), значение — payload. OrderedMap даёт упорядоченность по времени
  исполнения и хранит payload вместе с заданием.
- Worker: `get_and_delete_element_in_range_ordered_map(pos=0, end=now)` —
  атомарно возвращает пары `(ключ, значение)` и удаляет их. Два worker'а
  получают непересекающиеся множества — дубли исключены построением.
- Сбой исполнения — прикладное событие: worker сам возвращает задание вызовом
  `add_element_ordered_map` с новым weight (`now + backoff`). Движок не
  «переотправляет» задания — ретрай политикой приложения, что и демонстрируется.
- Диапазон неделим: выхваченная пачка целиком принадлежит worker'у; частичного
  claim не существует.

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    P[Producer] --> S["add_element_ordered_map job_id execute_at payload"]
    S --> Q["ORDERED_MAP по weight"]
    W[Worker] --> R["get_and_delete_range 0..now"]
    R --> E{Есть задания?}
    E -- да --> X{Успех исполнения?}
    X -- да --> D[Задание выполнено]
    X -- нет --> B["re-queue: add с weight = now + backoff"]
    B --> Q
    E -- нет --> Z["Пусто: следующий poll"]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant HC as HurriCache

    W1->>HC: get_and_delete_range 0..now
    HC-->>W1: job-a, job-b, job-flaky (с payload)
    W2->>HC: get_and_delete_range 0..now
    HC-->>W2: пусто: взято W1
    Note over W1: job-flaky падает при исполнении
    W1->>HC: add_element_ordered_map(job-flaky, now+150ms, payload)
    W2->>HC: get_and_delete_range 0..now (позже)
    HC-->>W2: job-flaky, job-c
    Note over W1,W2: кто подхватит job-flaky и job-c, зависит от таймингов
    Note over W1,W2: каждое задание выполнено ровно один раз
```

## 7. Код Python

Полный пример: [`examples/python/job-scheduler/main.py`](../examples/python/job-scheduler/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
claimed = cache.get_and_delete_element_in_range_ordered_map(JOBS, pos=0, end=now_ms())
for key, payload in claimed.items():          # atomic: claimed == deleted
    job_id = key.value.decode()
    if job_id == FLAKY and not getattr(worker, "flaky_failed", False):
        # the job failed: re-queue it explicitly with a backoff weight
        worker.flaky_failed = True
        schedule(cache, job_id, RETRY_DELAY_MS, payload.value.decode())
        continue
    done.append(job_id)
```

## 8. Код Go

Полный пример: [`examples/go/job-scheduler/main.go`](../examples/go/job-scheduler/main.go).
Запуск: `go run ./job-scheduler` из каталога `examples/go`.
Ключевой фрагмент:

```go
claimed, err := c.GetAndDeleteElementInRangeOrderedMap(ctx, jobsKey,
    hurricache.Ptr(uint64(0)), hurricache.Ptr(nowMs()), false, hurricache.Options{})
// ...
if jobID == flakyJob && !flakyFailed {
    // the job failed: re-queue it explicitly with a backoff weight
    flakyFailed = true
    if err := schedule(ctx, c, jobID, retryDelayMs, string(payload)); err != nil {
        return nil, fmt.Errorf("%s requeue: %w", name, err)
    }
    continue
}
done = append(done, jobID)
```

## 9. Разбор ошибок и граничных случаев

- **Двойное выполнение** — исключено для взятого задания: забор и удаление —
  одна атомарная операция. Дубль возможен только если сам worker явно вернул
  задание (ретрай) — это управляемая повторная постановка, а не гонка.
- **Падение worker'а после забора** — задание потеряно (at most once на claim).
  Для надёжных заданий держите «in-flight»-запись с таймаутом и возвращайте
  задание сверщиком — см. ограничения.
- **Бесконечный ретрай** — политика backoff'а и потолок попыток на приложении;
  в примере — одна повторная постановка, в проде храните счётчик попыток в
  payload и отбрасывайте/эскалируйте по достижении предела.
- **Первое задание** — контейнер создаётся `create_ordered_map`; последующие
  добавляются `add_element_ordered_map` (без контейнера будет
  `KeyNotFoundError` / `codes.NotFound`).
- **Пустая выборка** — штатно: очередь просроченных пуста, worker ждёт
  следующего poll-цикла. Не путайте с транспортными ошибками.

## 10. Ограничения и гарантии

- Доставка задания — **at most once на claim**: атомарный забор убирает дубли
  между worker'ами, но не восстанавливает задание после падения worker'а.
  «Exactly once» не заявляется: надёжное исполнение строится журналом
  выполнения + сверщиком поверх этих примитивов.
- Это **не замена durable-брокеру задач**: HurriCache координирует расписание и
  атомарный claim оперативного состояния; долговечность исходных заданий и
  результатов — на системе хранения приложения.
- Точность расписания ограничена poll-интервалом worker'а и точностью часов;
  это soft real-time, не гарантия дедлайна.
- Взятие диапазона неделимо: при большом числе просроченных заданий один
  worker получит их все — масштабируйте числом worker'ов и частотой опроса.
