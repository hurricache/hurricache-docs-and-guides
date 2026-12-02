# OrderedSet (взвешенное множество)

Множество, где каждый элемент имеет вес (uint64). Элементы упорядочены по весу; один и
тот же элемент может встречаться с разными весами — такого в Redis нет. Диапазонные
чтения по весу выполняются на сервере.

Применение: рейтинги, приоритетные очереди, leader board'ы, отложенные задачи
(вес = время исполнения).

## Java API

| Метод | Что делает | Применение |
|---|---|---|
| `createOrderedSet(key, entries, ttl?)` → `KeyHintData` | Создать с начальным содержимым | |
| `addElementWithWeight(key, weight, value)` → `Integer` | Добавить элемент с весом | Аналог `ZADD` |
| `incrementOrder(key, OrderedPayload(value, curWeight), delta)` → `Boolean` | Атомарный инкремент/декремент веса; выход за uint64 → `OUT_OF_RANGE` | Аналог `ZINCRBY` по gRPC; элемент адресуется точным (значение+вес) |
| `update(key, OrderedPayload(value, curWeight), newWeight)` → `Boolean` | Установить абсолютный вес | Переупорядочивание элемента |
| `getOrderedSet(key)` → `List<OrderedVariant>` | Прочитать всё, упорядоченно по весу | Аналог `ZRANGE` |
| `getElementInRangeOrderedSet(key, from, to, reverse)` → `List<OrderedVariant>` | Читает диапазон весов включительно по возрастанию или по убыванию при `reverse=true` | Аналог `ZRANGEBYSCORE`; «задачи на ближайший час» |
| `getAndDeleteElementInRangeOrderedSet(key, from, to)` → `List<OrderedVariant>` | Атомарно прочитать и удалить диапазон | Аналог `ZPOPMIN/MAX`; забрать просроченные задачи |
| `getElementWithWeight(key, weight)` → `Variant` | Найти элемент по весу | Аналог чтения по score |
| `getAndRemoveElementWithWeight(key, weight)` → `Variant` | Атомарно забрать по весу | |
| `addInContainer(key, member, delta)` → `Number` | Атомарный инкремент по элементу | Аналог `ZINCRBY` |
| `getSize(key)` → `Integer` | Количество элементов | Аналог `ZCARD` |

## Запуск примера на Java

Запустите standalone-ноду и установите Java SDK по инструкции
[быстрого старта](../getting-started/getting_started_ru.md). Из корня репозитория
запустите [OrderedSetExample.java](java/src/main/java/com/hurricache/examples/OrderedSetExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.OrderedSetExample'
```

По умолчанию пример подключается к `127.0.0.1:50000`. Для подключения к другому
адресу задайте `HURRICACHE_HOST` или `HURRICACHE_PORT`.

При каждом запуске пример создаёт новое множество из четырёх элементов с весами
`10`, `20`, `30` и `40` и TTL пять минут. Пример читает диапазон весов от `20`
до `30` включительно сначала по возрастанию, затем по убыванию. Границы в обоих
запросах одинаковы, а порядок выдачи задаёт флаг `reverse`.

```text
Ascending weights 20..30: [ben=20, cora=30]
Descending weights 20..30: [cora=30, ben=20]
```

Обновление баллов и чтение рейтинга показаны в
[рецепте по таблицам лидеров](../patterns-and-recipes/collections/leaderboards.ru.md).

## Замечания

- `OrderedVariant` несёт и значение, и вес (`getOrder()`).
- Повторное добавление того же значения с другим весом создаёт отдельный элемент —
  дубликаты по весу допустимы (отличие от Redis, где score перезаписывается).
- TTL назначается на контейнер целиком.
- Если кроме веса нужен payload у каждого члена — смотрите OrderedMap.
