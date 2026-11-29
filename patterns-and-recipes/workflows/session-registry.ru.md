# Рецепт 10. Distributed Session Registry: TTL, heartbeat и гонка с logout

## 1. Проблема

Реестр активных сессий: сессия должна сама истекать, если клиент перестал
подавать признаки жизни, продлеваться heartbeat'ом, и корректно завершаться
logout'ом. Тонкое место — гонка «logout против heartbeat»: одна нода делает
logout, другая в тот же момент продлевает сессию. Без аккуратной схемы
heartbeat «оживляет» уже закрытую сессию — и пользователь оказывается залогинен
после выхода.

## 2. Конкурентный сценарий

Сессия `u-1` жива (версия 3, TTL 60 секунд). Одновременно: logout (удаление
ключа) и heartbeat (продление). Честный исход: ровно один терминальный
результат — либо heartbeat выиграл (сессия жива, версия увеличилась), либо
logout (сессия удалена), и никакой поздний heartbeat не воссоздаёт удалённую
сессию. Наивная реализация «heartbeat = create-if-absent с новым TTL» именно
что воскрешает сессию после logout.

## 3. Наивное решение и почему оно ломается

```text
heartbeat():
    if not exists(session):
        create(session, ttl)   # продлеваем "мёртвую" сессию
    else:
        refresh_ttl(session)
```

Проверка существования и создание разнесены: heartbeat, стартовавший до logout
и завершивший после, пересоздаёт ключ — сессия «воскресла». Правильный ответ:
heartbeat никогда не создаёт ключ, а только **атомарно меняет существующий** —
тогда после logout ему просто не на чём сработать.

## 4. Решение на HurriCache

- Один ключ на сессию с `ttl` = таймаут сессии: истечение TTL само по себе
  закрывает «зависшую» сессию — отдельный «сервис чистки» не нужен.
- В значении — номер версии. Heartbeat: `compare_and_set(version, version+1)`
  + `set_ttl` на новый таймаут. CAS требует существующий ключ с ожидаемым
  значением: после logout ключа нет, и heartbeat завершается как `expired` —
  воссоздание исключено построением.
- **Гонка logout/heartbeat разрешается CAS**: пока ключ жив, heartbeat его
  продлевает; как только logout удалил ключ, все последующие heartbeat
  получают `KeyNotFoundError` и признают сессию мёртвой. Ровно один
  терминальный исход.
- **Ретрай без лишнего чтения**: неудачный CAS возвращает наблюдаемое старое
  значение — берём его как новую версию и повторяем, не делая `get` заново.
- Крайний случай «CAS успешен, но logout прошёл до `set_ttl`»: `set_ttl`
  получает `KeyNotFoundError` → heartbeat честно отвечает `expired`, сессия не
  воскресает.

Заметка о версии: версия — это «доказательство жизни» heartbeat'а; каждый
успешный heartbeat монотонно её увеличивает, поэтому повторная доставка старого
heartbeat не откатывает версию назад (CAS по устаревшему значению не пройдёт).

## 5. Блок-схема алгоритма

```mermaid
flowchart TD
    H[Heartbeat] --> R["get version сессии"]
    R --> M{Ключ есть?}
    M -- нет --> E[expired: сессия мертва]
    M -- да --> K["CAS version → version+1"]
    K --> D{CAS успешен?}
    D -- NotFound --> E
    D -- нет --> O["Взять наблюдаемое значение из ответа CAS"]
    O --> K
    D -- да --> T["set_ttl новый таймаут"]
    T --> U{Ключ ещё есть?}
    U -- да --> A[alive]
    U -- нет --> E
    L[Logout] --> X["remove ключ: сессия закрыта"]
```

## 6. Диаграмма последовательности

