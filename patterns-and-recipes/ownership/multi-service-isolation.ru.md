# Рецепт 22. Multi-Service State Isolation: граница между сервисами на ключах

## 1. Проблема

Несколько сервисов делят одно хранилище: у каждого своё состояние, и ошибка
(баг, ручная операция, перепутанный ключ) в одном сервисе не должна портить
состояние другого. Пространства имён помогают, но не защищают: ключ другого
сервиса физически доступен любому. Нужна исполняемая движком граница «этот
ключ меняет только этот сервис». Семантика `clientid` — в
[преамбуле](README.ru.md).

## 2. Конкурентный сценарий

Сервис A (`client_id=100`) владеет `recipe:r22:state:svc-a`, сервис B
(`client_id=200`) — `recipe:r22:state:svc-b`. Каждый пишет в свой ключ, затем
каждый пытается записать в чужой. Честный итог: свои записи проходят, чужие
отклоняются движком (`PermissionDenied`), состояния не пересекаются.

## 3. Наивное решение и почему оно ломается

```text
# префиксы ключей по сервисам: svc-a:*, svc-b:*
write("svc-b:state", value)   # из сервиса A по ошибке — никто не помешает
```

Префикс — лишь договорённость об именовании: операция на чужом ключе пройдёт,
и пострадавший сервис увидит разрушенное состояние постфактум. Правильный
ответ: граница должна **проверяться на каждой операции** — каждый сервис
владеет своими ключами по `client_id`.

## 4. Решение на HurriCache

- Каждый сервис берёт WRITE-блокировку со своим `client_id` на свои ключи:
  `lock(key, WRITE_LOCK, duration, client_id=svc)`. Пока владение активно,
  пишет эти ключи только он; чужие чтения при этом разрешены.
- Чужая запись — `PermissionDeniedError` / `codes.PermissionDenied`: нарушение
  границы останавливается в момент попытки, а не обнаруживается после.
- Блокировки истекают по `duration`; долгосрочное владение — периодический
  re-lock в фоне (см. рецепт 27). Завершение — `unlock`.

Заметка о масштабе: блокировка ставится на ключ. Если у сервиса тысячи ключей,
владение ставится на агрегирующие ключи (конфиг сервиса, корневые записи) или
на ключи-партиции — см. рецепт 28.

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    A[Сервис A id=100] --> LA["lock WRITE recipe:r22:state:svc-a"]
    B[Сервис B id=200] --> LB["lock WRITE recipe:r22:state:svc-b"]
    LA --> WA["write svc-a OK"]
    LB --> WB["write svc-b OK"]
    WA --> X1["A → write svc-b"]
    X1 --> P1[PermissionDenied]
    WB --> X2["B → write svc-a"]
    X2 --> P2[PermissionDenied]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant A as Service A (id=100)
    participant B as Service B (id=200)
    participant HC as HurriCache

    A->>HC: lock WRITE recipe:r22:state:svc-a client_id=100
    B->>HC: lock WRITE recipe:r22:state:svc-b client_id=200
    A->>HC: add svc-a +10 → OK
    B->>HC: add svc-b +20 → OK
    A->>HC: add svc-b +999 client_id=100
    HC-->>A: PermissionDenied
    B->>HC: add svc-a +999 client_id=200
    HC-->>B: PermissionDenied
```

## 7. Код Python

Полный пример: [`examples/python/multi-service-isolation/main.py`](../examples/python/multi-service-isolation/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
# cross-service writes are denied by the engine
for key, attacker in ((KEY_B, SVC_A), (KEY_A, SVC_B)):
    try:
        cache.add(key, delta=999, client_id=attacker)
        raise AssertionError("cross-service write must be denied")
    except PermissionDeniedError:
        pass
```

## 8. Код Go

Полный пример: [`examples/go/multi-service-isolation/main.go`](../examples/go/multi-service-isolation/main.go).
Запуск: `go run ./multi-service-isolation` из каталога `examples/go`.
Ключевой фрагмент:

```go
if _, err := client.Add(ctx, keyB, 999, withID(svcA)); status.Code(err) != codes.PermissionDenied {
    fmt.Fprintln(os.Stderr, "svc-a -> svc-b write must be denied, got:", err)
    os.Exit(1)
}
```

## 9. Разбор ошибок и граничных случаев

- **Чужая запись** — `PermissionDeniedError` / `codes.PermissionDenied`:
  штатный сигнал нарушения границы; логируйте как инцидент (это всегда баг
  вызывающей стороны).
- **Чтение чужого ключа** — под WRITE_LOCK разрешено (закрыта только запись):
  сервис видит чужое состояние, но не может его изменить. Если чужое чтение
  недопустимо — берите GLOBAL (закрывает всё).
- **Истечение владения** — через `duration` ключ освобождается: периодический
  re-lock для долгой работы, иначе чужой сервис сможет захватить ключ.
- **Два сервиса с одним id** — владение идентично: движок различает клиентов
  только по `client_id`; договоритесь об уникальности id на сервис.
- **Захват чужого ключа после unlock/истечения** — разрешён: граница живёт,
  пока активна блокировка; это канал передачи владения, а не обход.

## 10. Ограничения и гарантии

- Это **не изоляция по безопасности**: `client_id` самозаявлен, любой клиент
  может назваться чужим id (см. преамбулу «не ACL»). Граница — от ошибок
  добросовестных сервисов.
- Блокировка на ключ: массовое владение — через агрегирующие ключи или
  партиции; пер-lock на тысячи ключей не масштабируется операционно.
- Чужое чтение под WRITE_LOCK разрешено (закрыта только запись); для полного
  закрытия (и чтения тоже) — GLOBAL.
- Истечение блокировки молча снимает границу: владелец обязан продлевать, пока
  владение нужно.
