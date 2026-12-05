# PIN, биометрия и SessionManager — спецификация реализации

Собственный PIN и системная биометрия открывают приложение; **Keystore AES-ключ не требует аппаратного подтверждения при каждом вызове**. Не считать UI-проверку PIN криптографической авторизацией Keystore.

## 1. Предлагаемые внутренние компоненты `:app`

```text
core/auth/
  PinVerifier           # KDF+constant-time comparison; никогда не возвращает PIN
  PinAttemptLimiter     # failedAttempts, lockUntil, атомарное сохранение
  BiometricGateway      # адаптер к AndroidX BiometricPrompt
  VaultStateRepository  # DataStore marker, verifier metadata, user setting
  SessionManager        # app lock, sessionEpoch, grants, edit leases
  AccessGateImpl        # публичный интерфейс APP_CONTRACTS
```

Публичные имена `AccessGate`, `AppAccessResult`, `ProtectedAccessResult`, `ProtectedActionToken`, `ProtectedEditLease` остаются **только** в [APP_CONTRACTS.md](../architecture/APP_CONTRACTS.md); этот файл не вводит параллельного API.

## 2. Постоянное и временное состояние

| Где | Данные | Запрещено |
|---|---|---|
| DataStore в private storage | Состояние `PROVISIONING/READY`, `pinSalt`, `pinVerifier`, KDF параметры, `failedAttempts`, `lockUntil`, `biometricEnabled`, версия настроек | PIN в открытом виде; plaintext заметок, edit lease, GCM key |
| Android Keystore | Неэкспортируемый мастер AES-ключ | Сырой ключ в Room/DataStore/логах |
| Room | Note/Category/Attachment и `SNNB` envelope | PIN и protected-plaintext |
| Только RAM | Флаг app unlocked, `sessionEpoch`, одноразовые action tokens, активные edit leases, UI sensitive state | Persist grants или serialize в SavedState |

Все изменения счётчика попыток/lockUntil выполнять одним `DataStore.updateData` под локальным mutex, чтобы конкурентные PIN-диалоги не обходили лимит. DataStore не является общей транзакцией с Room и Keystore. При потере DataStore на существующем устройстве не интерпретировать состояние как новый vault без проверки ciphertext/Keystore.

## 3. Первоначальная установка

1. Сверить состояние marker/DataStore, наличие Room пользовательских данных, Keystore alias; отсутствие Note не означает отсутствие ранее созданного vault.
2. Пользователь вводит и повторяет **ровно шесть десятичных цифр**. Во время ввода значений не логировать, не сохранять через `SavedStateHandle`.
3. Сформировать случайную соль длиной не менее 16 байт; получить verifier `PBKDF2WithHmacSHA256` (ориентир 300 000 итераций, окончательно после профилирования). Сохранить параметры, чтобы последующие проверки использовали **записанное**, а не жестко обновлённое значение. `MessageDigest.isEqual` для сравнения verifier.
4. Одной транзакцией DataStore записать verifier, параметры и `PROVISIONING`.
5. В состоянии подтверждённо нового vault вызвать `KeyAdministration.initializeNewVault()`. Проверить `inspectExisting()`.
6. Одной транзакцией DataStore перейти в `READY`, после чего показывать экран входа `READY_LOCKED`; `biometricEnabled=false` по умолчанию.
7. Если последовательность оборвалась, выполнять восстановление по [VAULT_LIFECYCLE.md](VAULT_LIFECYCLE.md); **не** запускать автоматический reset/повторную генерацию существующего ключа.

**Ограничение безопасности:** собственный 6-значный PIN, даже с PBKDF2, уязвим к офлайн-перебору при краже verifier. Этот MVP защищает от обычных попыток входа в интерфейсе, но не обещает стойкость PIN при полном компромиссе приватного хранилища.

## 4. Алгоритм проверки PIN и блокировки

Для каждого PIN-ввода:

