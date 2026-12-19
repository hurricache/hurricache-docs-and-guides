# HurriCache gRPC API — руководство по написанию клиента

Документация по контракту `grpc/proto/cache.proto` и его серверной реализации.
Источники: `grpc/proto/cache.proto`, `grpc/src/async_server.cxx`,
`grpc/src/async_server_raw.cxx`, `grpc/src/async_server_lists.cxx`,
`grpc/src/async_server_hashes.cxx`, `grpc/src/async_server_atomics.cxx`.

Первые вызовы gRPC можно выполнить по [инструкции для grpcurl](../proto/grpcurl_walkthrough_ru.md).

---

## 1. Общие сведения

- **Proto-пакет**: `hurricache`, синтаксис `proto3`.
- **Java-пакет**: `com.hurricache.grpc` (`java_multiple_files = true`, outer class `HurriCache`).
- В файле объявлено **два сервиса**:
  - `HurriCacheGrpcService` — публичное клиентское API. Реализовано в перечисленных `async_server*.cxx`.
  - `DataReplicationService` — внутренний сервис репликации между нодами кластера. Реализован в `async_replication_server.cxx`, **не предназначен для клиентов** (в этой документации описан только для полноты картины).
- Максимальный размер входящего сообщения на сервере — **64 МБ**.
- Соединение: insecure credentials (без TLS/аутентификации на уровне gRPC).

### Файлы реализации и зоны ответственности

| Файл | Функция регистрации | Что реализует |
|---|---|---|
| `async_server.cxx` | `RegisterRpcs` | Жизненный цикл сервера + `setTtl`, `getTtl`, `lockObject`, `unlockObject` |
| `async_server_raw.cxx` | `registerRaw` | Скалярные Key-Value: `createKeyValue`, `getValue`, `getAndDeleteValue`, `existKey`, `updateValue`, `remove`, `getSize` |
| `async_server_lists.cxx` | `registerLists` | Контейнеры: `createContainer`, `getContainer`, head/tail/позиционные чтения и удаления, вставки, диапазоны |
| `async_server_hashes.cxx` | `registerContainers` | Операции по ключу элемента внутри MAP/ORDERED_MAP/SET + `deleteFromContainerByKey` |
| `async_server_atomics.cxx` | `registerAtomics` | Атомики: `atomicExchange/Add/Sub/Or/And/Xor`, `atomicCompareAndSet` |
| `async_server_move.cxx` | `registerMove` | Атомарное перемещение скаляров и элементов контейнеров: `moveData`; репликация `MOVE_DATA` |
| `async_server_swap.cxx` | `registerSwap` | Атомарный обмен двух существующих значений: `swapData`; репликация `SWAP_DATA` |

---

## 2. Базовые сообщения (строительные блоки)

### 2.1 Данные

| Сообщение | Поля | Назначение |
|---|---|---|
| `BinaryPayload` | `oneof data { bytes payload; int64 intPayload; double doublePayload }`, `uint32 size` | Тело значения. `payload` использует `ctype = CORD` (zero-copy). |
| `KeyBinaryPayload` | `bytes payload`, `uint32 size` | Тело ключа (сырые байты + длина). |
| `KeyHint` | `optional uint32 weak_hash`, `optional uint32 strong_hash` | Подсказки хэшей для быстрой маршрутизации/локальности в шардах. Сервер возвращает их в `ValueResponse.keyHint` / `KeyHintResponse` — клиент может кэшировать. |
| `CompressedInfo` | `bool enabled`, `optional uint32 rawSize` | Метаданные сжатия. |

### 2.2 Ключи и значения

| Сообщение | Поля | Назначение |
|---|---|---|
| `Key` | `KeyBinaryPayload payload`, `optional CompressedInfo compressionInfo`, `optional KeyHint keyHint`, `optional uint32 clientId` | Неупорядоченный ключ. **`clientId` берётся сервером именно отсюда** (`key.clientId`, не из верхнеуровневого поля запроса — см. раздел про локи). |
| `OrderedKey` | `payload`, `optional uint64 order`, `compressionInfo`, `keyHint`, `clientId` | Ключ с весом (`order`) для `ORDERED_MAP`/`ORDERED_SET`. |
| `ContainerKey` | `oneof key { Key container_key; uint64 pos }` | Адрес элемента внутри контейнера: по ключу (`container_key`) для MAP/ORDERED_MAP, по позиции (`pos`) для VECTOR/LIST. Используется контейнерными атомиками (`CreateRequest.container_key`). |
| `Value` | `BinaryPayload value`, `compressionInfo`, `optional uint64 ttl`, `optional LockInfo lock_info`, `optional ValueType value_type` | Скалярное/неупорядоченное значение. |
| `OrderedValue` | `BinaryPayload value`, `optional uint64 order`, `compressionInfo`, `ttl`, `lock_info`, `value_type` | Значение с весом для `ORDERED_SET`. |

