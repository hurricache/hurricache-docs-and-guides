# Рецепт 18. Service Discovery & Health Registry: зарегистрирован ≠ жив

## 1. Проблема

Клиентам сервиса нужен список живых инстансов для балансировки. Инстанс может
умереть молча — запись о регистрации при этом никуда не денется, и клиенты
продолжат ходить на мёртвую ноду. Нужна модель, где регистрация и здоровье —
разные вещи: список участников стабилен, а живость доказывается heartbeat'ом и
умирает сама по таймауту.

## 2. Конкурентный сценарий

Два инстанса `i-1` и `i-2` сервиса payments зарегистрированы и шлют
heartbeat'ы одновременно. Затем `i-2` умирает молча. Честный итог: discovery
возвращает только `i-1`; после возвращения `i-2` (повторная регистрация) —
снова оба. Наивная модель «один список инстансов, инстанс сам себя удаляет при
остановке» не переживает молчаливую смерть: мёртвая запись остаётся в списке
навсегда.

## 3. Наивное решение и почему оно ломается

```text
on_start:  instances.add(me)
on_stop:   instances.remove(me)   # не вызывается при падении
discover:  return instances
```

Молчаливая смерть не вызывает `on_stop` — мёртвый инстанс навсегда в списке.
Правильный ответ: **здоровье — отдельная сущность с TTL**, обновляемая
heartbeat'ом; discovery = «зарегистрирован ∩ жив», и пересечение вычисляется
при чтении.

## 4. Решение на HurriCache

- `SET` `svc:<name>:instances` — зарегистрированные id инстансов. Добавление
  идемпотентно (сет дедуплицирует); членство не зависит от heartbeat'ов.
- На каждый инстанс — отдельный alive-ключ `alive:<id>` с TTL: heartbeat —
  `set_ttl` на новый срок. Ключ исчезает сам, если heartbeat'ы прекратились —
  это и есть «молчаливая смерть».
- Discovery: `get_set` + фильтр `exist_key(alive:<id>)` — возвращаются только
  живые. Проверка делается при чтении, поэтому смерть видна первому же
  читателю после истечения TTL.
- Повторная регистрация — тот же `register`: сет не раздувается (дедуп),
  alive-ключ создаётся заново (или продлевается `set_ttl`).

Сравнение с рецептом 14: там живость — weight последнего heartbeat'а в
OrderedSet (окно устаревания без TTL); здесь — отдельный TTL-ключ на инстанс
и фильтр по `exist_key`. Выбирайте по форме запроса: «кто свежий диапазоном»
(14) против «зарегистрирован и жив» (18).

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    R[Регистрация] --> S["add_element_unordered SET"]
    R --> K["create alive:id с TTL"]
    H[Heartbeat] --> T["set_ttl alive:id новый срок"]
    T -- NOT_FOUND --> D[Инстанс мёртв: re-register]
    X[Discovery] --> M["get_set"]
    M --> F{"exist_key alive:id?"}
    F -- да --> L[В список живых]
    F -- нет --> O[Отфильтрован]
    G[TTL истёк] --> O
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant I1 as Instance i-1
    participant I2 as Instance i-2
    participant C as Client (discovery)
    participant HC as HurriCache

    I1->>HC: add to SET + create alive:i-1 ttl=1s
    I2->>HC: add to SET + create alive:i-2 ttl=1s
    par heartbeat'ы
        I1->>HC: set_ttl(alive:i-1) ×N
        I2->>HC: set_ttl(alive:i-2) ×N
    end
    Note over I2: i-2 умер молча
    HC-->>HC: TTL alive:i-2 истёк
    C->>HC: get_set → [i-1, i-2], exist_key(i-1)=да, exist_key(i-2)=нет
    HC-->>C: живые: [i-1]
```

## 7. Код Python

Полный пример: [`examples/python/service-discovery/main.py`](../examples/python/service-discovery/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
def heartbeat(cache, instance: str) -> str:
    try:
        cache.set_ttl(alive_key(instance), ttl=ALIVE_TTL_MS)
        return "alive"
    except KeyNotFoundError:
        return "dead"

def discover(cache) -> list[str]:
    """Registered instances whose alive key still exists."""
    members = cache.get_set(SET)
    return sorted(m.value.decode() for m in members
                  if cache.exist_key(alive_key(m.value.decode())))
```

## 8. Код Go

Полный пример: [`examples/go/service-discovery/main.go`](../examples/go/service-discovery/main.go).
Запуск: `go run ./service-discovery` из каталога `examples/go`.
Ключевой фрагмент:

```go
alive, err := c.ExistKey(ctx, aliveKey(string(b)), hurricache.Options{})
if err != nil {
    return nil, err
}
if alive {
    out = append(out, string(b))
}
```

## 9. Разбор ошибок и граничных случаев

- **Молчаливая смерть** — штатно: alive-ключ истекает, инстанс выпадает из
  discovery без какого-либо кода на его стороне.
- **Heartbeat по умершему ключу** — `set_ttl` вернёт `KeyNotFoundError` /
  `codes.NotFound` → инстанс должен пройти `register` заново (не молча
  продолжать: записи в SET уже нет смысла без alive-ключа... наоборот, членство
  в SET сохраняется — достаточно пересоздать alive-ключ).
- **Повторная регистрация** — идемпотентна: SET дедуплицирует члена, alive-ключ
  пересоздаётся/продлевается. Дублей в SET не будет.
- **Моргание при большом TTL-лаг** — если TTL истекает с задержкой (debug-
  сборка), мёртвый инстанс виден дольше; на release точность нормальная.
  Выбирайте TTL больше 2–3 интервалов heartbeat'а.
- **Первое создание** — контейнер `create_set`; `add_element_unordered` без
  контейнера вернёт `KeyNotFoundError` / `codes.NotFound`.

## 10. Ограничения и гарантии

- Живость — **приблизительная с задержкой до TTL**: только что умерший инстанс
  виден живым до истечения его TTL. Это не детектор сбоев реального времени.
- Discovery — N+1 вызовов (`get_set` + `exist_key` на члена): для сотен
  инстансов кэшируйте результат на клиенте или переходите на модель рецепта 14.
- Членство в SET не чистится автоматически: «холодные» записи умерших навсегда
  инстансов удаляйте отдельным проходом сверщика.
- «Exactly once» heartbeat'а не требуется: повторный heartbeat просто продлевает
  TTL — идемпотентно по смыслу.
