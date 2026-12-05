# Интеграция Android Library `:crypto` с приложением Secure Notes

Здесь описаны последовательности вызовов при интеграции `:app` и `:crypto`. Публичные сигнатуры определены в [APP_CONTRACTS.md](../architecture/APP_CONTRACTS.md) и [CRYPTO_API.md](CRYPTO_API.md) и не переопределяются здесь.

## 1. Gradle и создание зависимостей

```kotlin
// settings.gradle.kts
include(":app", ":crypto")

// :app / build.gradle.kts
implementation(project(":crypto"))
```

`:crypto` — Android library (`com.android.library`, собственный `namespace`), собранная совместимой версией Kotlin/AGP. `:app` — единственная Android application. Для тестов `:crypto` есть `src/test` (JVM) и `src/androidTest` (AndroidKeyStore). Никаких внешних Maven/JitPack публикаций не требуется.

Создание в `AppContainer`:

```kotlin
val crypto: CryptoComponents = CryptoFactory.create(applicationContext)
val keys: KeyAdministration = crypto.keys
val notes: NoteCryptoService = crypto.notes
val files: AttachmentCryptoService = crypto.attachments
```

`CryptoFactory.create()` не создаёт новый ключ автоматически, даже если такого ещё нет. `KeyAdministration.initializeNewVault()` вызывается отдельно при первоначальной инициализации vault.

## 2. Обычная и защищённая заметка

**Создание ordinary:** UseCase проверяет app unlocked → Repository генерирует `noteId`, вставляет `plainContent=markdown`, `encryptedContent=NULL`. Crypto вообще не вызывается.

**Создание protected:** UseCase проверяет app unlocked → генерирует `noteId` **до** шифрования → `notes.encrypt(markdown.toByteArray(UTF_8), NoteCryptoContext(noteId))` на IO → при `Ok(envelope)` вставляет Room Note с `isProtected=true`, `plainContent=NULL`, `encryptedContent=envelope`. На `Err` запись **не** создаётся, пользователь получает типизированную ошибку.

**Открыть protected:** `AccessGate.reauthenticateForProtected(noteId, OPEN)` → успешный одноразовый токен → `ProtectedNoteUseCases.open(noteId, grant)` проверяет его и текущую `isProtected` → загрузить envelope из Room → `notes.decrypt(envelope, NoteCryptoContext(noteId))` → только после `Ok` создать `NoteBodySnapshot`, выдать `ProtectedEditLease`, показать текст в редакторе. При tag/AAD failure ничего не показывать и не выдавать активный lease. Любой race с блокировкой должен завершаться отказом.

**Autosave protected:** UI выдаёт новое тело → `saveProtectedBody(noteId, markdown, lease, expectedRevision)` → проверить действующий lease → зашифровать в новый SNNB с **новым IV** → перед транзакцией Room повторно проверить lease/sessionEpoch, `isProtected`, expectedRevision → заменить **только** encryptedContent+revision+updatedAt через CAS → при конфликте не записывать ciphertext поверх текущей версии. При переходе в фон координатор сразу снимает последний dirty-снимок и запускает финальный body-only save через узкий внутренний `BackgroundSavePermit` (до 1 500 мс), не ожидая debounce. В состоянии `LOCKING` обычный lease уже не позволяет начать новую операцию; финальный снимок передаётся только внутреннему `BackgroundBodySaver` из [APP_CONTRACTS.md](../architecture/APP_CONTRACTS.md). Разрешён лишь checkpoint строго привязанного финального снимка. Никаких новых файловых или UI-операций по этому permit не разрешено.

**Открытые метаданные protected:** `renameNote`, `setFavorite`, `setCategory` используют **только** app unlocked; шифрование/расшифрование тела не вызывается, исходный SNNB байт-в-байт остаётся неизменным.

## 3. Attach ordinary и protected

**Ordinary:** системный file picker возвращает `content://` URI → приложение открывает InputStream → считает реально скопированные байты `<=50_000_000` → копирует в private staging → sync → переименовывает в **новое** имя в `files/attachments/` → одной Room transaction вставляет metadata и меняет parent `revision/updatedAt` → cleanup при сбое.

**Protected:** тот же URI, но `AttachmentRepository.attach()` требует активный `ProtectedEditLease` для данной заметки и вызывает `files.encrypt(input, stagedEncryptedFile, AttachmentCryptoContext(noteId, attachmentId))`. Plaintext **не** записывается во внутренний staging перед encrypt. Успех `CryptoResult.Ok(FileCryptoReceipt)` означает завершение СНCF и лимит 50 MB, а не то, что файл уже прикреплён: commit делает `:app`, проверив sessionEpoch/lease в Room и актуальную revision. После возврата picker следует проверить право доступа заново.

**Удалить protected attachment:** active lease → Room delete AttachmentEntity и bump Note revision/updatedAt → физический файл удалить после commit (или reconciliation при сбое). Для удаления **самой защищённой заметки** всегда требуется свежий DELETE_NOTE token.

