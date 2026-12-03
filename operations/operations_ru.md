# Эксплуатация

## Метрики Prometheus

- Нода экспортирует метрики на `cache_stat_port` (по умолчанию 8080), путь `/metrics`.
- Готовые дашборды Grafana в [../dashboards](../dashboards) — подхватываются compose-примером автоматически, либо импортируйте вручную:
  - `fastcache-overview.json` — обзор кластера (throughput, latency, память, партиции)
  - `fastcache-scalars.json` — скалярные операции, атомики и локи
  - `fastcache-containers.json` — жизненный цикл контейнеров, head/tail, позиционные и map/set операции
  - `fastcache-replication.json` — глубина очереди репликации по target, throughput sender/receiver, ошибки
  - `fastcache-resp.json` — операции RESP-коннектора по семействам данных
  - `fastcache-client-api.json` — вызовы smart client / relay по типам операций
- Compose-пример поднимает Prometheus + Grafana вместе с кластером:
  [../cluster-compose](../cluster-compose).

Что смотреть в первую очередь:

| Метрика | О чём говорит |
|---|---|
| латентности операций (avg/p99 по операциям) | деградация hot path |
| размер кэша / число ключей | рост данных, давление на память |
| счётчики снапшотов | частота и длительность фоновых сбросов |
| ошибки по операциям | проблемы клиентов/типов |
| статус лицензии | печатается в потоке статистики stdout |
| `replication_queue_pending_commands{target}` (gauge) | Команд репликации в очереди к каждой ноде. Рост = реплика отстаёт/недоступна; главный алерт отставания реплики |
| `cache_partition_last_snapshot_ts{partition}` (gauge) | Время (epoch мс) последнего снапшота партиции. Отставание от текущего времени при активной записи — снапшоты не успевают |

Снапшот партиции штампуется **в начале** сериализации, поэтому
`cache_partition_last_snapshot_ts` одновременно задаёт водную линию для инкрементальной
миграции (в разработке): при восстановлении ноды будут пересылаться только ключи,
изменённые после этого времени.

### Проверка метрик в Compose