1. Атомарно прочитать lock-state; если `lockUntil > currentWallClock`, не запускать KDF и вернуть `LOCKED_OUT` с оставшимся временем.
2. Вычислить verifier из PIN и сохранённых параметров. На успехе сбросить `failedAttempts=0`, `lockUntil=0` в атомарном обновлении и подтвердить authentication event.
3. На ошибке атомарно увеличить счётчик. Когда достигнуто **5** подряд ошибок — сохранить `lockUntil=now+30_000 ms` и сбросить/начать новый счётчик **после** окончания lockout. Нельзя обойти ограничение конкурирующими вызовами: используем mutex вокруг чтения, проверки и обновления.
4. Во время lockout выключить **только** PIN-путь; пользовательская биометрия (если включена и доступна) остаётся разрешённой. Успех биометрии **не** сбрасывает PIN lockout.
5. После истечения 30 секунд снова разрешать PIN; смена системного времени не должна использоваться как гарантированно защищённая аппаратная мера. Для UI в активном процессе использовать `elapsedRealtime`; для восстановления после процесса/ребута — сохранённый wall-clock deadline, проверяя против очевидных аномалий часов.

**Граница:** 30 секунд и пять попыток — продуктовая UX-политика, не криптографический rate limiting против атакующего с полным доступом к данным приложения.

## 5. Биометрия

- После успешной настройки PIN предложить включить системную биометрию **добровольно**. Настройку можно отключить в параметрах.
- Перед показом проверить `BiometricManager.canAuthenticate(...)` с выбранным набором authenticators, совместимым с используемой версией AndroidX Biometric. Не запрашивать `CryptoObject`: для AES-ключа не используется аппаратное подтверждение каждой операции.
- Использовать `BiometricPrompt` и совместимый `FragmentActivity` или `Fragment` host для текущей связки зависимостей; исходный `MainActivity : ComponentActivity` требует адаптации, если используется этот конструктор API.
- В случае отмены/ошибки — `Denied/Cancelled`, **никогда** не выпускать разрешение. Реальная успешная биометрия даёт authentication event, а не доступ к криптографическому ключу напрямую.
- Параметр `biometricEnabled` — предпочтение пользователя, а не доказательство успешного входа. Биометрия не должна работать, если пользователь её отключил или система более не поддерживает выбранный способ.

## 6. `SessionManager`: состояния и приоритеты

```text
READY_LOCKED --success PIN/biometric--> READY_UNLOCKED
READY_UNLOCKED --open ordinary--> READY_UNLOCKED
READY_UNLOCKED --reauth OPEN(noteId)--> edit lease for that note
READY_UNLOCKED --reauth DELETE_NOTE(noteId)--> one-use delete token
READY_UNLOCKED --reauth DISABLE_PROTECTION(noteId)--> one-use unprotect token
READY_UNLOCKED --real background--> LOCKING (UI скрыт, разрешены только действительные background-save permits)
LOCKING --flush / error / timeout--> READY_LOCKED (epoch++; revoke all)
```

Две разновидности полномочий:

- **Одноразовый action token:** `{handleId, sessionEpoch, noteId, action, expiry, consumed}`. Истекает максимум через 30 секунд, потребляется однократно, **после** реального PIN/biometric reauth. Токен для OPEN не годится для DELETE_NOTE и DISABLE_PROTECTION.
- **ProtectedEditLease:** `{handleId, sessionEpoch, noteId, activeEditorId, revoked}`. После OPEN разрешает чтение текущего открытого protected editor и body-save/attach/delete соответствующего вложения **без повторного PIN**. Не даёт права на удаление самой заметки или отключение защиты.

Для обоих объектов UI держит только opaque-handle, оригинальная запись о выдаче хранится в SessionManager. `internal constructor` сам по себе не защищает от подделки внутри модуля; всегда проверяется handleId в RAM-реестре. После process death никакой token/lease не восстанавливается. Lease отзывается при закрытии редактора, смене заметки, явном lock или ошибке. При начале реального перехода в фон lease **сразу** перестаёт разрешать новые действия; допускается только строго ограниченное внутреннее разрешение на финальное сохранение ранее накопленного текста.

**Открытые метаданные:** rename/favorite/category защищённой заметки требуют только `READY_UNLOCKED`, без повторной reauth/decrypt. Protected body не должен попадать в list/search.

## 7. Конкурентность и граница commit

