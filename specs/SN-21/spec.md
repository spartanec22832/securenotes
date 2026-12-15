# SN-21 — Подключить protected body к NoteCryptoService

## 1. Цель
Реализовать работу с телом защищённых заметок (`isProtected = true`) в модуле `:app` поверх `NoteCryptoService` (`SNNB` v1 AES-GCM), `RoomNoteRepository` / `NoteDao` и `SessionManager` (`ProtectedActionToken`, `ProtectedEditLease`, `BackgroundSavePermit`), сохраняя `title` открытым, а зашифрованное тело — в `encryptedContent` (`plainContent = NULL`).

## 2. Источники и предпосылки
- **Jira:** `SN-21` (*Подключить protected body к NoteCryptoService*).
- **Эпик:** `SN-7` — Заметки и база данных.
- **Предшествующие задачи:** `SN-18` (*Repository и CRUD обычных заметок*), `SN-32` (*SessionManager, блокировка в фоне и reauth для защищённых заметок*) и `SN-36` (*NoteCryptoService AES-GCM*). Завершение `SN-21` разблокирует `SN-22`, `SN-23`, `SN-28` и `SN-45`[cite: 19].
- **Технические документы:**
    - `docs/architecture/APP_CONTRACTS.md` — контракты `ProtectedNoteUseCases`, `ProtectedOpened`, `ProtectedActionToken`, `ProtectedEditLease`, `BackgroundBodySaver`, `PendingBodySave`, `BackgroundSavePermit`, маппинг `CryptoError → AppFailure` и правила безопасности логов/памяти.
    - `docs/architecture/ROOM_IMPLEMENTATION.md` — транзакционные границы создания защищённой заметки, сохранения защищённого body через CAS (`updateProtectedBodyCas`), проверки `SessionManager` и фонового flush.
    - `docs/crypto/CRYPTO_INTEGRATION.md` — порядок вызовов `:app → :crypto` для создания, открытия и автосохранения защищённой заметки (`noteId` до шифрования, выполнение криптографии на IO, запрет на подмену реальной криптографии фейками в продакшн-коде).
    - `docs/security/AUTHENTICATION_IMPLEMENTATION.md` и `docs/security/VAULT_LIFECYCLE.md` — проверка эпохи сессии, одноразового токена `OPEN`, редакторского lease и фонового `LOCKING` (таймаут 1500 мс).
- **Исходное состояние:** в `:app` реализованы `RoomNoteRepository`, `NoteDao` (включая `updateProtectedBodyCas`), `PinVerifier`, `VaultStateRepository`, `SessionManager` и `AccessGateImpl`; в `:crypto` реализованы `AndroidKeyManager`, `NoteEnvelopeCodec`, `AesGcmEngine`, `AndroidNoteCrypto` и `CryptoFactory`. `ProtectedNoteUseCases` и подключение `CryptoFactory` в `AppContainer` ещё не реализованы.

## 3. Границы задачи

### Входит
- Реализация публичного интерфейса `ProtectedNoteUseCases` и модели `ProtectedOpened` в пакете `com.sfedu.securenotes.domain.usecase` (согласно `APP_CONTRACTS.md`), а также их реализации (например, `ProtectedNoteUseCasesImpl`):
    - `createProtected(input: CreateNoteInput): AppResult<UUID>` — требует разблокированное приложение (`SessionManager`), генерирует `noteId` **до** шифрования, шифрует UTF-8 байты тела через `NoteCryptoService.encrypt(plaintext, NoteCryptoContext(noteId))` вне main thread (`Dispatchers.IO`), вставляет в Room `NoteEntity` с `title = input.title`, `plainContent = NULL`, `encryptedContent = envelope`, `isProtected = true`; при ошибке криптографии или хранилища запись в Room не создаётся;
    - `open(id: UUID, grant: ProtectedActionToken): AppResult<ProtectedOpened>` — атомарно проверяет и потребляет одноразовый токен `OPEN` для `(id, sessionEpoch)` через `SessionManager`, проверяет актуальность записи и `isProtected == true` в Room, расшифровывает `encryptedContent` через `NoteCryptoService.decrypt` на IO, и только при успехе выдаёт `ProtectedEditLease` (через `consumeOpenTokenAndIssueLease`) и `ProtectedOpened(snapshot, lease)`;
    - `saveProtectedBody(id: UUID, markdown: String, lease: ProtectedEditLease, expectedRevision: Long): AppResult<Long>` — проверяет активный `ProtectedEditLease` (принадлежность `id`, редактор, `sessionEpoch`, отсутствие отзыва), шифрует новый текст с новым IV до Room-транзакции, повторно проверяет lease/эпоху на checkpoint перед commit и обновляет **только** `encryptedContent`, `revision` и `updatedAt` через CAS (`updateProtectedBodyCas`), возвращая `CONFLICT` при несовпадении ревизии и `ACCESS_DENIED` при недействительном lease/сессии;
    - `setProtection(...)` и `deleteNote(...)` в рамках контракта `ProtectedNoteUseCases` (с соблюдением требований к токенам/правам и без выхода за пределы `SN-22` по copy-on-write вложений при смене защиты).