Перечисления:

- `ValueType`: `AUTO=0, BYTES=1, INT=2, DOUBLE=3` — обязателен для атомик (операция выбирается по нему).
- `ContainerType`: `UNDEFINED=0, VECTOR=1, LIST=2, QUEUE=3, SET=4, MAP=5, ORDERED_MAP=6, ORDERED_SET=7`.
- `LockType`: `NO_LOCK=0, WRITE_LOCK=1, READ_LOCK=2, GLOBAL=3`.
- `LockStatus`: `OK=0, CANT_LOCK=1, CANT_UNLOCK=2, GENERIC_ERROR=3`.

`LockInfo`: `LockType type`, `optional uint32 lockedBy`, `optional uint64 lockedTill`.

---

## 3. Сервис `HurriCacheGrpcService` — полный мэппинг RPC

В таблице: RPC → запрос → ответ → файл реализации → поддерживаемые типы объектов.

### 3.1 Локи (`async_server.cxx`)

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `lockObject` | `LockRequest{key, lockType, optional clientId, optional lockDuration}` | `LockResponse{LockStatus result, optional message}` | Все типы |
| `unlockObject` | `UnLockRequest{key, optional clientId}` | `UnlockResponse{LockStatus result, optional message}` | Все типы |

### 3.2 TTL (`async_server.cxx`)

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `setTtl` | `TtlRequest{key, optional ttl}` | `BoolResponse` | Все типы |
| `getTtl` | `GetRequest{key}` | `TtlResponse{optional ttl}` | Все типы |

### 3.3 Скалярные Key-Value (`async_server_raw.cxx`)

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `createKeyValue` | `CreateRequest{key, optional container_key (ContainerKey), value}` | `KeyHintResponse{keyHint}` | Скаляры |
| `getValue` | `GetRequest{key}` | `ValueResponse{optional value_unordered, optional value_ordered, optional keyHint}` | Скаляры |
| `getAndDeleteValue` | `GetRequest` | `ValueResponse` | Скаляры |
| `existKey` | `GetRequest` | `BoolResponse` | Все типы |
| `updateValue` | `UpdateRequest{key, value}` | `UpdateValueResponse{bool result, optional value (старое)}` | Скаляры |
| `remove` | `GetRequest` | `BoolResponse` | Все типы |
| `getSize` | `GetRequest` | `IntResponse{uint32 size}` | Все типы |

### 3.4 Контейнеры: создание и стриминг (`async_server_lists.cxx`)

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `createContainer` | `CreateContainerRequest{key, type, optional ttl, optional lock_info, repeated key_unordered, repeated value_unordered, repeated key_ordered, repeated value_ordered}` | `KeyHintResponse` | VECTOR, LIST, QUEUE, SET, MAP, ORDERED_MAP, ORDERED_SET |
| `getContainer` | `GetRequest` | **stream** `BatchValueResponse` | Все контейнеры |
| `getSize` | `GetRequest` | `IntResponse` (число элементов) | Все контейнеры |

### 3.5 Границы и позиционные чтения (`async_server_lists.cxx`, `async_server_hashes.cxx`)

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `getHead` | `GetRequest` | `ValueResponse` | VECTOR, LIST, QUEUE |
| `getTail` | `GetRequest` | `ValueResponse` | VECTOR, LIST, QUEUE |
| `getValueInContainerByKey` | `ContainerGetRequest{key, element_key}` | `ValueResponse` | MAP, ORDERED_MAP |
| `getElementAtPosition` | `KeyPositionRequest{key, optional type, pos, optional end, reverse}` | `ValueResponse` | VECTOR, LIST (pos = индекс), ORDERED_SET (pos = вес) |
| `existInContainerByKey` | `ContainerGetRequest` | `BoolResponse` | MAP, ORDERED_MAP, SET, ORDERED_SET |

### 3.6 Pop-операции (чтение с удалением)

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `getAndDeleteHead` | `GetRequest` | `ValueResponse` | VECTOR, LIST, QUEUE |
| `getAndDeleteTail` | `GetRequest` | `ValueResponse` | VECTOR, LIST, QUEUE |
| `getAndDeleteElementAtPosition` | `KeyPositionRequest` | `ValueResponse` | VECTOR, LIST, ORDERED_SET, ORDERED_MAP (pos = вес) |
| `getAndDeleteValueInContainer` | `ContainerGetRequest` | `ValueResponse` | MAP, ORDERED_MAP |
| `updateValueInContainer` | `UpdateContainerRequest{key, element_key, value}` | `UpdateValueResponse` (старое значение) | MAP, ORDERED_MAP |

