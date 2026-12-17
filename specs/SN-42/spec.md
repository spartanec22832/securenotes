# SN-42 — Реализовать файловое преобразование защищённых вложений

## 1. Цель
Реализовать в модуле `:app` безопасную работу с защищёнными вложениями (`isEncrypted = true` / защищённые заметки) и внутренний copy-on-write координатор файловых преобразований (`FileTransitionCoordinator`, `StagedFileSet`, `StagedFileEntry`) поверх `AttachmentCryptoService` (`SNCF` v1), `PrivateAttachmentStorage`, `RoomAttachmentRepository` и `SessionManager` в строгом соответствии с `APP_CONTRACTS.md`, `FILE_STORAGE_RECOVERY.md`, `CRYPTO_API.md` и `CRYPTO_INTEGRATION.md`.

Результат задачи должен обеспечивать потоковое шифрование входящего потока в приватный staging без промежуточного plaintext-файла при защищённом `attach` (при наличии действующего `ProtectedEditLease` и активной сессии), проверку `ProtectedEditLease` при `deleteAttachment` для защищённых заметок, очистку staging/новых файлов при отзыве доступа до Room commit, а также подготовку (`stageChangeProtection`), публикацию (`promoteNewFiles`), откат (`abortBeforeCommit`) и пост-commit очистку (`cleanupAfterCommit`) новых файлов при смене статуса защиты для `SN-22`.

## 2. Источники и предпосылки
- **Jira:** `SN-42` (*Реализовать файловое преобразование защищённых вложений*).
- **Эпик:** `SN-11` — Вложения заметок.
- **Предшествующие задачи:** `SN-32` (*SessionManager, блокировка в фоне и reauth для защищённых заметок*) и `SN-41` (*Приватное файловое хранилище и метаданные*). Завершение `SN-42` разблокирует `SN-22` (*Реализовать переключение защиты заметки и Room commit*), `SN-29`, `SN-43` и `SN-46`.
- **Технические документы:**
    - `docs/architecture/APP_CONTRACTS.md` (разделы 3, 5, 6, 8) — контракты `AttachmentRepository.attach/deleteAttachment`, `FileTransitionCoordinator`, `StagedFileSet`, `StagedFileEntry`, маппинг `CryptoError → AppFailure` и инварианты безопасности.
    - `docs/architecture/FILE_STORAGE_RECOVERY.md` (разделы 1–7) — защищённый `attach` без промежуточного plaintext-файла, протокол copy-on-write при смене защиты (`stage → sync → promote → Room transaction → cleanup`), отзыв доступа до commit и reconciliation.
    - `docs/crypto/CRYPTO_API.md` (разделы 3, 6, 9, 11) — `AttachmentCryptoService.encrypt(input, encryptedStaging, context)` и `AttachmentCryptoService.decryptForUnprotect(encryptedFile, plaintextStaging, context)`, лимит `50_000_000` байт, обработка на `Dispatchers.IO` и закрытие `InputStream` вызывающей стороной.
    - `docs/crypto/CRYPTO_INTEGRATION.md` (разделы 3–5, 7) — последовательность вызовов для защищённого `attach`, `deleteAttachment` и `FileTransitionCoordinator`.
- **Исходное состояние:** в `:app` реализованы `PrivateAttachmentStorage`, `RoomAttachmentRepository` (с базовой поддержкой обычных вложений и проверкой lease при `deleteAttachment`), `SessionManager`, `KeyedMutex` и `CryptoError.toAppFailure()`. В `:crypto` определён интерфейс `AttachmentCryptoService` (`encrypt`, `decryptForUnprotect`), но его полная реализация (`SNCF` / `SN-37`) может ещё не быть завершена, поэтому в `:app` должен использоваться контракт `AttachmentCryptoService` (в продакшн-коде подключается из `CryptoFactory.create(appContext).attachments`, а в тестах — тестовые двойники / реализации `AttachmentCryptoService`).

## 3. Границы задачи

### Входит
- Подключение `AttachmentCryptoService` в `RoomAttachmentRepository` и файловый слой `:app`:
    - при `attach(noteId, inputUri, displayName, mimeType, lease)` для защищённой заметки (`isProtected == true`): проверка действующего `ProtectedEditLease` (принадлежность `noteId`, активная сессия, совпадение `sessionEpoch` — при нарушении возвращается `AppFailure.ACCESS_DENIED`); открытие потока через `ContentResolver`, передача потока напрямую в `AttachmentCryptoService.encrypt(input, encryptedStaging, AttachmentCryptoContext(noteId, attachmentId))` на `Dispatchers.IO` **без создания промежуточного plaintext-файла**, закрытие `input` в блоке `finally`, продвижение в `files/attachments/` под новым случайным `storageName`, повторная проверка lease/сессии/ревизии перед Room commit и вставка `AttachmentEntity` (`isEncrypted = true`) с инкрементом `Note.revision` и обновлением `Note.updatedAt` в одной транзакции Room; при отзыве сессии/lease до commit или ошибке шифрования/CAS — удаление staging/нового файла и отказ без изменения Room;
    - при `deleteAttachment(attachmentId, lease)` для защищённой заметки: строгая проверка действующего `ProtectedEditLease` (`lease != null` и привязанного к родительской заметке и активной сессии; при неверном/отсутствующем lease — `AppFailure.ACCESS_DENIED` до изменения Room/файлов), атомарное удаление `AttachmentEntity` и обновление `Note.revision` / `Note.updatedAt` в одной транзакции Room и удаление физического файла.
