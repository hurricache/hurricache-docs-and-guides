# Рецепт 16. Frequency Capping: не больше CAP показов на пользователя в окне

## 1. Проблема

Рекламная платформа крутит кампании нескольких арендаторов (tenant'ов). Кап
частоты: не больше CAP показов одному пользователю в окне (например, 5 в
минуту) — иначе пользователь раздражается, а арендатор сжигает бюджет.
Показывают несколько рекламных серверов одновременно, поэтому счётчик должен
быть общим. Дополнительное требование — мультитенантность: один и тот же
пользователь в разных tenant'ах капится независимо, чужие показы не влияют.

## 2. Конкурентный сценарий

Два рекламных сервера получают по 4 запроса на показ пользователю `u-1` в
tenant-a (кап 5). Честный исход: ровно 5 показов, 3 отказа. Рядом tenant-b
показывает тому же `u-1` — у него свой кап, независимый от tenant-a. Наивное
«прочитать счётчик → если меньше капа, показать и инкрементировать» пропускает
6–7 показов на гонке: оба сервера читают 4 и решают «можно».

## 3. Наивное решение и почему оно ломается

```text
count = read(counter)
if count < CAP:
    show(); write(counter, count + 1)
else:
    skip()
```

Проверка и инкремент разнесены — кап пробивается ровно на число параллельных
серверов. Правильный ответ: **решение выводится из результата самого атомарного
инкремента**, без отдельной проверки. А изоляция арендаторов делается
пространством ключей, а не отдельными счётчиками вручную.

## 4. Решение на HurriCache

- Ключ счётчика — `fc:<tenant>:<user>`: префикс tenant'а изолирует пространства
  данных арендаторов естественным образом — один и тот же `user` в разных
  tenant'ах имеет независимые счётчики.
- Решение о показе — только по возвращаемому значению `atomic_add(+1)`: оно
  **старое** (pre-increment), и показываются ровно вызовы со значением
  `< CAP`. Атомарность гарантирует ровно CAP допущенных при любом числе
  серверов.
- Самосброс окна: первый показ окна создаёт ключ с `ttl` = окно капа. По
  истечении TTL ключ исчезает, и кап открывается заново с чистого счётчика.
  Гонка создания решается `ALREADY_EXISTS` — проигравший делает `atomic_add`.

Заметка о пересчёте: отклонённые показы тоже инкрементируют счётчик — окно
закрывается чуть раньше при всплеске. Для frequency capping это допустимая (и
часто желаемая) семантика.

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    A[Запрос показа user tenant] --> K["ключ = fc:tenant:user"]
    K --> B["prev = atomic_add counter, 1"]
    B --> C{prev < CAP?}
    C -- да --> D[Показать]
    C -- нет --> E[Отказать: кап]
    B -- NOT_FOUND --> F["create counter, 1, ttl=window"]
    F -- создан --> D
    F -- ALREADY_EXISTS --> B
    G[TTL истёк] --> H[Ключ исчез: новое окно с нуля]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant A1 as AdServer 1 (4 запроса)
    participant A2 as AdServer 2 (4 запроса)
    participant B as AdServer (tenant-b)
    participant HC as HurriCache

    par гонка за кап tenant-a
        A1->>HC: atomic_add(fc:tenant-a:u-1, 1) → prev=0..4
        A2->>HC: atomic_add(fc:tenant-a:u-1, 1) → prev=2..7
    end
    Note over A1,A2: ровно 5 показов, 3 отказа
    B->>HC: atomic_add(fc:tenant-b:u-1, 1) → свой счётчик
    HC-->>B: кап tenant-b независим
    HC-->>A1: TTL истёк: окно открыто заново
```

## 7. Код Python

Полный пример: [`examples/python/frequency-capping/main.py`](../examples/python/frequency-capping/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
def show_ad(cache, tenant: str, user: str) -> bool:
    """True if this impression fits the cap. Decision by pre-increment value."""
    key = counter_key(tenant, user)
    try:
        return cache.add(key, delta=1) < CAP
    except KeyNotFoundError:
        # first impression in the window: create the counter with the window TTL
        try:
            cache.create(key, value=Variant.of_long(1), ttl=WINDOW_MS)
            return True
        except HurriCacheRpcError as e:
            if e.code != grpc.StatusCode.ALREADY_EXISTS:
                raise
            return cache.add(key, delta=1) < CAP
```

## 8. Код Go

Полный пример: [`examples/go/frequency-capping/main.go`](../examples/go/frequency-capping/main.go).
Запуск: `go run ./frequency-capping` из каталога `examples/go`.
Ключевой фрагмент:

```go
prev, err := c.Add(ctx, key, 1, hurricache.Options{})
if err == nil {
    n, cerr := toInt64(prev)
    return cerr == nil && n < cap, cerr // pre-increment value decides
}
if status.Code(err) != codes.NotFound {
    return false, err
}
// first impression in the window -> create with the window TTL
```

## 9. Разбор ошибок и граничных случаев

- **Пробитие капа при всплеске** — невозможно: допуск определяется атомарным
  инкрементом; параллельные вызовы получают строго разные значения.
- **Гонка создания окна** — проигравший `create` получает `ALREADY_EXISTS` и
  делает `atomic_add`; окно может стартовать сразу со значения 2 — корректно.
- **Отличие NOT_FOUND от ошибок транспорта** — `KeyNotFoundError` /
  `codes.NotFound` открывает окно; транспортный сбой — ретрай по политике
  приложения.
- **Запросы на границе окон** — часть попадёт в старое окно, часть в новое;
  для fixed window это ожидаемо. Нужна плавность — скользящее окно из
  подоконных счётчиков поверх тех же примитивов.
- **Старый окно-ключ живёт рядом с новым** — нет: ключ один на пару
  (tenant, user), после TTL его нет, новый create — тот же ключ.

## 10. Ограничения и гарантии

- Это **fixed window**: на границе окон возможен кратковременный двойной кап
  (конец старого + начало нового). Строгий скользящий кап — серией подоконных
  счётчиков, за рамками рецепта.
- Мультитенантность здесь — **пространство ключей с префиксом tenant'а**, а не
  ACL: любой клиент, знающий ключ, может писать в чужое пространство. Для
  защиты записи между арендаторами см. рецепт 24 (Tenant Data Write Protection).
- Точность окна — точность TTL движка (на release-сборке; debug-сборку на
  TTL-кейсах не используйте).
- Ключей много (по одному на пару tenant+user): это штатное шардирование —
  горячие пары живут независимо, глобального «узкого» счётчика нет.