### 3.7 Диапазоны

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `getElementsInRange` | `KeyPositionRequest{pos, end, reverse}` | **stream** `BatchValueResponse` | VECTOR, LIST, QUEUE (индексы), ORDERED_MAP, ORDERED_SET (веса) |
| `getAndDeleteElementsInRange` | `KeyPositionRequest{pos, end, reverse}` | **stream** `BatchValueResponse` (удалённые элементы) | VECTOR, LIST, QUEUE (индексы), ORDERED_SET, ORDERED_MAP (веса) |

### 3.8 Удаления

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `deleteHead` | `GetRequest` | `IntResponse` | VECTOR, LIST, QUEUE |
| `deleteTail` | `GetRequest` | `IntResponse` | VECTOR, LIST, QUEUE |
| `deleteElementAtPosition` | `KeyPositionRequest` (диапазон `[pos, end]`) | `IntResponse` | VECTOR, LIST (индексы), ORDERED_SET, ORDERED_MAP (веса) |
| `deleteFromContainerByKeyValue` | `RemoveFromContainerRequest{key, repeated values, repeated keys}` | `IntResponse` (число удалённых) | Все контейнеры |
| `deleteFromContainerByKey` | `ContainerGetRequest` | `IntResponse` (число удалённых) | MAP, ORDERED_MAP, SET, ORDERED_SET, VECTOR, LIST |

### 3.9 Вставки (`async_server_lists.cxx`)

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `addElementToTail` | `AddToRequest{key, optional type, optional ttl, optional pos, repeated key_unordered/value_unordered/key_ordered/value_ordered}` | `IntResponse` | VECTOR, LIST, QUEUE |
| `addElementToHead` | `AddToRequest` | `IntResponse` | VECTOR, LIST, QUEUE |
| `addElement` | `AddToRequest` | `IntResponse` (фактически вставлено) | Все контейнеры |
| `addElementToPositionByValue` | `AddToValRequest{key, optional ttl, isBefore, pos (Value-пивот), repeated value}` | `IntResponse` | VECTOR, LIST |

### 3.10 Атомики (`async_server_atomics.cxx`)

| RPC | Request | Response | Куда применимо |
|---|---|---|---|
| `atomicExchange` | `CreateRequest{key, optional container_key, value}` (value с `value_type`) | `ValueResponse` (**старое** значение) | Скаляры INT/DOUBLE; элементы контейнеров: VECTOR/LIST по `container_key.pos`, MAP/ORDERED_MAP по `container_key.container_key` |
| `atomicAdd` | `CreateRequest` | `ValueResponse` (старое) | то же |
| `atomicSub` | `CreateRequest` | `ValueResponse` (старое) | то же |
| `atomicOr` | `CreateRequest` | `ValueResponse` (старое) | Только INT (скаляры или элементы контейнеров) |
| `atomicAnd` | `CreateRequest` | `ValueResponse` (старое) | Только INT (скаляры или элементы контейнеров) |
| `atomicXor` | `CreateRequest` | `ValueResponse` (старое) | Только INT (скаляры или элементы контейнеров) |
| `atomicCompareAndSet` | `AtomicCas{key, expected, toSet}` | `AtomicCasRes{bool result, optional expected (актуальное при неудаче)}` | Скаляры INT/DOUBLE |

### 3.11 Атомарное перемещение данных (`async_server_move.cxx`)

`moveData(ExchangeRequest) returns (MoveResponse)` атомарно удаляет значение из источника и вставляет его в назначение. Приложению не нужна последовательность read/delete/insert. Значения и буферы payload переносятся без копирования данных; при смене ordered/unordered-представления сохраняются payload и TTL.

| Endpoint | Селектор | Поддержка источника/назначения |
|---|---|---|
| Скаляр верхнего уровня | селектор отсутствует | источник и назначение |
| VECTOR / LIST / QUEUE | `srcIndex` / `dstIndex` | источник и назначение; `0` — голова, `UINT64_MAX` — хвост, остальные значения — позиция от нуля |
| MAP | `srcContainerKey` / `dstContainerKey` | ключ записи |
| ORDERED_MAP | unordered key или `*ContainerOrderedKey` | только ключ либо точная пара ключ+вес; пустой payload ordered-ключа выбирает по весу |
| ORDERED_SET | `*ContainerOrderedKey` | точная пара байты+вес либо только вес при пустом payload; вес назначения берётся из селектора |
| SET | пустой `dstContainerKey` | только назначение; MOVE из SET возвращает `MOVE_NOT_APPLICABLE` |

При перемещении внутри одного индексированного контейнера `dstIndex` применяется после удаления источника. Если скалярный ключ, ключ MAP или равный элемент SET/ORDERED_SET уже существует в назначении, возвращается `MOVE_DST_ALREADY_EXIST`, а источник не изменяется. MOVE с одинаковыми top-level ключами источника и назначения отклоняется с `MOVE_NOT_APPLICABLE`, включая reposition внутри одного контейнера.