## 4. Переключение защиты: единый оркестратор

Применяется [FileTransitionCoordinator](../architecture/APP_CONTRACTS.md), реализация в `:app`.

### Ordinary → Protected

1. Требуется app unlocked, reauth не нужен; сериализовать по noteId, зафиксировать `revision`, `noteId`, список Attachment IDs.
2. Шифровать текущий body в SNNB, каждое вложение через `AttachmentCryptoService.encrypt()` в **новый** private staging (из текущих private ordinary-файлов).
3. Убедиться, что **все** результаты успешны, затем опубликовать новые immutable файлы под случайными именами; старые остаются нетронутыми.
4. На коротком session checkpoint и одной Room transaction проверить revision, флаг защиты, полный список вложений; обновить body и ссылки, bump revision/updatedAt.
5. После успешного commit удалить ставшие orphan исходные файлы. Исторический plaintext в SQLite/WAL/флеш-памяти мог остаться; не обещать его физического уничтожения.

### Protected → Ordinary

1. Требуется новая reauth `DISABLE_PROTECTION`, токен одноразовый. Сформировать ограниченный внутренний permit с sessionEpoch/noteId для конкретной операции.
2. Дешифровать body в RAM. Все вложения обработать через `AttachmentCryptoService.decryptForUnprotect` **только** в private, не экспонируемые plaintext staging-файлы. Каждый результат `Ok` возможен только после проверки всех кадров/FINAL/EOF.
3. При любой ошибке **не** менять Room и не удалять исходные ciphertext. Удалить новые staged/plaintext copies; не открывать их внешним приложениям.
4. Перед Room transaction проверить permit/sessionEpoch, revision, неизменность полного состава вложений. Если произошло lock **до checkpoint**, отменить commit и очистить staging.
5. Одной транзакцией обновить body/flag/Attachment пути/revision; затем очистить старые ciphertext. Итоговый ordinary attachment намеренно открыт в private storage.

Файловый copy-on-write — ответственность `:app`. Не объединять физический `rename` и Room в вымышленную общую транзакцию. After-crash reconciliation удаляет только файлы, **не referenced** текущим Room.

## 5. Ошибки: сквозное отображение

| `CryptoError` | `AppFailure` | Правило UI |
|---|---|---|
| `KEY_MISSING` | `KEY_MISSING` | Protected недоступен, ordinary доступен после входа |
| `KEY_UNAVAILABLE` | `KEY_UNAVAILABLE` | Временный/неопределённый отказ, никаких новых ключей |
| `INTEGRITY_CHECK_FAILED` | `INTEGRITY_FAILURE` | Не показывать plaintext, не переписывать данные |
| `INVALID_PAYLOAD`, `UNSUPPORTED_VERSION` | `INTEGRITY_FAILURE` | Сохранить ciphertext и безопасно сообщить об ошибке |
| `SIZE_LIMIT_EXCEEDED` | `FILE_TOO_LARGE` | Удалить staged output |
| `IO_ERROR` | `STORAGE_FAILURE` | Сохранить прежнее committed состояние |
| `INTERNAL_ERROR` | `INTERNAL_ERROR` | Без пользовательских бинарных дампов/секретных логов |

Внутренняя диагностика может различать неправильную версию и повреждение ciphertext, но UI не должен показывать сырые `Throwable.message` с потенциально чувствительными данными.

## 6. Интеграционные проверки

- `:app` использует единственные интерфейсы из [CRYPTO_API.md](CRYPTO_API.md), без локальных дубликатов `CryptoService`; криптографические интерфейсы проверяются независимыми unit-тестами.
- Допускается тестовая fake-реализация под unit-тесты Use Cases; **не** сохранять реальные пользовательские protected-записи с fake шифрованием и исключить fake из Release DI.
- Инструментальные AndroidKeyStore-тесты используют **тестовый alias**, не `secure_notes_master_v1`.
- Перед объединением protected-функциональности проверить неверный `noteId`, неверный `attachmentId`, порчу tag и FINAL, mix-splice кадров, потерю ключа, crash после promote, отзыв lease, неверную revision.
- Проверить source-stream неизвестной длины при 50 000 000 и 50 000 001 байт; после превышения staged output отсутствует.

## 7. Ограничения интеграции

- PIN проверяется на уровне приложения; для AES-ключа используется `userAuthenticationRequired=false`.
- Заголовок и `displayName` вложения открытые, поэтому библиотека их не шифрует.
- SNNB IV внутри BLOB, SNCF IV каждого кадра внутри файла; **не добавлять** отдельную колонку IV в Room.
- `decryptForUnprotect` не является preview/export API; открытый staging файл не должен быть доступен внешним приложениям до commit и вообще не публикуется для просмотра.
- Проверить реализацию инструментальными тестами и фиксированными JVM test vectors для обоих бинарных форматов.
