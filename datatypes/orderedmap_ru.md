# OrderedMap (вес + payload)

Фирменный контейнер HurriCache: ключ + вес + payload в одной структуре с общим TTL.
Заменяет идиому Redis «sorted set для порядка + hash для данных» — порядок и содержимое
обновляются одной операцией и живут под одним TTL, без прикладного клея между двумя
ключами.

Применение: кандидаты маршрутизации с весом и метаданными, прайс-листы, рейтинги
с атрибутами, отложенные задачи с телом.

## Java API

| Метод | Что делает | Применение |
|---|---|---|
| `createOrderedMap(key, map, ttl?)` → `KeyHintData` | Создать с начальным содержимым (`OrderedPayload` = ключ+вес → `Variant`) | |
| `addElementOrderedMap(key, orderedKey, value)` → `Integer` | Добавить/обновить элемент | |
| `incrementOrder(key, OrderedPayload(key, curWeight), delta)` → `Boolean` | Атомарный инкремент/декремент веса, payload сохраняется; выход за uint64 → `OUT_OF_RANGE` | Рейтинги/приоритеты с атрибутами |
| `update(key, OrderedPayload(key, curWeight), newWeight)` → `Boolean` | Абсолютный вес, payload сохраняется | Переупорядочивание без потери данных |
| `getOrderedMap(key)` → `Map<OrderedPayload, Variant>` | Прочитать целиком | |
| `getElementInRangeOrderedMap(key, from, to, reverse)` → `Map<OrderedPayload, Variant>` | Прочитать диапазон весов | Топ-N кандидатов, выборка по приоритету |
| `getAndDeleteElementInRangeOrderedMap(key, from, to, reverse)` → `Map<OrderedPayload, Variant>` | Атомарно прочитать и удалить диапазон весов | Забрать готовые задачи с телами |
| `getInContainer(key, orderedKey)` → `Variant` | Точечное чтение payload | |
| `removeFromContainerByKey(key, orderedKey)` → `Integer` | Удалить элемент | |
| `addInContainer` / остальные `*InContainer` | Атомики по полям | Счётчики внутри элементов |
| `getSize(key)` → `Integer` | Количество элементов | |

## Запуск примера на Java

Запустите standalone-ноду и установите Java SDK по инструкции
[быстрого старта](../getting-started/getting_started_ru.md). Из корня репозитория
запустите [OrderedMapExample.java](java/src/main/java/com/hurricache/examples/OrderedMapExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.OrderedMapExample'
```

По умолчанию пример подключается к `127.0.0.1:50000`. Для подключения к другому
адресу задайте `HURRICACHE_HOST` или `HURRICACHE_PORT`.

При каждом запуске пример создаёт новую карту с TTL пять минут и задачами на
логические отметки времени `10`, `20` и `30`. ID и время запуска образуют ключ
`OrderedPayload`, а тело задачи хранится в значении `Variant`. Один вызов
`getAndDeleteElementInRangeOrderedMap` забирает задачи вместе с телами из диапазона
`1..20` включительно. При повторном вызове диапазон уже пуст, а задача на время
`30` остаётся запланированной.

```text
Claimed due jobs: [job-1@10=send reminder, job-2@20=refresh report]
Second claim: []
Still scheduled: [job-3@30=export summary]
```

Планирование по временным меткам и возврат задач в очередь показаны в
[рецепте планировщика задач](../patterns-and-recipes/workflows/job-scheduler.ru.md).

## Замечания

- `OrderedPayload` объединяет ключ элемента и его вес — элемент адресуется парой
  (ключ, вес).
- Один TTL на контейнер: порядок и payload не расходятся по времени жизни.
- Вес — uint64; порядок чтения — по возрастанию веса.