`MoveResponse` содержит `result`, опциональную диагностику `message`, опциональное `value` и `destinationKeyHint`. `return_value=true` возвращает перемещённое значение без дополнительного `GET`. Полный hint назначения содержит weak и strong hash и используется для дальнейшей адресации ключа.

Placement назначения управляется через `ExchangeRequest.dstKey.keyHint` (hint destination endpoint в SDK). Переданный weak hash выбирает логический партишн; если strong hash не задан, сервер вычисляет его из фактического ключа назначения. После успешного MOVE возвращённый `destinationKeyHint` нужно использовать для каждого последующего `GET`, `REMOVE` или следующего MOVE этого ключа. Это обязательно, когда выбранный placement отличается от placement по умолчанию: иначе следующий вызов может обратиться к другому партишну или не найти ключ.

| Результат | Значение |
|---|---|
| `MOVE_OK` | Перемещение применено либо дубликат репликации уже применён |
| `MOVE_SRC_NOT_FOUND` | Нет исходного ключа/элемента либо неверный селектор источника |
| `MOVE_DST_NOT_FOUND` | Нет контейнера назначения |
| `MOVE_NOT_APPLICABLE` | Неподдерживаемый тип, селектор, tenant или размещение |
| `MOVE_DST_ALREADY_EXIST` | Назначение занято; источник не изменён |
| `MOVE_DIFFERENT_PARTITIONS` | Не выполнено условие по партишнам |

### 3.12 Атомарный обмен (`async_server_swap.cxx`)

`swapData(ExchangeRequest) returns (MoveResponse)` атомарно меняет местами два существующих адресуемых значения. Операция никогда не создаёт и не удаляет ключи или элементы контейнеров. Поддерживаются SCALAR, VECTOR, LIST, QUEUE, MAP и ORDERED_MAP с теми же селекторами, что и MOVE. SET и ORDERED_SET возвращают `MOVE_NOT_APPLICABLE`, поскольку не предоставляют адресуемый объект для SWAP.

Меняются только значения, буферы payload не копируются. Ключи, позиции в последовательностях, ключи и weights ORDERED_MAP остаются на месте. TTL сохраняется за соответствующим top-level адресом, а контейнер назначения сохраняет собственный TTL. Можно менять разные элементы одного контейнера; если оба endpoint разрешились в один элемент, это успешный no-op с `SWAP_OK` без команды репликации. Поле `return_value` в SWAP не используется, payload в ответ не включается.

Проверки placement, tenant и локов совпадают с MOVE. `allow_cross_partition=true` разрешает только два партишна на одной ноде; оба write-lock захватываются в порядке индексов. Успешный обмен реплицируется как `SWAP_DATA` с общей парой version/timestamp.

| Результат | Значение |
|---|---|
| `SWAP_OK` | Значения обменены, self-SWAP завершён либо дубликат репликации подтверждён |
| `SWAP_SRC_NOT_FOUND` | Нет исходного ключа или адресуемого элемента источника |
| `SWAP_DST_NOT_FOUND` | Нет ключа или адресуемого элемента назначения |
| `SWAP_DIFFERENT_PARTITIONS` | Не выполнено условие по партишнам |
| `MOVE_NOT_APPLICABLE` | Неподдерживаемый тип, селектор или tenant |

---

## 4. Семантика, важная для клиента

### 4.1 Ошибки и маршрутизация (кластер)

Сервер использует единый маппинг ошибок (`checkError`):

| Условие | gRPC-статус | Сообщение |
|---|---|---|
| Ключ не найден / неверный тип | `NOT_FOUND` | «Key not found or type is not correct» |
| Тип объекта не подходит операции | `INVALID_ARGUMENT` | «Incorrect type of object» |
| Объект заблокирован другим клиентом | `PERMISSION_DENIED` | «Access Denied by Lock» |
| Ключ живёт на другой ноде | `FAILED_PRECONDITION` | адрес(а) целевой ноды (`primary` или `primary,backup`) в `error_message` и в trailing metadata **`x-fastcache-route`** |
| Ключ уже существует (при create) | `ALREADY_EXISTS` | — |
| Нечитаемый ключ в запросе | `DATA_LOSS` | «Cant read key data protocol error» |

**Редирект**: при `FAILED_PRECONDITION` клиент должен прочитать `x-fastcache-route` из trailing metadata и повторить запрос на указанную ноду.

**Механика универсальна**: редирект действует для всех операций без исключений, включая `createKeyValue` и `createContainer` — при неверной ноде они тоже возвращают `FAILED_PRECONDITION` с адресом владельца (сервер сам запрос не пересылает). Ответы create детерминированы: `OK` — объект создан на ноде-владельце, `ALREADY_EXISTS` — объект уже существует. Повтор create после потери ответа безопасен: идемпотентность обеспечивается трактовкой `ALREADY_EXISTS` как успеха. Поле `KeyHintResponse.relayed` больше не используется (сервер его не выставляет).

