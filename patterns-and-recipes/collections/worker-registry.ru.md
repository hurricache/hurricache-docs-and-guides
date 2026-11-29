# Рецепт 14. Distributed Worker Registry: живость по heartbeat-весу без reaper'а

## 1. Проблема

Координатору нужен актуальный список живых worker'ов, чтобы раздавать работу
только им. Worker может умереть молча (процесс убит, сеть отвалилась) — явного
«я ухожу» не будет. Требуется реестр, где живость определяется по признакам
жизни, а не по явной отписке, и мёртвые участники отсеиваются сами, без
отдельного «чистильщика».

## 2. Конкурентный сценарий

Два worker'а регистрируются и шлют heartbeat'ы одновременно. Затем worker-2
замолкает (умер). Честный итог: до тишины оба видны живыми, после окна
устаревания жив только worker-1. Наивная реализация «список в одном ключе:
прочитать → добавить/удалить себя → записать» гоняется на записи и не решает
молчаливую смерть: запись мёртвого worker'а остаётся навсегда.

## 3. Наивное решение и почему оно ломается

```text
members = read(registry)
if alive: members.add(me); write(registry, members)
on_shutdown: members.remove(me); write(registry, members)
```

Две проблемы: read-modify-write над общим списком теряет обновления на гонке,
а молчаливая смерть не вызывает `on_shutdown` — мёртвый член остаётся в
списке вечно. Правильный ответ: **живость — производная от времени последнего
heartbeat'а**, хранимого атомарно обновляемым, а не явный флаг.

## 4. Решение на HurriCache

- Один `ORDERED_SET` на реестр: элемент — id worker'а, weight — время
  последнего heartbeat'а (epoch ms). Упорядоченность по weight делает «хвост»
  сета — самых свежих — читаемым одним диапазоном.
- Heartbeat: `increment_order` с точным селектором `(worker, текущий_weight)`
  и delta до «сейчас» — атомарно сдвигает вес на сервере. Ретрай на гонке —
  как в таблице лидеров: перечитать вес и повторить.
- Живость: `get_element_in_range_ordered_set(pos=now-STALE, end=MAX)` — кто
  heartbeat'ил в окне, тот жив. Молчун просто выпадает из диапазона — reaper
  не нужен.
- Регистрация — `add_element_with_weight` с weight = now (контейнер создаётся
  первой записью через `create_ordered_set`).

Почему не TTL на ключ: TTL в движке — на ключ целиком, а реестр — это
множество участников в одном ключе. Окно устаревания по weight играет роль
«TTL на члена множества»: устаревший член не удаляется, а перестаёт попадать в
выборку живых. Дизайн с отдельным TTL-ключом на участника показан в рецепте 18
(service discovery).

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    R[Регистрация] --> A["add_element_with_weight worker now"]
    H[Heartbeat] --> B["increment_order worker weight → now"]
    B -- NOT_FOUND --> C["Вес сдвинут: перечитать и повторить"]
    C --> B
    L[Кто жив?] --> Q["get_range pos=now-STALE end=MAX"]
    Q --> D[Список живых]
    M[Worker замолчал] --> O["Его weight устарел: вне диапазона"]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant K as Coordinator
    participant HC as HurriCache

    W1->>HC: add_element_with_weight(w1, now)
    W2->>HC: add_element_with_weight(w2, now)
    par heartbeat'ы
        W1->>HC: increment_order(w1@t1, delta) → OK
        W2->>HC: increment_order(w2@t1, delta) → OK
    end
    Note over W2: worker-2 умер, heartbeat'ов нет
    K->>HC: get_range(now-STALE..MAX)
    HC-->>K: только worker-1
```

## 7. Код Python

Полный пример: [`examples/python/worker-registry/main.py`](../examples/python/worker-registry/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
def heartbeat(cache, worker: str) -> str:
    """Move the worker's weight to now. Exact selector, retry on race."""
    while True:
        w = current_weight(cache, worker)
        if w is None:
            return "unregistered"
        delta = now_ms() - w
        if delta == 0:
            return "alive"
        try:
            cache.increment_order(
                WORKERS, element_key=OrderedPayload.of(worker.encode(), order=w), delta=delta)
            return "alive"
        except KeyNotFoundError:
            continue  # weight moved concurrently -> re-read
```

## 8. Код Go

Полный пример: [`examples/go/worker-registry/main.go`](../examples/go/worker-registry/main.go).
Запуск: `go run ./worker-registry` из каталога `examples/go`.
Ключевой фрагмент:

```go
_, err = c.IncrementOrder(ctx, workersKey,
    hurricache.OrderedPayload{Payload: hurricache.Payload{Data: []byte(worker)}, Order: &w},
    int64(delta), hurricache.Options{})
if err == nil {
    return "alive", nil
}
if status.Code(err) != codes.NotFound {
    return "", err
}
// weight moved concurrently -> re-read
```

## 9. Разбор ошибок и граничных случаев

- **Молчаливая смерть** — штатный случай: heartbeat'ы прекращаются, weight
  устаревает, worker выпадает из выборки живых через STALE. Удалять запись
  не обязательно — она безвредно остаётся «холодной».
- **Устаревший селектор heartbeat (NOT_FOUND)** — рабочая гонка: вес сдвинут
  другим heartbeat'ом того же worker'а (например, после рестарта с другой
  ноды). Перечитайте вес и повторите — как в рецепте 8.
- **Двойная регистрация одного id** — `(weight, payload)` составляет
  идентичность: повторный `add_element_with_weight` с другим весом создаст
  вторую запись для того же id. Регистрируйте один раз при старте; рестарт с
  новым весом дождитесь устаревания старой записи (или удаляйте старую точным
  селектором).
- **Погрешность часов** — окно STALE должно быть больше разброса часов нод и
  интервала heartbeat'а, иначе живой worker моргнёт «мёртвым».
- **Время heartbeat'а — клиентское**: delta считается на клиенте до вызова,
  итоговый вес — момент вычисления, а не применения на сервере. При узких
  окнах STALE закладывайте сетевую задержку в окно (или шлите абсолютное
  время через `new_order`-стиль обновления, а не delta).
- **Перечитка веса при heartbeat** — чтение полного диапазона для поиска своей
  записи — O(n) на heartbeat при большом числе worker'ов; для тысяч участников
  шардируйте реестр по префиксу id.

## 10. Ограничения и гарантии

- Живость — **приблизительная и отложенная на окно STALE**: только что умерший
  worker числится живым до конца окна. Это не детектор сбоев реального
  времени.
- «Холодные» записи мёртвых worker'ов остаются в сете: при долгой жизни
  реестра подчищайте их отдельным проходом (диапазон `(-inf, now-STALE)` с
  удалением по точным селекторам).
- «Exactly once» heartbeat'а не требуется и не заявляется: повторный heartbeat
  идемпотентен по смыслу (просто свежий weight).
- Сет не хранит метаданных worker'а (адрес, capacity) — только id и живость;
  метаданные держите отдельным ключом на участника.