- Реализация внутреннего `BackgroundBodySaver` для фонового сохранения несохранённого защищённого (и обычного) текста по `PendingBodySave` + `BackgroundSavePermit` в рамках `LOCKING` и таймаута `1500` мс с обязательной проверкой permit/эпохи/снимка на checkpoint и без перезаписи конфликтующего текста.
- Маппинг `CryptoError` в `AppFailure` без утечки секретов и чувствительных данных в логах, `toString()` и исключениях.
- Подключение `CryptoFactory.create(applicationContext)`, `ProtectedNoteUseCases` и `BackgroundBodySaver` в `AppContainer` (без подмены реальной криптографии или авторизации заглушками в `src/main`).
- Написание модульных (JVM) и интеграционных (Android) тестов для проверки всех сценариев `SN-21`.

### Не входит
- Полноценный copy-on-write оркестратор смены защиты для вложений (`FileTransitionCoordinator`) — `SN-22` / `SN-42`.
- Регрессионные тесты поиска после подключения шифрования — `SN-23`.
- UI-экраны защищённой заметки и повторной аутентификации в Compose — `SN-28`.
- Изменения в модуле `:crypto`.

## 4. Требования
- **R-01.** В Room для защищённой заметки `title` хранится открыто, `plainContent` равен `NULL`, а `encryptedContent` содержит полный бинарный конверт `SNNB` v1, полученный от `NoteCryptoService.encrypt`. При ошибках криптографии/хранилища не создаётся частичная запись.
- **R-02.** Чтение и расшифрование защищённого тела (`open`) возможны только при разблокированной сессии и после атомарного потребления свежего одноразового токена `ProtectedActionToken` (`OPEN`) для данного `noteId` и текущей `sessionEpoch`. При отказе или ошибке целостности/ключа `ProtectedEditLease` не выдаётся и текст не раскрывается.
- **R-03.** Сохранение защищённого тела (`saveProtectedBody`) не обходит `SessionManager`: проверяет действующий `ProtectedEditLease` для `(noteId, sessionEpoch)` до шифрования и повторно на checkpoint перед Room commit, шифрует новый текст на IO, выполняет CAS по `expectedRevision` (`updateProtectedBodyCas`) и не изменяет `title`, `isFavorite`, `categoryId` или чужие изменения при `CONFLICT`.
- **R-04.** При переходе в фон (`LOCKING`) новые операции по lease отклоняются, а финальный flush несохранённого защищённого тела проходит исключительно через `BackgroundBodySaver` с проверкой `BackgroundSavePermit` и таймаутом до `1500` мс.
- **R-05.** Ошибки `:crypto` корректно маппятся в `AppFailure` (`KEY_MISSING`, `KEY_UNAVAILABLE`, `INTEGRITY_FAILURE`, `STORAGE_FAILURE`, `INTERNAL_ERROR`); `markdown` и секреты не логируются и не попадают в `toString()` или `SavedStateHandle`.
- **R-06.** Покрыть `ProtectedNoteUseCases`, `BackgroundBodySaver`, CAS-конфликты, ошибки целостности/ключа и контроль доступа/сессий JVM unit- и Android instrumented-тестами.

## 5. Технические ограничения и контракты
- Сохранять однонаправленную зависимость `:app → :crypto`; не изменять публичный API `:crypto`.
- Все криптографические вызовы выполнять вне main thread (`Dispatchers.IO`).
- Занулять временные байтовые массивы с plaintext/секретами после использования, где это допустимо.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-05).** В Room у защищённой заметки открыт `title`, `plainContent == NULL`, а тело хранится в зашифрованном виде (`SNNB` v1); ошибки криптографии маппятся в `AppFailure` без утечки секретов.
- [ ] **AC-02 (R-02, R-03).** Доступ к защищённому телу и его сохранение организованы через `ProtectedActionToken` (`OPEN`) и `ProtectedEditLease` с проверкой `SessionManager`, CAS по `revision` и обработкой `CONFLICT` / `INTEGRITY_FAILURE` / `KEY_MISSING`.
- [ ] **AC-03 (R-04, R-06).** Защищённые методы не обходят `SessionManager` и фоновый `BackgroundSavePermit`; unit- и instrumented-тесты проходят успешно.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  .\gradlew.bat :app:connectedDebugAndroidTest
  ```