# Рецепт 25. Service-Owned Counters: счётчик пишет только сервис-владелец

## 1. Проблема

Сервис метрик публикует счётчики (запросы, ошибки, события), которые читают
многие потребители. Инвариант: инкременты применяет только сервис-владелец —
случайная запись из чужого кода не должна исказить метрику. При этом читатели
(дашборды) должны видеть значение большую часть времени. Семантика `clientid` —
в [преамбуле](README.ru.md).

## 2. Конкурентный сценарий

Сервис (id=42) владеет счётчиком `metrics:api`. Во время его рабочего
«захода» (burst) чужой сервис (id=7) пытается инкрементировать и прочитать
счётчик. Честный итог: чужая запись отклонена (`PermissionDenied`), чтение
разрешено (владение — это контроль записи); применились только инкременты
владельца, итог доступен всем.

## 3. Наивное решение и почему оно ломается

```text
# "счётчик пишет только сервис метрик" — конвенция
atomic_add(counter, 1)   # из любого сервиса: движок не возражает
```

Атомарность инкремента решает гонки, но не право записи: чужой сервис
технически может писать, и искажение неотличимо от штатных инкрементов.
Правильный ответ: запись — только под владением сервиса (`client_id`), и
владение **короткими захватами**, чтобы не отрезать читателей надолго.

## 4. Решение на HurriCache

- Работа по схеме burst: `lock(counter, WRITE_LOCK, duration, client_id=svc)`
  → серия `atomic_add` → `unlock`. Внутри burst пишет только владелец; чужие
  читают свободно (WRITE_LOCK закрывает только запись).
- Читатели не блокируются никогда: дашборды видят итог в любой момент. Burst,
  а не постоянный hold, нужен не ради читателей, а чтобы окно владения было
  коротким: падение сервиса освобождает счётчик почти сразу (плюс истечение
  `duration` как страховка). Для непрерывного владения см. рецепт 27.
- Чужая запись во время burst — `PermissionDeniedError` /
  `codes.PermissionDenied`: нарушение видно сразу.

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    S[Сервис id=42] --> L["lock WRITE counter"]
    L --> A["atomic_add ×N с client_id=42"]
    A --> U["unlock"]
    U --> R[Читатели: свободный get]
    X[Чужой id=7] --> D["add во время burst"]
    D --> P[PermissionDenied]
    X --> G["get во время burst"]
    G --> OK[OK: чтение открыто]
    L -- истёк до unlock --> F["Ключ свободен сам: burst не висит вечно"]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant S as Metrics Svc (id=42)
    participant X as Foreign (id=7)
    participant HC as HurriCache

    S->>HC: lock WRITE counter client_id=42
    S->>HC: add +3 → OK
    X->>HC: add +100 client_id=7
    HC-->>X: PermissionDenied
    X->>HC: get client_id=7
    HC-->>X: OK: чтение открыто
    S->>HC: add +4 → OK
    S->>HC: unlock client_id=42
    X->>HC: get → 7 OK
    Note over S,X: итог = только инкременты владельца
```

## 7. Код Python

Полный пример: [`examples/python/service-owned-counters/main.py`](../examples/python/service-owned-counters/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
assert cache.lock(COUNTER, lock_type=LockType.WRITE_LOCK, lock_duration=5,
                  client_id=SVC) == LockStatus.OK
cache.add(COUNTER, delta=3, client_id=SVC)
# during the burst, a foreign service can read but not write
assert int(cache.get(COUNTER, client_id=OTHER).value) == 3
try:
    cache.add(COUNTER, delta=100, client_id=OTHER)
    raise AssertionError("foreign write must be denied during the burst")
except PermissionDeniedError:
    pass
cache.add(COUNTER, delta=4, client_id=SVC)
assert cache.unlock(COUNTER, client_id=SVC) == LockStatus.OK
```

## 8. Код Go

Полный пример: [`examples/go/service-owned-counters/main.go`](../examples/go/service-owned-counters/main.go).
Запуск: `go run ./service-owned-counters` из каталога `examples/go`.
Ключевой фрагмент:

```go
// during the burst, a foreign service can read but not write
if v, err := client.Get(ctx, counterKey, withID(otherID)); err != nil {
    fmt.Fprintln(os.Stderr, "foreign read must be allowed, got:", err)
    os.Exit(1)
} else if n, _ := v.Int64(); n != 3 {
    fmt.Fprintln(os.Stderr, "foreign read must see the mid-burst value 3, got", n)
    os.Exit(1)
}
if _, err := client.Add(ctx, counterKey, 100, withID(otherID)); err == nil || status.Code(err) != codes.PermissionDenied {
    fmt.Fprintln(os.Stderr, "foreign write must be denied, got:", err)
    os.Exit(1)
}
```

## 9. Разбор ошибок и граничных случаев

- **Чужая запись во время burst** — `PermissionDeniedError` /
  `codes.PermissionDenied`: метрика не искажается, а попытка видна сразу.
- **Чужое чтение во время burst** — разрешено: читатели видят текущее
  значение в любой момент (под WRITE_LOCK закрыта только запись). Если пачка
  не должна наблюдаться «наполовину» — берите GLOBAL на время burst.
- **Падение сервиса посреди burst** — блокировка истекает по `duration`,
  счётчик освобождается сам; часть пачки применена (атомарность —
  на инкремент, не на пачку).
- **Чужой `lock` во время burst** — `CANT_LOCK`: претендент ждёт `unlock`
  или истечения.
- **Забытый `unlock`** — истечение `duration` само освобождает ключ; всё же
  снимайте явно: читатели ждут меньше.

## 10. Ограничения и гарантии

- Атомарность — на один инкремент; пачка инкрементов burst'а — не транзакция:
  после падения mid-burst применена её часть. Нужна «вся пачка или ничего» —
  агрегируйте локально и пишите одним значением под burst'ом.
- Это не ACL: `client_id` самозаявлен (см. преамбулу) — защита от ошибок
  добросовестных сервисов.
- Читатели доступ не теряют ни на секунду (под WRITE_LOCK чтение открыто);
  длительность burst ограничивайте ради быстрого освобождения при сбое, а не
  ради читателей.
- «Exactly once» инкремента не заявляется: ретрай сбойного `add` после
  применения удвоит инкремент; дедупликация — рецепт 12.