Используйте временную копию репозитория с каталогами `cluster-compose/`, `dashboards/`
и `grafana/`. При старте пример перезаписывает `cluster-compose/configs/`. Он использует
сеть хоста и фиксированные имена контейнеров, поэтому запускайте по одной копии при
свободных портах. Сохраните окончания строк LF в `entrypoint.sh`. См.
[требования Docker к сети хоста](https://docs.docker.com/engine/network/drivers/host/#platform-support).

В каталоге `cluster-compose/` временной копии сохраните следующие параметры в
`.env.ops`. Они задают локальные адреса и 32 партиции на ноду. gRPC-порт первой
ноды — `55000`, а порт `50000` остаётся доступен для быстрого старта.
Указанный образ подходит для процессоров без AVX-512. На хосте с AVX-512
можно убрать `HURRICACHE_CLUSTER_IMAGE`, чтобы Compose использовал образ
по умолчанию `alexaborisov/fastcache:26.48`.

```dotenv
NODE0_IP=127.0.0.1
NODE1_IP=127.0.0.1
NODE2_IP=127.0.0.1
NODE0_CACHE_PORT=55000
CLUSTER_PARTITIONS=32
HURRICACHE_CLUSTER_IMAGE=alexaborisov/fastcache-noavx512:26.48
```

```sh
docker compose --env-file .env.ops -p hurricache-ops-check config --quiet
docker compose --env-file .env.ops -p hurricache-ops-check up -d
docker compose --env-file .env.ops -p hurricache-ops-check logs --follow fastcache-node-0 fastcache-node-1 fastcache-node-2
```

Когда все три ноды выведут `FastCache Server started`, нажмите Ctrl+C для выхода
из просмотра логов, затем выполните проверки из контейнера Prometheus.

```sh
docker compose --env-file .env.ops -p hurricache-ops-check exec -T prometheus wget -qO- http://127.0.0.1:8080/metrics
docker compose --env-file .env.ops -p hurricache-ops-check exec -T prometheus wget -qO- http://127.0.0.1:8081/metrics
docker compose --env-file .env.ops -p hurricache-ops-check exec -T prometheus wget -qO- http://127.0.0.1:8082/metrics
docker compose --env-file .env.ops -p hurricache-ops-check exec -T prometheus wget -qO- 'http://127.0.0.1:9090/api/v1/query?query=up%7Bjob%3D%22fastcache%22%7D'
```

Каждый запрос к `/metrics` должен вывести метрики Prometheus. Последняя команда
выполняет запрос `up{job="fastcache"}`. Ожидается по одному результату на порт, а во
втором элементе каждого массива `value` должно быть `"1"`. Если экземпляр отсутствует
или имеет значение `"0"`, дождитесь следующего сбора метрик через пять секунд. Если
результат сохраняется, проверьте логи ноды.

После проверки остановите временный кластер.

```sh
docker compose --env-file .env.ops -p hurricache-ops-check down
```

## Снапшоты

- `snapshot_interval_sec` задаёт интервал проверки (по умолчанию 300 с).
  `snapshot_change_threshold` задаёт порог числа изменений в партиции (по умолчанию 1000).
- Снапшоты фоновые — не влияют на hot path запросов.
- Файлы пишутся в `storage_directory`; при рестарте нода восстанавливает данные из них.

### Проверка восстановления из снапшота

Из корня репозитория запустите отдельную standalone-ноду. Она проверяет изменения
каждые пять секунд, использует порог в одно изменение и хранит снапшоты в отдельном
томе Docker. См. [конфигурацию для проверки снапшотов](snapshot-check.yaml).

Для проверки создайте новый контейнер и новый том. Если указанные имена заняты,
выберите свободные и замените их во всех командах.

```sh
docker run -d --name hurricache-snapshot-check -v "${PWD}/operations/snapshot-check.yaml:/app/cache-config.yaml:ro" -v hurricache-snapshot-check-data:/snapshots alexaborisov/fastcache-standalone-noavx512:latest
docker run --rm --network container:hurricache-snapshot-check redis:7-alpine redis-cli PING
```

Повторяйте `PING` до ответа `PONG`. Запишите проверочное значение и дождитесь,
пока вторая команда покажет непустой файл снапшота.

```sh
docker run --rm --network container:hurricache-snapshot-check redis:7-alpine redis-cli SET ops:snapshot-check restored-from-snapshot
docker exec hurricache-snapshot-check find /snapshots -type f -size +0
```

Запись должна вернуть `OK`. Когда появится файл снапшота, перезапустите ноду.
Дождитесь ответа `PONG` на `PING` и прочитайте проверочное значение.

```sh
docker restart hurricache-snapshot-check
docker run --rm --network container:hurricache-snapshot-check redis:7-alpine redis-cli PING
docker run --rm --network container:hurricache-snapshot-check redis:7-alpine redis-cli --raw GET ops:snapshot-check
```

Чтение должно вернуть `restored-from-snapshot`. После проверки удалите тестовый
контейнер и созданный для него том.

```sh
docker rm -f hurricache-snapshot-check
docker volume rm hurricache-snapshot-check-data
```

## Кластерная эксплуатация

- Добавление ноды — один вызов координаторского API (автоматизируется по HTTP).
- Замена ноды «горячая»: данные копируются внутри кластера.
- Stability window 30–120 с поглощает короткие рестарты без ложных миграций — p99
  не дёргается при деплоях.
- Кластер из трёх нод поднимается меньше чем за минуту.

## CPU pinning

- Секция `cpu_pinning` в конфиге: явные списки ядер для каждой группы потоков —
  `cache_workers_cpu_ids`, `replication_server_workers_cpu_ids`,
  `replication_client_workers_cpu_ids`, `redis_proxy_workers_cpu_ids` и
  `defer_deleter_cpu_id`. Ядра задаются через запятую (`"0,1,2"`) или YAML-списком;
  пустой список — без пиннинга; потоков больше ядер — раскладка по кругу.
  Подробности — в `server-config/server_config_ru.md`.
- **`HURRICACHE_WORKER_CORES`** (env, например `HURRICACHE_WORKER_CORES=1,2,3`):
  пинит **внутренние потоки gRPC event engine** (worker threads библиотеки) на
  перечисленные ядра. Сервер при старте печатает подтверждение в лог.
  Используйте, чтобы отделить сетевой стек gRPC от рабочих потоков кэша.

## Лицензии

- Без файла лицензии действуют community-лимиты: до 3 нод, 1024 партиции, 2 рабочих
  потока на ноду.
- Лицензия — Ed25519-подписанный YAML, привязанный к fingerprint конфигурации кластера;
  проверяется при старте, лицензионный сервер не нужен.
- После истечения — 30-дневный soft-период с теми же лимитами, затем возврат к
  community-лимитам. Без внезапных остановок.
- Подробности формата: `doc/licensing.md` в репозитории сервера.