### 4.2 Методы, кодирующие результат в payload (статус почти всегда OK)

- `existKey` — при отсутствии ключа статус `OK`, `value=false` (не `NOT_FOUND`!).
- `remove` — статус `OK`, результат в `value` (true, если ключ существовал).
- `lockObject` / `unlockObject` — статус `OK`, результат в `LockStatus result` (`CANT_LOCK`/`CANT_UNLOCK` + message при отказе; чужой лок — это `OK` + `CANT_LOCK`, а не `PERMISSION_DENIED`).
- `deleteFromContainerByKey` / `deleteFromContainerByKeyValue` — статус `OK`, результат в `IntResponse.size` (0 = ничего не удалено).
- `getHead`/`getTail`/`getAndDeleteHead`/`getAndDeleteTail` на пустом контейнере — `OK` с пустым значением (только `keyHint`).

### 4.3 TTL

- **TTL — абсолютный Unix-timestamp в миллисекундах** (не длительность). `setTtl` записывает значение как есть; `getTtl` возвращает этот же абсолютный timestamp (несмотря на комментарий «Remaining TTL» в proto).
- Если TTL не задан, поле `ttl` в `TtlResponse` **отсутствует** (не равно 0) — проверяйте `has_ttl()` / presence.
- `setTtl` без поля `ttl` → `INVALID_ARGUMENT` «No ttl provided».
- TTL можно задать при создании: `CreateRequest.value.ttl`, `CreateContainerRequest.ttl`, `AddToRequest.ttl`.

### 4.4 Локи

- `clientId` для лока берётся из **`Key.clientId`**, при этом `LockRequest.clientId` тоже должен быть задан (проверяется `has_clientid` на самом запросе) — заполняйте оба поля.
- Без `clientId` ставится **анонимный лок** (`lockedBy=0`), который может снять кто угодно.
- **Важное расхождение с proto-комментарием**: `lockDuration` трактуется сервером не как длительность в мс, а как **абсолютное время истечения в epoch-секундах**, записываемое напрямую в `lockedTill`. Если не задан — лок вечный (`UINT32_MAX`).
- Семантика доступа (`canAccess`): при `READ_LOCK` читают все, не пишет никто (включая владельца); при `WRITE_LOCK` читают все, пишет только владелец; при `GLOBAL` читает и пишет только владелец; истёкший лок снимается автоматически.
- Повторный `lockObject` владельцем разрешён (обновление лока).
- `unlockObject` идемпотентен: разблокировка незаблокированного/просроченного ключа — успех. Снять лок может владелец, SYSTEM_ADMIN или кто угодно при истёкшем/анонимном локе.
- Локи реплицируются (`LOCK_REQUEST`/`UNLOCK_REQUEST`) только при успехе.

### 4.5 Атомики

- Работают только со скалярными значениями типа `INT`/`DOUBLE` (поле `value.value_type` в запросе определяет операцию; BYTES → `INVALID_ARGUMENT`).
- `atomicExchange/Add/Sub/Or/And/Xor` возвращают **старое** значение (до операции).
- `INT`-операнд разрешён для `DOUBLE`-хранилища (обратное — нет: `DOUBLE`-операнд в `INT` → `INVALID_ARGUMENT`).
- `atomicOr/And/Xor` — только для `INT` (для `DOUBLE` → `INVALID_ARGUMENT`).
- `atomicAdd`/`atomicSub` проверяют переполнение: `OUT_OF_RANGE` без применения операции и без репликации.
- `atomicCompareAndSet`: `value_type` у `expected` и `toSet` обязаны совпадать. При неудаче `result=false`, а в поле `expected` ответа записывается **фактическое текущее** значение (семантика `compare_exchange_strong`). Реплицируется только успешный CAS.

#### Контейнерные атомики

- Если в `CreateRequest` присутствует `container_key` (`ContainerKey`), операция применяется к элементу внутри контейнера, а не к скалярному ключу:
  - `container_key.pos` — элемент по индексу в VECTOR/LIST.
  - `container_key.container_key` — элемент по ключу в MAP/ORDERED_MAP.
- Весь `CreateRequest` реплицируется на бэкапы (команды `ATOMIC_*`) — реплика применяет ту же операцию к тому же элементу.
- Ошибки: `NOT_FOUND` — нет контейнера или ключа элемента; `OUT_OF_RANGE` — индекс вне границ (и переполнение, как у скаляров); `INTERNAL` — тип контейнера не поддерживается (только VECTOR, LIST, MAP, ORDERED_MAP); `INVALID_ARGUMENT` — неверная форма адресации (`pos` для мап, ключ для VECTOR/LIST) или нечисловой элемент.