- При **реальном** уходе приложения в фон сразу скрыть sensitive UI, запретить выдачу содержимого из Flow и перевести SessionManager в `LOCKING` без ожидания работы IO на main thread. Одноразовые action tokens и обычные права edit lease перестают разрешать новые действия немедленно. При явной блокировке или тайм-ауте простоя переходить непосредственно в `READY_LOCKED` без фонового flush.
- Если открыт редактор с несохранённым текстом, coordinator снимает в RAM один снимок **последней** локальной версии и стартует body-only save сразу, не ожидая debounce 700 мс. Единственное разрешение `BackgroundSavePermit` — внутренний объект с привязкой к `noteId`, `editorId`, sessionEpoch, версии текста и цели `SAVE_BODY`; он не выдаётся UI, не сериализуется, не позволяет читать тело или изменять вложения. Для ordinary и protected действует одинаковая процедура контроля; protected-снимок шифруется в `SNNB` до Room.
- `BACKGROUND_FLUSH_TIMEOUT_MS = 1_500`. Координатор сериализует старые и финальное сохранение по `noteId`, исключая перезапись нового текста старым. При завершении, ошибке либо истечении времени permit отзывается, `sessionEpoch` увеличивается и наступает `READY_LOCKED`; чувствительные RAM-ссылки освобождаются по возможности. На повторном уходе в фон не создаётся второй permit. Повторный вход возможен лишь после новой PIN/biometric проверки.
- Обычный checkpoint перед Room commit принимает только действующий `ProtectedEditLease`/app session в `READY_UNLOCKED`; во время `LOCKING` он принимает **только** ранее выпущенный и неистёкший `BackgroundSavePermit` на точно указанный body-save. Проверка permit, срока действия и разрешение начать commit синхронизированы с его отзывом. Если отзыв предшествовал checkpoint, commit не допускается. Если короткий checkpoint уже допустил commit, его завершение допускается после lock при скрытом UI. Нельзя блокировать main thread длительной Room-транзакцией.
- Другие защищённые операции (`DISABLE_PROTECTION`, attach/delete, открытие текста) не получают фонового permit. Если `LOCKING` наступило раньше их checkpoint, они отменяются и очищают staging, но уже разрешённый commit может завершиться. Отмена blocking Keystore/FS I/O через `Job.cancel` сама по себе не гарантирована — поздняя работа без checkpoint не должна сохранять результат.
- Разрешения не сохраняются в DataStore; проверка после возврата system picker обязательна. Системные picker/biometric dialogs требуют управляемого lifecycle-исключения, но не разрешают сохранять unlocked UI при произвольном фоне. Внезапный process kill не гарантирует выполнение или завершение финального flush.

**Реализационное замечание:** синхронизация проверки epoch и момента commit требует отдельного теста гонки. Нельзя считать `if (isUnlocked) db.save()` линейризуемой проверкой без общего протокола. Длительные транзакции Room также не должны блокировать UI-hide/lock.

## 8. Реакция на потерю ключа

При `KEY_MISSING` приложение остаётся доступным после PIN/биометрии для ordinary заметок; protected list metadata остаются видны, но protected-body open/setProtection для них запрещены. Не вызывать `initializeNewVault()` автоматически. При системных ошибках `KEY_UNAVAILABLE` не приравнивать их к `KEY_MISSING`; сохранить ciphertext без изменений. Утрата PIN не равна утрате Keystore key; восстановление забытого PIN в MVP не предусмотрено.

## 9. Проверки реализации

- PIN 6 цифр, пустой/короткий/нечисловой ввод отвергается; verifier и соль сохраняются, PIN не логируется.
- Пять неверных PIN → 30 секунд блокируется только PIN, перезапуск процесса сохраняет ограничение; биометрия работает и не сбрасывает таймер.
- Два конкурентных PIN-ввода не обходят лимит; тестировать блокировку/разблокировку на фоне KDF.
- Все три операции OPEN/DELETE_NOTE/DISABLE_PROTECTION требуют свежей reauth, и каждая получает отдельный action token.
- В одной открытой protected заметке body autosave и attachment add/delete проходят по lease; после close, lock или перехода к другой заметке — отказывают.
- Metadata protected меняется без decrypt; ciphertext остаётся байт-в-байт тем же.
- Потеря AES key не уничтожает обычные заметки; при неверном GCM tag UI не получает plaintext.
- После picker и при background повторно проверяется sessionEpoch; нет plaintext-копий в `SavedStateHandle`.
- Фоновый переход при dirty protected/ordinary body: UI закрыт сразу; финальный flush выполняется не более одной попытки и не ждёт debounce. Истечение 1 500 мс до checkpoint запрещает новый commit; после `LOCKED` нельзя использовать прежний lease/permit; разрешённый ранее commit не раскрывает содержимое UI.

## 10. Источники

- [AndroidX BiometricPrompt](https://developer.android.com/reference/androidx/biometric/BiometricPrompt)
- [AndroidX DataStore](https://developer.android.com/topic/libraries/architecture/datastore)
- [Проектный vault lifecycle](VAULT_LIFECYCLE.md)