```mermaid
sequenceDiagram
    participant H as Heartbeat
    participant L as Logout
    participant HC as HurriCache

    H->>HC: get(session) → version=3
    par гонка
        L->>HC: remove(session)
        H->>HC: CAS(3 → 4)
    end
    HC-->>H: CAS OK → version=4
    H->>HC: set_ttl(session, 60s)
    HC-->>H: NOT_FOUND (logout выиграл)
    Note over H: heartbeat честно отвечает expired
    H->>HC: поздний heartbeat
    HC-->>H: get → NOT_FOUND: expired
    Note over H,HC: сессия не воскресает после logout
```

## 7. Код Python

Полный пример: [`examples/python/session-registry/main.py`](../examples/python/session-registry/main.py).
Запуск: `PYTHONPATH=<путь к hurricache-python-client> python3 main.py`.
Ключевой фрагмент:

```python
res = cache.compare_and_set(SESSION, expected_value=version, new_value=version + 1)
if res.success:
    try:
        cache.set_ttl(SESSION, ttl=SESSION_TTL_MS)
    except KeyNotFoundError:
        # logout won between our CAS and the TTL refresh
        outcome["value"] = "expired"
        return True
    outcome["value"] = "alive"
    return True
current["value"] = None if res.expected_value is None else int(res.expected_value)
return False
```

## 8. Код Go

Полный пример: [`examples/go/session-registry/main.go`](../examples/go/session-registry/main.go).
Запуск: `go run ./session-registry` из каталога `examples/go`.
Ключевой фрагмент:

```go
res, err := c.CompareAndSet(ctx, sessionKey, version, version+1, hurricache.Options{})
if err != nil {
    if isNotFound(err) {
        outcome = "expired"
        return true, nil
    }
    return false, err
}
if res.Swapped {
    if _, err := c.SetTTL(ctx, sessionKey, ttl, hurricache.Options{}); err != nil {
        if isNotFound(err) {
            // logout won between our CAS and the TTL refresh
            outcome = "expired"
            return true, nil
        }
        return false, err
    }
    outcome = "alive"
    return true, nil
}
```

## 9. Разбор ошибок и граничных случаев

- **Воскрешение сессии** — исключено построением: heartbeat только меняет
  существующий ключ через CAS и никогда не создаёт новый; после logout ему
  не на чём сработать (`expired`).
- **Гонка CAS vs logout** — если CAS прошёл, а ключ удалён до `set_ttl`,
  heartbeat отвечает `expired`: терминальный исход ровно один, сессия не
  воскресает «наполовину».
- **Повторная доставка heartbeat** — CAS по устаревшей версии не проходит:
  наблюдаемое значение из ответа CAS становится новой точкой ретрая, цикл
  сходится.
- **Истёкший TTL во время heartbeat** — ключ исчезает сам; heartbeat получает
  `NotFound` и отвечает `expired` — корректное закрытие зависшей сессии.
- **Отличие NotFound от транспортных ошибок** — `KeyNotFoundError` (Python) /
  `codes.NotFound` (Go) означает «сессии нет» — это финальный ответ
  (`expired`); транспортный сбой — ретрай по политике приложения.

## 10. Ограничения и гарантии

- Сессия моделируется одним значением-версией; данные профиля/права — отдельным
  ключом, рецепт покрывает только жизненный цикл «alive/продлена/закрыта».
- «Exactly once» продления не заявляется: повторный heartbeat идемпотентен
  благодаря версии, но два heartbeat'а с одной версией от разных нод — это
  конфликт приложения, решается тем, что версию продлевает только владелец
  сессии.
- Точность TTL — движковое истечение ключа (порядок секунды); для SLA на границе
  таймаута это приемлемо, для строгих дедлайнов делайте запас в TTL.
- Согласованность — на уровне одного значения под CAS; это не строгая
  консистентность набора ключей: logout «всех сессий пользователя» делайте
  явным обходом его ключей.
- Для перечисления живых сессий используйте отдельный set-участник
  (`sessions:<user>`), обновляемый теми же heartbeat/logout — реестр здесь
  покрывает одну сессию, а не их индекс.
