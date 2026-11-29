# Рецепт 24. Tenant Data Write Protection: чужие данные не перезаписать

## 1. Проблема

Мультитенантное хранилище: записи каждого арендатора живут в общем кластере
под предсказуемыми ключами (`tenant-a:*`). Ошибка или утечка в коде одного
арендатора не должна дать ему перезаписать данные другого. Префиксы ключей —
не защита: зная ключ, чужая запись пройдёт. Нужна граница, исполняемая
движком на каждой операции. Семантика `clientid` — в [преамбуле](README.ru.md);
важно: это **не** модель безопасности между арендаторами (см. ограничения).

## 2. Конкурентный сценарий

Записи `tenant-a:balance` и `tenant-b:balance` принадлежат арендаторам с
`client_id` 1001 и 1002. Арендатор A пишет в свою запись, затем оба пытаются
писать в чужую (зная ключ). Честный итог: своя запись проходит, чужие
отклоняются (`PermissionDenied`), данные каждого арендатора нетронуты.

## 3. Наивное решение и почему оно ломается

```text
if key.startswith(my_tenant_prefix):
    write(key, value)   # проверка на стороне клиента — а если забыли?
```

Проверка префикса в клиенте — договорённость: один забытый путь записи или
ручной запрос обходит её. Правильный ответ: граница должна проверяться
**движком**, а не вызывающей стороной — владение записью по `client_id`
арендатора.

## 4. Решение на HurriCache

- Арендатор владеет своими записями: `lock(record, WRITE_LOCK, duration,
  client_id=tenant)`. Пока владение активно — только он читает и пишет.
- Запись/чтение с чужим `client_id` — `PermissionDeniedError` /
  `codes.PermissionDenied`: знание ключа не даёт прав.
- Владение истекает по `duration` (продление — re-lock); завершение — `unlock`.
- Идентификаторы арендаторов выдаёт ваша система онбординга (по одному
  `client_id` на арендатора, диапазон — до 2^30).

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    A[Tenant A id=1001] --> LA["lock WRITE rec:a"]
    B[Tenant B id=1002] --> LB["lock WRITE rec:b"]
    LA --> WA["write rec:a OK"]
    WA --> X["A → write rec:b"]
    X --> P1[PermissionDenied]
    LB --> X2["B → write rec:a"]
    X2 --> P2[PermissionDenied]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant A as Tenant A (id=1001)
    participant B as Tenant B (id=1002)
    participant HC as HurriCache

    A->>HC: lock WRITE rec:a client_id=1001
    B->>HC: lock WRITE rec:b client_id=1002
    A->>HC: add rec:a +100 → OK
    B->>HC: add rec:a -50 client_id=1002
    HC-->>B: PermissionDenied
    A->>HC: add rec:b +999 client_id=1001
    HC-->>A: PermissionDenied
    Note over A,B: записи нетронуты: a=100, b=0
```

## 7. Код Python

Полный пример: [`examples/python/tenant-write-protection/main.py`](../examples/python/tenant-write-protection/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
try:
    cache.add(REC_A, delta=-50, client_id=TENANT_B)
    raise AssertionError("tenant-b must not write tenant-a's record")
except PermissionDeniedError:
    pass
```

## 8. Код Go

Полный пример: [`examples/go/tenant-write-protection/main.go`](../examples/go/tenant-write-protection/main.go).
Запуск: `go run ./tenant-write-protection` из каталога `examples/go`.
Ключевой фрагмент:

```go
if _, err := c.Add(ctx, recA, 1, withID(tenantB)); status.Code(err) != codes.PermissionDenied {
    fmt.Fprintf(os.Stderr, "%s must be denied, got: %v\n", what, err)
    os.Exit(1)
}
```

## 9. Разбор ошибок и граничных случаев

- **Чужая запись** — `PermissionDeniedError` / `codes.PermissionDenied`:
  штатная реакция границы; считайте инцидентом вызывающей стороны.
- **Чтение чужой записи** — под WRITE_LOCK разрешено (закрыта только запись):
  чужое состояние видно, но не изменяемо. Если чужое чтение недопустимо —
  GLOBAL.
- **Истечение владения** — через `duration` граница снимается: продлевайте
  re-lock'ом, пока арендатор активен (см. рецепт 27).
- **Один `client_id` на несколько арендаторов** — граница исчезает: id —
  единица изоляции, выдача уникальных id — на онбординге.
- **Посадка после прошлого прогона** — остаточное владение блокирует
  create/remove: дождитесь истечения или снимите блокировку владельцем.

## 10. Ограничения и гарантии

- Это **не безопасность между арендаторами**: `client_id` самозаявлен —
  злонамеренный арендатор может назваться чужим id (см. преамбулу «не ACL»).
  Граница — от ошибок добросовестного кода, а не от атаки; реальная изоляция —
  аутентификация на уровне доступа к кластеру.
- Владение — на ключ: массовая защита — через агрегирующие ключи или партиции
  арендатора (рецепт 28), а не блокировку каждой записи.
- Чужое чтение под WRITE_LOCK разрешено (владение — контроль записи, не
  секретность); для полного закрытия — GLOBAL.
- Истечение `duration` молча снимает защиту: владелец обязан продлевать.