- Реализация внутреннего протокола copy-on-write в `com.sfedu.securenotes.core.files` (`StagedFileSet`, `StagedFileEntry`, `FileTransitionCoordinator` и его реализация, например `AttachmentFileTransitionCoordinator`) в точном соответствии с `APP_CONTRACTS.md` (раздел 6) и `FILE_STORAGE_RECOVERY.md` (раздел 4):
    - `stageChangeProtection(noteId, targetProtected, expectedRevision)` — без изменения/удаления существующих файлов подготавливает новые версии вложений под новыми случайными именами в `staging` (`plain → protected` через `AttachmentCryptoService.encrypt` из исходного приватного файла; `protected → plain` через `AttachmentCryptoService.decryptForUnprotect` в приватный staging-файл); при любой ошибке удаляет созданные staging-файлы и не трогает старые;
    - `promoteNewFiles(staged)` — публикует готовые новые файлы под их новыми именами в `attachments/`, не изменяя и не удаляя старые файлы; при ошибке убирает новые файлы;
    - `abortBeforeCommit(staged)` — удаляет новые staging/promoted-файлы, если commit в Room ещё не выполнен, не затрагивая файлы, на которые всё ещё ссылается Room;
    - `cleanupAfterCommit(staged)` — безопасно удаляет старые версии файлов после подтверждённого Room commit (с проверкой актуальных ссылок в Room), не затрагивая новые файлы.
- Подключение координатора и `AttachmentCryptoService` в `AppContainer`.
- Написание JVM unit-тестов и Android instrumented-тестов для защищённого `attach/deleteAttachment`, отзыва доступа до commit и всех шагов `FileTransitionCoordinator` (`stageChangeProtection`, `promoteNewFiles`, `abortBeforeCommit`, `cleanupAfterCommit`).

### Не входит
- Сам Room commit переключения защиты заметки в `ProtectedNoteUseCases.setProtection` (`SN-22`), однако `FileTransitionCoordinator` должен предоставлять готовый и проверенный файловый протокол для `SN-22`.
- Реализация кодека/сервиса `SNCF` внутри модуля `:crypto` (`SN-37`), если он ещё не реализован (используется интерфейс `AttachmentCryptoService` и `CryptoFactory.attachments`).
- UI-экран вложений в Compose (`SN-29`) и редактирование `specs/SN-42/spec.md`.

## 4. Требования
- **R-01.** Защищённый `attach` требует действующий `ProtectedEditLease`, привязанный к `noteId` и активной сессии; шифрует поток через `AttachmentCryptoService.encrypt` напрямую в приватный staging-файл без промежуточного plaintext-файла, закрывает входной поток и удаляет staging/новый файл при отзыве доступа до commit или ошибке.
- **R-02.** Защищённый `deleteAttachment` при отсутствии или невалидности `ProtectedEditLease` возвращает `AppFailure.ACCESS_DENIED` и не меняет Room или физические файлы.
- **R-03.** `FileTransitionCoordinator` реализует copy-on-write преобразование вложений при переключении защиты (`plain → protected` через `encrypt`, `protected → plain` через `decryptForUnprotect`) без изменения/удаления старых файлов до Room commit, с поддержкой `promoteNewFiles`, `abortBeforeCommit` и `cleanupAfterCommit`.
- **R-04.** При отзыве доступа/блокировке сессии или ошибке до контрольной точки Room commit новые файлы удаляются (`abortBeforeCommit`), а старые файлы остаются нетронутыми; после успешного commit `cleanupAfterCommit` удаляет только старые файлы, не используемые актуальным состоянием Room.
- **R-05.** Все файловые и криптографические операции выполняются на `Dispatchers.IO`, без утечки секретов и без изменения публичных контрактов `:crypto`.

## 5. Технические ограничения и контракты
- Сохранять однонаправленную зависимость `:app → :crypto`; не изменять публичный API `:crypto`.
- Не создавать промежуточные plaintext-файлы при шифровании (`plain → protected`).
- Не удалять файлы, на которые ссылается актуальное состояние Room.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** Защищённый `attach` шифрует поток через `AttachmentCryptoService.encrypt` в приватный staging без plaintext-промежуточного файла, проверяет `ProtectedEditLease` и удаляет файлы при отказе/отзыве доступа до commit; защищённый `deleteAttachment` отклоняет невалидный/отсутствующий lease с `ACCESS_DENIED`.
- [ ] **AC-02 (R-03, R-04).** `FileTransitionCoordinator` корректно выполняет `stageChangeProtection`, `promoteNewFiles`, `abortBeforeCommit` и `cleanupAfterCommit` с использованием `encrypt` и `decryptForUnprotect`, сохраняя старые файлы при сбое и очищая их после commit.
- [ ] **AC-03 (R-05).** Unit- и instrumented-тесты проходят успешно, `git diff --check` без замечаний.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  .\gradlew.bat :app:compileDebugAndroidTestKotlin
  .\gradlew.bat :app:connectedDebugAndroidTest
  ```