### 4.5.1 Атомарное перемещение

- По умолчанию ключи источника и назначения должны попадать в один логический партишн. Его write-lock удерживается на всю операцию.
- `allow_cross_partition=true` дополнительно разрешает два партишна на одной ноде. Оба write-lock захватываются в порядке возрастания индекса партишна. Перемещение между нодами отклоняется с `MOVE_DIFFERENT_PARTITIONS`.
- Если однопартишнный MOVE пришёл не на ту ноду, возвращается обычный `FAILED_PRECONDITION` с маршрутом. Распределённого MOVE между двумя нодами нет.
- Источник и назначение должны иметь одинаковый эффективный `clientId`; локи проверяются на обоих объектах.
- TTL скаляра и элемента сохраняется. Контейнер назначения сохраняет собственный TTL. Просроченный скаляр назначения заменяется; просроченный контейнер назначения даёт `MOVE_DST_NOT_FOUND`.
- Успешный MOVE реплицируется как `MOVE_DATA` с общей парой version/timestamp для источника и назначения. Дубликат определяется по метаданным назначения и подтверждается без повторного перемещения.
- Ошибки на уровне результата обычно приходят с gRPC `OK` и не-OK `MoveResponse.result`. Ошибки декодирования, доступа под локом и маршрутизации используют соответствующий gRPC-статус.

### 4.6 Стриминг (`getContainer`, `getElementsInRange`)

- Серверный стриминг: порции **`BatchValueResponse` до 64 элементов** в сообщении.
- Конец стрима — обычное завершение со статусом `OK` (пустого финального сообщения нет).
- Ошибки валидации (нет ключа, неверный тип) приходят как статус до начала потока.
- Формат батча по типам:
  - LIST / VECTOR / SET → только `value_unordered[]`.
  - ORDERED_SET → `value_ordered[]` (с весами в `order`).
  - MAP → параллельные массивы `key_unordered[]` + `value_unordered[]` (пары по индексу).
  - ORDERED_MAP → `key_ordered[]` + `value_unordered[]` (пары по индексу; в `getElementsInRange` значение идёт перед ключом, но пары всё равно сопоставляются по индексу).
- `getElementsInRange`: диапазон **`[pos, end]` включительный**; `end` по умолчанию = size-1; для ORDERED_* `pos`/`end` — веса (min/max); `reverse=true` — обратный обход. Пустой контейнер или несовместимый тип → `INTERNAL` (в отличие от `getContainer`, где пустой контейнер даёт просто пустой стрим).
- Reader-lock контейнера не удерживается на весь стрим: выборка по критерию делается под коротким локом (для ORDERED_SET/SET — снапшот элементов; для LIST/VECTOR — окна по индекс-курсору, SCAN-подобно: при параллельной модификации возможны пропуски/дубли; для ORDERED_MAP/HASHMAP — снапшот ключей, значения догружаются побатчево под коротким локом, удалённые после снапшота ключи пропускаются). Писатели стримом не блокируются.

### 4.6.1 `getAndDeleteElementsInRange` (стримовое удаление)

- Семантика диапазона как у `getElementsInRange`: `[pos, end]` включительно; по умолчанию `pos=0`, `end` = size-1 (VECTOR/LIST/QUEUE) или `UINT64_MAX` (ORDERED_*, веса).
- Границы **не зависят от направления**: при `pos > end` они меняются местами — `reverse` влияет только на **порядок выдачи**, удаляемое множество одинаково.
- Реализация: подходящие элементы под writer-lock переносятся во временный буфер, затем стримятся порциями по 64 уже без лока. Удаление атомарно, даже если клиент оборвёт стрим (элементы уже изъяты из контейнера).
- Пустой контейнер или диапазон без совпадений → пустой стрим со статусом `OK` (не ошибка).
- Репликация: весь диапазон отправляется на бэкап (`REMOVE_AT_POSITION` с материализованным `end`) сразу после локального извлечения — бэкап сойдётся даже при обрыве стрима.

### 4.7 Нюансы контейнерных операций

