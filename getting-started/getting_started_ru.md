# Getting Started: HurriCache за 5 минут

Путь: поднять standalone-ноду → подключить Java-клиент → первая запись, чтение и CAS.

Понадобятся Docker, JDK 16 или новее и Maven. Чтобы установить
[Java-клиент HurriCache](https://github.com/hurricache/hurricache-java-client),
выполните `mvn install -DskipTests` в его репозитории. Пример использует артефакт
`com.hurricache:hurricache-client:1.0-SNAPSHOT` из локального репозитория Maven.

## 1. Запуск ноды

```bash
docker run -d --name hurricache-dev \
  -p 127.0.0.1:50000:50000 \
  alexaborisov/fastcache-standalone-noavx512:latest
```

gRPC API слушает `127.0.0.1:50000`. Конфиг не нужен — дефолтный вшит в образ
(1024 партиции, RESP-коннектор на 6379, снапшоты включены).

Перед запуском примера проверьте `docker logs hurricache-dev` и дождитесь сообщения
`FastCache Server started`.

## 2. Запуск примера на Java

Из корня этого репозитория соберите и запустите
[Quickstart.java](java/src/main/java/com/hurricache/examples/Quickstart.java).

```bash
mvn -f getting-started/java/pom.xml compile exec:java
```

По умолчанию программа подключается к `127.0.0.1:50000`. Для подключения к другой
standalone-ноде задайте `HURRICACHE_HOST` или `HURRICACHE_PORT`.

Пример дожидается результата каждого асинхронного вызова через `.get()`, чтобы
операции выполнялись последовательно. При успешном запуске вы увидите следующее.

- `Read int64: 1` после создания и чтения типизированного скаляра.
- `After increment: 2` и `After CAS: 10` после двух атомарных обновлений.
- `First queued job: job-1` после добавления двух задач и извлечения первой из очереди.
- `Remaining data TTL:` и значение от 1 до 300 000 мс.

При каждом запуске программа использует свой префикс ключей и создаёт ключи с TTL
данных в пять минут.

## 3. Проверка восстановления из снапшота

Снапшоты в standalone-образе включены по умолчанию. Чтобы проверить восстановление,
создайте отдельный ключ без TTL, дождитесь снапшота, перезапустите контейнер командой
`docker restart hurricache-dev` и прочитайте тот же ключ. Интервалы описаны в
[разделе о снапшотах](../operations/operations_ru.md#снапшоты).

## Дальше

- Типы данных и их API: [../datatypes](../datatypes/README.md)
- Маппинг Redis-команд: [../redis-mapping](../redis-mapping/README.md)
- Кластер за 3 контейнера: [../cluster-compose](../cluster-compose)
