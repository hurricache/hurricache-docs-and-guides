# LinkedList

Двусвязный список типизированных значений. Эффективные push/pop с обоих концов
(O(1)), атомарные — подходят для очередей и стеков.

Применение: очереди задач, стеки, журналы событий с двусторонним доступом.

## Java API

| Метод | Что делает | Применение |
|---|---|---|
| `createList(key, values, ttl?)` → `KeyHintData` | Создать список с начальным содержимым | |
| `getList(key)` → `List<Variant>` | Прочитать весь список | Полная выгрузка |
| `pushHead(key, values)` → `Integer` | Добавить в голову | Стек (LIFO) вместе с `popHead` |
| `pushTail(key, values)` → `Integer` | Добавить в хвост | Очередь (FIFO) вместе с `popHead` |
| `popHead(key)` → `Variant` | Атомарно забрать из головы | Гонко-free назначение задач |
| `popTail(key)` → `Variant` | Атомарно забрать из хвоста | |
| `peekHead(key)` / `peekTail(key)` → `Variant` | Прочитать без удаления | |
| `deleteHead(count)` / `deleteTail(count)` → `Integer` | Удалить N элементов с конца | Обрезка журнала |
| `getAndDeleteListElementsInRange(key, from, to)` → `List<Variant>` | Прочитать и удалить диапазон | Пакетное забор элементов |
| `removeAt(key, pos)` → `Integer` | Удалить по позиции | |
| `getSize(key)` → `Integer` | Длина списка | |

## Запуск примера на Java

Запустите standalone-ноду и установите Java SDK по инструкции
[быстрого старта](../getting-started/getting_started_ru.md). Из корня репозитория
запустите [LinkedListExample.java](java/src/main/java/com/hurricache/examples/LinkedListExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.LinkedListExample'
```

По умолчанию пример подключается к `127.0.0.1:50000`. Для подключения к другому
адресу задайте `HURRICACHE_HOST` или `HURRICACHE_PORT`.

При каждом запуске пример создаёт новый список с TTL пять минут и начальным значением
`2`. `pushHead` добавляет `1` в начало, а `pushTail` добавляет `3` в конец.
Затем `popHead` и `popTail` атомарно удаляют и возвращают по одному элементу.
В списке остаётся `2`.

```text
After pushes: [1, 2, 3]
Popped head: 1
Popped tail: 3
Remaining list: [2]
```

## Замечания

- Все pop/push атомарны на сервере — два клиента не заберут один элемент.
- TTL назначается на контейнер целиком.
- Если нужен произвольный доступ по индексу — смотрите ArrayList.