- `createContainer`: начальное наполнение — `value_unordered` (VECTOR/LIST/QUEUE/SET), `value_ordered` (ORDERED_SET), пары `key_unordered`+`value_unordered` (MAP), `key_ordered`+`value_unordered` (ORDERED_MAP). При разной длине массивов берётся min (не ошибка). Дубликаты в SET/MAP молча отбрасываются. `type=UNDEFINED` → `INVALID_ARGUMENT`.
- `addElement`: VECTOR/LIST — по `pos` (нет `pos` или `pos >= size` → вставка в конец); SET/ORDERED_SET — дубликаты пропускаются; MAP/ORDERED_MAP — пары ключ+значение, дубликаты ключей пропускаются. `IntResponse.size` = фактически вставлено.
- `addElementToTail/Head`: `size` = **запрошенное** число элементов (элементы, которые не удалось сконвертировать, молча пропускаются).
- `getElementAtPosition` / `getAndDeleteElementAtPosition`: для VECTOR/LIST `pos` — индекс (вне границ → `OUT_OF_RANGE`); для ORDERED_SET/ORDERED_MAP `pos` — **вес** (точное совпадение, иначе `NOT_FOUND`/`OUT_OF_RANGE`). `KeyPositionRequest.type`, если задан, проверяется на соответствие → `INVALID_ARGUMENT` «Type mismatch».
- `getAndDeleteElementAtPosition` для ORDERED_MAP удаляет **все** элементы с данным весом, возвращает первое значение.
- `deleteElementAtPosition` удаляет диапазон `[pos, end]` (по умолчанию `end = pos`); выход за границы — не ошибка, `OK` с `size=0`.
- `addElementToPositionByValue`: ищет первый элемент, равный `pos`-пивоту, вставляет до (`isBefore=true`) или после. Пивот не найден → `NOT_FOUND`, `size=0`.
- `deleteFromContainerByKeyValue`: VECTOR/LIST/SET/ORDERED_SET — удаление по совпадению **значений** (`values`); MAP/ORDERED_MAP — пара удаляется только при совпадении **и ключа, и значения** (`keys` + `values`).
- `getAndDeleteValueInContainer`: элемент не найден → `NOT_FOUND` (единообразно для MAP и ORDERED_MAP). Для ORDERED_MAP удаляются все записи с совпадающим ключом, возвращается первое значение.
- `updateValueInContainer` и `updateValue` возвращают **старое** значение в `UpdateValueResponse.value`.

### 4.8 Время отправки клиента (`x-hc-client-ts-bin`)

Каждая пишущая операция штампуется на сервере парой `(version, timestamp)` — это основа
версионной репликации и разрешения конфликтов. Источник времени для `timestamp`:

- **Клиент присылает metadata `x-hc-client-ts-bin`** — время отправки запроса в миллисекундах
  от Unix epoch (UTC/GMT-0), **uint64 бинарём (8 байт, little-endian)** — суффикс `-bin`
  обязателен (это бинарная gRPC-метадата). Это рекомендуемый режим: штамп версии ставится
  по часам клиента.
- **Заголовка нет (старый клиент)** — сервер берёт время прибытия (начало обработки,
  свои часы GMT-0) и пишет в лог предупреждение «old client, please update» (раз на поток).

Побочный эффект — **честное отклонение опоздавших записей** (stale write): если по ключу
уже есть версия с `stored_ts > client_ts` (запрос задержался сетью, а ключ за это время
изменился), сервер отклоняет запись с `ABORTED` и текстом
`Write rejected: arrived too late. stored update ts=X, client send ts=Y`.
Это не сбой, а защита от перезаписи более новых данных: клиенту следует перечитать
значение и повторить операцию (см. `error-handling`).

Замечания:

- Часы клиента и сервера должны быть синхронизированы (NTP) — штампы сравниваются
  между собой по всему кластеру.
- Реплицированные команды везут исходный клиентский `timestamp` дальше по кластеру —
  вся кластерная консистентность версий живёт в единой шкале клиентских часов.
- Батчевые и стримовые вызовы штампуются тем же заголовком.

---

## 5. Сервис `DataReplicationService` (внутренний, справочно)

Реализован в `grpc/src/async_replication_server.cxx` (не входит в клиентское API). Используется нодами кластера для репликации и WAL.

| RPC | Request | Response |
|---|---|---|
| `batchMessage` | `BatchMessage{repeated BatchSingleMessage{ReplicationCommandType, BatchCommand}}` | `RepResponse` |
| `singleMessage` | `BatchSingleMessage` | `RepResponse` |

Все типы команд репликации (`LOCK_REQUEST`, `REMOVE`, `CREATE_VALUE`, `UPDATE_VALUE`,
`CREATE_CONTAINER`, `ADD_TO_*`, `REMOVE_*`, `SET_TTL`, `ATOMIC_*`, `UPDATE_IN_CONTAINER` и т.д.)
идут через эти два RPC: команда упаковывается в `BatchCommand` (union-обёртка над
`LockRequest`, `UnLockRequest`, `TtlRequest`, `UpdateRequest`, `CreateRequest`, `GetRequest`,
`CreateContainerRequest`, `KeyPositionRequest`, `KeyRangeRequest`, `AddToRequest`,
`AddToValRequest`, `RemoveFromContainerRequest`, `ContainerGetRequest`,
`UpdateContainerRequest`, `AtomicCas`, `ExchangeRequest`), тип — в `ReplicationCommandType`
(значения см. в `cache.proto`).

