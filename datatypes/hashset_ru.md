# HashSet

Классическое множество уникальных типизированных значений. Атомарные операции
добавления/удаления членов на сервере.

Применение: теги, уникальные идентификаторы, белые/чёрные списки, membership-проверки.

## Java API

| Метод | Что делает | Применение |
|---|---|---|
| `createSet(key, members, ttl?)` → `KeyHintData` | Создать множество с начальным содержимым | |
| `addElementUnordered(key, members)` → `Integer` | Добавить элементы и вернуть число новых элементов | Аналог `SADD` |
| `getSet(key)` → `List<Variant>` | Прочитать всё множество | Аналог `SMEMBERS` |
| `containsKey(key, memberBytes)` → `Boolean` | Проверить наличие элемента со значением в виде массива байтов | Аналог `SISMEMBER` |
| `removeFromContainerByKeyAndValue(key, ContainerType.SET, List.of(), members)` → `Integer` | Удалить элементы по значению и вернуть число удалённых элементов | Аналог `SREM` |
| `popInContainer(key, member)` → `Variant` | Атомарно забрать члена | Аналог `SPOP` по конкретному члену |
| `getSize(key)` → `Integer` | Мощность множества | Аналог `SCARD` |

## Запуск примера на Java

Запустите standalone-ноду и установите Java SDK по инструкции
[быстрого старта](../getting-started/getting_started_ru.md). Из корня репозитория
запустите [HashSetExample.java](java/src/main/java/com/hurricache/examples/HashSetExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.HashSetExample'
```

По умолчанию пример подключается к `127.0.0.1:50000`. Для подключения к другому
адресу задайте `HURRICACHE_HOST` или `HURRICACHE_PORT`.

При каждом запуске пример создаёт новое множество с элементом `alpha` и TTL пять
минут. Первое добавление `beta` увеличивает размер множества до `2`. Повторное
добавление возвращает `0`, поскольку `beta` уже есть в множестве. Пример проверяет
наличие `beta` до и после удаления по значению, а затем проверяет, что `alpha`
остался в множестве.

```text
Added beta: 1
Added beta again: 0
Set size after adds: 2
Beta present before removal: true
Removed beta: 1
Beta present after removal: false
Remaining members: [alpha]
```

## Замечания

- Операции над множествами (`SINTER`/`SUNION`/`SDIFF`) выполняются на клиенте из `getSet`.
- Дубликаты отбрасываются — множество хранит уникальные значения.
- TTL назначается на контейнер целиком.
- Если нужны веса у членов — смотрите OrderedSet.
