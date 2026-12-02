# ArrayList (vector)

Список с произвольным доступом по индексу. Помимо операций с концами поддерживает
чтение, вставку, замену и удаление по позиции.

Применение: упорядоченные коллекции с доступом по позиции, ринг-буферы, таблицы
состояния по индексу.

## Java API

| Метод | Что делает | Применение |
|---|---|---|
| `createVector(key, values, ttl?)` → `KeyHintData` | Создать вектор с начальным содержимым | |
| `getVector(key)` → `List<Variant>` | Прочитать целиком | |
| `getAt(key, pos)` → `Variant` | Чтение по индексу с нумерацией от нуля | Аналог `LINDEX` |
| `getRange(key, from, to)` → `List<Variant>` | Чтение диапазона | Аналог `LRANGE` |
| `insertAt(key, pos, value)` → `Integer` | Вставка по позиции | |
| `insertBefore(key, pos, value)` / `insertAfter(key, pos, value)` → `Integer` | Вставка до/после позиции | Аналог `LINSERT` |
| `exchangeInContainer(key, pos, value)` → `Number` | Атомарно заменяет числовой элемент по индексу и возвращает его прежнее значение | Аналог `LSET` для чисел |
| `removeAt(key, pos)` → `Integer` | Удаление по позиции | |
| `popAt(key, pos)` → `Variant` | Атомарно прочитать и удалить по позиции | |
| `getAndDeleteVectorElementsInRange(key, from, to)` → `List<Variant>` | Прочитать и удалить диапазон | |
| `pushHead` / `pushTail` / `popHead` / `popTail` | Операции с концами | Как у LinkedList |
| `getSize(key)` → `Integer` | Длина | |

## Запуск примера на Java

Запустите standalone-ноду и установите Java SDK по инструкции
[быстрого старта](../getting-started/getting_started_ru.md). Из корня репозитория
запустите [ArrayListExample.java](java/src/main/java/com/hurricache/examples/ArrayListExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.ArrayListExample'
```

По умолчанию пример подключается к `127.0.0.1:50000`. Для подключения к другому
адресу задайте `HURRICACHE_HOST` или `HURRICACHE_PORT`.

При каждом запуске пример создаёт новый вектор `[10, 20, 30]` из значений int64
с TTL пять минут. `getAt` читает второй элемент, у которого индекс `1`.
`exchangeInContainer` заменяет этот элемент на `25` и возвращает его прежнее
значение. `getVector` читает весь вектор для проверки результата.

```text
Index 1 before replacement: 20
Previous value returned by exchangeInContainer: 20
Updated vector: [10, 25, 30]
```

## Замечания

- Вставка/удаление в середине — O(n); для интенсивных операций с концами лучше LinkedList.
- TTL назначается на контейнер целиком.