### Версионная репликация

`BatchCommand` несёт метаданные версии:

| Поле | Назначение |
|---|---|
| `uint64 version` | Монотонный счётчик мутаций ключа на ноде-источнике. `0` = «без версии» (миграция, свежий create) — применяется без проверок. |
| `uint64 timestamp` | Время мутации (epoch мс, шкала клиентских часов — см. 4.8). |
| `optional bool restore` | `true` = это полный слепок ключа (восстановление после сбоя доставки), только для create-операций: применяющая сторона **пересоздаёт** значение поверх устаревшего. |

Правила применения на реплике (упрощённо):

- Скалярные перезаписи (`CREATE_VALUE`, `UPDATE_VALUE`, `SET_TTL`) — LWW по `timestamp`:
  команда с `stored_ts > cmd_ts` отбрасывается (доставка считается успешной).
- Остальные команды — дедупликация по `version`: `stored_v >= cmd_v` → skip.
- `ADD_TO_TAIL`, `ADD_TO_FRONT`, `ATOMIC_ADD`, `ATOMIC_SUB` — версия игнорируется
  (конкурентные операции с двух нод легитимны); метадата реплики подтягивается до
  `max(stored, cmd)`, чтобы локальная версия не отставала.
- Локи и `REMOVE` — без версионных проверок.
- Применённая команда перезаписывает `version/timestamp` значения — оно источник истины.

`RepResponse`: `status` (все команды применены) и `error_indexes` — индексы
отклонённых команд в батче. Отправитель на отклонённые write-команды отвечает
**восстановлением стейта**: читает актуальное значение ключа и шлёт его заново как
`CREATE_VALUE`/`CREATE_CONTAINER` с `restore=true` (вместо повторной дельты).

Отличие от публичного сервиса: ошибки маршрутизации/локов не применяются (ноды доверенные).

---

## 6. Шпаргалка: какие поля запроса критичны

| RPC | Обязательное / важное |
|---|---|
| Любой | `Key.payload` (байты ключа); `Key.clientId` — если нужны локи/идентификация |
| `createKeyValue` | `key`, `value` (payload + опционально `ttl`, `value_type`) |
| `createContainer` | `key`, `type` (не UNDEFINED), массивы начального наполнения по типу |
| `setTtl` | `ttl` обязателен, абсолютный epoch-мс |
| `lockObject` | `lockType`, `clientId` (и в `Key`, и в `LockRequest`); `lockDuration` = абсолютный epoch-с |
| `getElementAtPosition` и позиционные | `pos` = индекс (VECTOR/LIST) или вес (ORDERED_*) |
| `getElementsInRange` | `pos`, `end` (включительно), `reverse`; только VECTOR/LIST/QUEUE/ORDERED_MAP/ORDERED_SET |
| `addElement` | массивы значений/пар по типу контейнера; `pos` только для VECTOR/LIST |
| `addElementToPositionByValue` | `pos` — **Value**-пивот, `isBefore`, `value[]` |
| `deleteFromContainerByKeyValue` | `values[]` для всех; для MAP/ORDERED_MAP ещё и `keys[]` |
| `getAndDeleteElementsInRange` | `pos`, `end` (включительно, порядок границ не важен), `reverse`; пустое совпадение = пустой стрим |
| Атомики | `value.value_type` = INT/DOUBLE; CAS: `value_type` у `expected` и `toSet` одинаковый; контейнерные атомики: `container_key.pos` (VECTOR/LIST) или `container_key.container_key` (MAP/ORDERED_MAP) |

## 7. Рекомендации по написанию клиента

1. Генерируйте стабы из `cache.proto` штатным `protoc` + gRPC-плагином вашего языка (`package hurricache`).
2. Всегда проверяйте **и gRPC-статус, и payload** — часть ошибок закодирована в ответах (`BoolResponse.value`, `LockStatus`, `IntResponse.size`).
3. Реализуйте обработку редиректа: `FAILED_PRECONDITION` + metadata `x-fastcache-route` → повтор на целевую ноду. Механика едина для всех операций, включая create.
4. Кэшируйте `KeyHint` из ответов и подставляйте в последующие запросы по тому же ключу — ускоряет маршрутизацию.
5. Для стримов читайте до `OK`, собирая батчи по типу контейнера (см. 4.6); не забудьте про пары ключ/значение по индексу для MAP-типов.
6. Проверяйте presence `optional`-полей (`ttl` в `TtlResponse`, `value` в `ValueResponse` и т.д.), а не значения по умолчанию.
7. Присылайте metadata `x-hc-client-ts-bin` (время отправки, epoch мс UTC) на каждый вызов — иначе сервер штампует версии своим временем и пишет warning в лог (см. 4.8). Обрабатывайте `ABORTED` (stale write) как «перечитать и повторить».
