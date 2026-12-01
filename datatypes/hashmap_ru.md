# HashMap

Типизированная хэш-карта: поле (Payload) → значение (Variant). Атомарные операции над
отдельными полями выполняются на сервере. Аналог Redis hash, но со строгой типизацией
полей и значений.

Применение: профили пользователей, настройки сессии, объекты с полями, счётчики,
сгруппированные по сущности.

## Java API

| Метод | Что делает | Применение |
|---|---|---|
| `createMap(key, map, ttl?)` → `KeyHintData` | Создать карту с начальным содержимым | Инициализация профиля/настроек |
| `getMap(key)` → `Map<Payload, Variant>` | Прочитать всю карту | Полная выгрузка объекта |
| `getInContainer(key, field)` → `Variant` | Прочитать одно поле | Точечное чтение |
| `putAll(key, map)` → `Integer` | Записать/обновить набор полей | Пакетное обновление |
| `update(key, field, value)` → `Variant` | Обновить поле | Точечная запись |
| `containsKey(key, field)` → `Boolean` | Проверка существования поля | |
| `removeFromContainerByKey(key, field)` → `Integer` | Удалить поле | |
| `popInContainer(key, field)` → `Variant` | Атомарно прочитать и удалить поле | Одноразовые токены внутри объекта |
| `addInContainer(key, field, delta)` → `Number` | Атомарно увеличивает поле int64/double и возвращает его прежнее значение | Счётчики по сущности без локов |
| `exchangeInContainer` / `subInContainer` / `andInContainer` / `orInContainer` / `xorInContainer` | Остальные атомики на полях | Битовые флаги и счётчики внутри объекта |
| `getSize(key)` → `Integer` | Количество полей | |

## Запуск примера на Java

Запустите standalone-ноду и установите Java SDK по инструкции
[быстрого старта](../getting-started/getting_started_ru.md). Из корня репозитория
запустите [HashMapExample.java](java/src/main/java/com/hurricache/examples/HashMapExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.HashMapExample'
```

По умолчанию пример подключается к `127.0.0.1:50000`. Для подключения к другому
адресу задайте `HURRICACHE_HOST` или `HURRICACHE_PORT`.

Пример создаёт новую карту с TTL пять минут и полем `visits` типа int64. Он читает
поле, прибавляет 5 одной операцией на сервере и читает поле снова.
`addInContainer` возвращает прежнее значение.

```text
Initial visits: 10
Previous visits returned by addInContainer: 10
Updated visits: 15
```

## Замечания

- Поля типизированы: поле-счётчик остаётся int64, а не строкой.
- TTL назначается на контейнер целиком.
- Для чтения больших карт есть стриминг (батчами) на уровне gRPC API.
