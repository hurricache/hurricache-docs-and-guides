# Вызовы HurriCache через grpcurl

Для вызовов gRPC из Bash или PowerShell понадобятся Docker с Compose и curl.
Compose запускает временную standalone-ноду HurriCache 26.48 и выполняет grpcurl
в её сетевом пространстве имён. Сервер принимает соединения без TLS на loopback-интерфейсе
контейнера. Compose не публикует порты на хосте. См. [файл Compose](grpcurl/compose.yaml).

## 1. Скачайте схему и запустите ноду

Выполните команды из корня репозитория. В Windows PowerShell используйте
`curl.exe` вместо `curl`. Команда скачивает `cache.proto` из фиксированной
ревизии репозитория Java-клиента. Git игнорирует файлы в `target/`.

```sh
cd proto/grpcurl
curl --fail --location --create-dirs --output target/cache.proto https://raw.githubusercontent.com/hurricache/hurricache-java-client/f724e41959f3f3465191dca5ab67b0c5dcf66f0a/src/main/proto/cache.proto
docker compose up -d cache
docker compose logs --follow cache
```

Дождитесь строки `FastCache Server started on 127.0.0.1:50000` и нажмите Ctrl+C,
чтобы выйти из просмотра логов. Остальные команды выполняйте из `proto/grpcurl/`.

В контейнере grpcurl скачанный файл доступен по пути `/protos/cache.proto`.
Выведите список методов из этой схемы, чтобы увидеть имена сервиса и методов.
С указанной схемой grpcurl работает без серверной рефлексии.

```sh
docker compose run --rm -T grpcurl -import-path /protos -proto cache.proto list hurricache.HurriCacheGrpcService
```

## 2. Создайте и прочитайте ключ

Пример сохраняет байты строки `hello HurriCache` в UTF-8 под ключом `grpcurl:hello`.
В Protobuf JSON поля типа `bytes` передаются в Base64. Поля `size` содержат число
байтов после декодирования. Длина ключа — 13 байтов, значения — 16 байтов.
Запрос на создание задаёт `valueType` равным `BYTES`. Оба вызова передают файл
JSON в grpcurl через стандартный ввод с помощью `-d '@'`. См. [create.json](grpcurl/create.json)
и [key.json](grpcurl/key.json).

```sh
cat create.json | docker compose run --rm -T grpcurl -plaintext -import-path /protos -proto cache.proto -d '@' 127.0.0.1:50000 hurricache.HurriCacheGrpcService/createKeyValue
cat key.json | docker compose run --rm -T grpcurl -plaintext -import-path /protos -proto cache.proto -d '@' 127.0.0.1:50000 hurricache.HurriCacheGrpcService/getValue
```

`createKeyValue` возвращает `keyHint` с вычисленными хешами. В ответе `getValue`
поле `valueUnordered.value.payload` содержит `aGVsbG8gSHVycmlDYWNoZQ==`.
После декодирования получится `hello HurriCache`.

В примере standalone-нода использует время получения запроса как метку времени
записи. В разделе 4.8 описано, как клиент передаёт `x-hc-client-ts-bin`.
[Справочник по gRPC API](cache_proto_client_api_ru.md)

## 3. Удалите ключ и проверьте статус

```sh
cat key.json | docker compose run --rm -T grpcurl -plaintext -import-path /protos -proto cache.proto -d '@' 127.0.0.1:50000 hurricache.HurriCacheGrpcService/remove
cat key.json | docker compose run --rm -T grpcurl -plaintext -import-path /protos -proto cache.proto -d '@' 127.0.0.1:50000 hurricache.HurriCacheGrpcService/getValue
```

`remove` возвращает `{"value": true}`. Следующее чтение ожидаемо завершается
с ненулевым кодом выхода и выводит `Code: NotFound`. Так grpcurl отображает
статус gRPC `NOT_FOUND`.

## 4. Остановите ноду

```sh
docker compose down
```
