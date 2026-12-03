# Пробная миграция с Redis на HurriCache

Скопируйте небольшой набор данных через Redis-совместимый интерфейс HurriCache,
проверьте копию, затем переключите клиент чтения на HurriCache и обратно на Redis.
Для примера нужен Docker с Compose. Порты серверов на хосте не публикуются.
[Файл Compose](compose.yaml) · [Клиент миграции](rehearsal/migrate.py)

## 1. Запустите пример

Все команды выполняйте из корня репозитория. При сборке образа клиента
устанавливается `redis-py`.

```sh
docker compose -f migration/compose.yaml up -d redis cache
docker compose -f migration/compose.yaml build client
docker compose -f migration/compose.yaml logs --follow cache
```

Дождитесь строки `FastCache Server started` и нажмите Ctrl+C для выхода
из просмотра логов. Обе проверки ниже должны вывести `PONG`.

```sh
docker compose -f migration/compose.yaml exec -T redis redis-cli -h redis -e PING
docker compose -f migration/compose.yaml exec -T redis redis-cli -h cache -e PING
```

## 2. Заполните Redis и скопируйте ключи

```sh
docker compose -f migration/compose.yaml run --rm -T client seed
docker compose -f migration/compose.yaml run --rm -T client read redis
```

| Ключ Redis | Тип и значение | Срок жизни |
|---|---|---|
| `migration:banner` | Строка `Welcome` | Без срока истечения |
| `migration:session` | Строка `active` | Пять минут с момента заполнения |
| `migration:profile` | Хэш с полями `name=Ada` и `plan=basic` | Без срока истечения |
| `migration:expired` | Строка с заданным временем истечения в прошлом | Уже истёк |

После заполнения приостановите запись в источник до конца проверки переключения
и отката. До успешной проверки копии клиент читает данные из Redis.

```sh
docker compose -f migration/compose.yaml run --rm -T client copy
```

Ожидаются три строки `Copied` и строка `Skipped migration:expired: absent or expired`.
Клиент получает время истечения ключа в Redis через `PEXPIRETIME` и сохраняет
его в HurriCache через `SET … PXAT`. Если сессия истечёт к моменту копирования,
её ключ тоже будет пропущен.
[Справочник Redis по PEXPIRETIME](https://redis.io/docs/latest/commands/pexpiretime/)

Для копирования ключи примера должны отсутствовать в целевом экземпляре.
Если копирование завершилось ошибкой или вы хотите повторить пример с нуля,
выполните команду очистки ниже и снова запустите пример.

## 3. Проверьте копию, переключите чтение и выполните откат

```sh
docker compose -f migration/compose.yaml run --rm -T client verify
```

Продолжайте после строки `Verification passed.` Клиент сверяет типы и значения
ключей, включая все поля хэша. На обоих серверах `PTTL` должен вернуть `-1`
для ключей без срока истечения и `-2` для истёкшего ключа. Пока сессия активна,
оба сервера должны возвращать положительный оставшийся TTL. Допустимая разница
между измерениями — одна секунда.

Переключите клиент чтения на HurriCache, затем верните его на Redis.

```sh
docker compose -f migration/compose.yaml run --rm -T client read cache
docker compose -f migration/compose.yaml run --rm -T client read redis
```

Вывод начинается со строк `Reading from cache:6379` и `Reading from redis:6379`
соответственно. При обоих чтениях набор данных совпадает, если состояние
истечения сессии между ними не изменилось. Оставляйте Redis доступным на весь
период возможного отката. Если запись в HurriCache уже возобновилась, перенесите
эти изменения в Redis перед обратным переключением трафика, включая удаления
ключей и изменения TTL.

## 4. Удалите контейнеры примера

Удалите контейнеры примера и их тома.

```sh
docker compose -f migration/compose.yaml down --volumes
```
