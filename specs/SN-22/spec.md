# SN-22 — Реализовать переключение защиты заметки и Room commit

## 1. Цель
Реализовать в модуле `:app` полноценное переключение статуса защиты заметки (`setProtection(id, enable, grant)`) в `ProtectedNoteUseCasesImpl` с координацией copy-on-write преобразования вложений через `FileTransitionCoordinator`, проверкой сессии/прав (`SessionManager`, `ProtectedAction.DISABLE_PROTECTION`), атомарным Room commit через CAS (`NoteDao.switchProtectionCas`), безопасным откатом/очисткой файлов и сохранением последней записанной версии при любой ошибке.

## 2. Источники и предпосылки
- **Jira:** `SN-22` (*Реализовать переключение защиты заметки и Room commit*).
- **Эпик:** `SN-7` — Заметки и база данных.
- **Предшествующие задачи:** `SN-21` (*Подключить protected body к NoteCryptoService*), `SN-42` (*Реализовать файловое преобразование защищённых вложений*) и `SN-32` (*SessionManager, блокировка в фоне и reauth для защищённых заметок*). Завершение `SN-22` разблокирует `SN-48` (*Финальная Release-сборка и build*).
- **Технические документы:**
    - `docs/architecture/APP_CONTRACTS.md` (разделы 3–6, 8) — контракт `ProtectedNoteUseCases.setProtection`, правила доступа (`enable = true` при разблокированном приложении; `enable = false` при свежем одноразовом токене `DISABLE_PROTECTION`), `FileTransitionCoordinator` и инварианты безопасности.
    - `docs/architecture/FILE_STORAGE_RECOVERY.md` (разделы 1–7) — порядок `stageChangeProtection → promoteNewFiles → Room transaction (switchProtectionCas) → cleanupAfterCommit` и `abortBeforeCommit` при ошибке/отзыве доступа до commit.
    - `docs/architecture/ROOM_IMPLEMENTATION.md` (разделы 1–3, 5–8) — CAS-переключение защиты (`switchProtectionCas`), проверка `SessionManager` до операции и на checkpoint перед commit, запрет `REPLACE`.
    - `docs/crypto/CRYPTO_INTEGRATION.md` (разделы 3–5, 7) — шифрование/расшифрование тела заметки и вложений на `Dispatchers.IO`, зануление временных буферов.
- **Исходное состояние:** в `:app` реализованы `ProtectedNoteUseCasesImpl` (ранее отклонявший переключение защиты для заметок с вложениями), `AttachmentFileTransitionCoordinator` (`FileTransitionCoordinator`), `NoteDao.switchProtectionCas`, `SessionManager` и `AppContainer`. Необходимо подключить `FileTransitionCoordinator` в `ProtectedNoteUseCasesImpl` / `AppContainer` и довести логику переключения защиты до полного соответствия критериям готовности `SN-22`.

## 3. Границы задачи

### Входит
- Интеграция `FileTransitionCoordinator` в `ProtectedNoteUseCasesImpl` и `AppContainer`:
    - проверка разблокированной сессии (`SessionManager`) до начала операции и на checkpoint перед Room commit;
    - для `enable == false`: проверка и атомарное потребление свежего одноразового токена `ProtectedAction.DISABLE_PROTECTION` для `id` в текущей эпохе сессии (`ACCESS_DENIED` при отсутствии, неверном действии/заметке, просроченном/использованном токене или блокировке);
    - подготовка тела заметки на `Dispatchers.IO` (`plain → protected` через шифрование UTF-8 тела в `SNNB` v1 с занулением временного буфера; `protected → plain` через расшифрование `SNNB` v1 с занулением временного буфера; при ошибке целостности/ключа — возврат соответствующего `AppFailure` без изменения Room и файлов);
    - подготовка вложений через `fileTransitionCoordinator.stageChangeProtection(id, enable, expectedRevision)` и публикация новых файлов через `fileTransitionCoordinator.promoteNewFiles(staged)` без изменения/удаления старых файлов до Room commit;
    - повторная проверка сессии/эпохи и выполнение атомарного CAS-обновления в транзакции Room (`noteDao.switchProtectionCas(...)` с передачей `attachmentUpdates` для всех вложений заметки), увеличивающего `revision` и обновляющего `updatedAt`;
    - при любом сбое, конфликте `revision` (`CONFLICT`), потере сессии (`ACCESS_DENIED`) или ошибке криптографии/хранилища до Room commit — вызов `fileTransitionCoordinator.abortBeforeCommit(staged)`, сохранение в Room и на диске последней записанной версии заметки и её вложений;
    - после успешного Room commit — вызов `fileTransitionCoordinator.cleanupAfterCommit(staged)` и отзыв активного `ProtectedEditLease` заметки при переходе `protected → plain` (`enable == false`).
- Написание JVM unit-тестов и Android instrumented-тестов для переключения защиты заметок (с вложениями и без вложений, в обе стороны, с CAS-конфликтами, отзывкой сессии/токена, ошибками криптографии и восстановлением после сбоев).

### Не входит
- Изменения схемы Room (`version = 1`) и публичного API `:crypto`.
- UI-экраны переключения защиты и вложений в Compose (`SN-28`, `SN-29`).
- Редактирование утверждённого `specs/SN-22/spec.md`.

## 4. Требования
- **R-01.** `setProtection(id, enable = true, grant)` требует разблокированную сессию; `setProtection(id, enable = false, grant)` требует разблокированную сессию и валидный одноразовый токен `ProtectedAction.DISABLE_PROTECTION` для `id`.
- **R-02.** Переключение защиты координирует преобразование тела заметки и всех её вложений через `FileTransitionCoordinator` (`stageChangeProtection` → `promoteNewFiles` → `Room switchProtectionCas` → `cleanupAfterCommit`) с проверкой сессии/CAS и занулением временных буферов plaintext.
- **R-03.** При любой ошибке, конфликте CAS, ошибке целостности/ключа или отзыве доступа/блокировке сессии до Room commit выполняется `abortBeforeCommit`, а в Room и на диске сохраняется последняя записанная версия заметки и её вложений.
- **R-04.** После успешного коммита `cleanupAfterCommit` удаляет только устаревшие файлы вложений, не используемые актуальным состоянием Room, а при переходе `protected → plain` отзывает активный `ProtectedEditLease` для заметки.
- **R-05.** Все криптографические, файловые и Room-операции выполняются вне main thread (`Dispatchers.IO`) с сериализацией по `noteId` и без утечки секретов.

## 5. Технические ограничения и контракты
- Сохранять однонаправленную зависимость `:app → :crypto`; не изменять публичный API `:crypto`.
- Не использовать `REPLACE` для существующих записей в Room.
- Не логировать содержимое заметок, ключи и секретные данные.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** Use Case `setProtection` координирует переключение тела заметки и вложений с `FileTransitionCoordinator` и атомарно фиксирует результат в Room через `switchProtectionCas` с проверкой сессии и токенов.
- [ ] **AC-02 (R-03, R-04).** CAS, сессия и recovery/abort/cleanup проверены; при ошибке или отзыве доступа до commit сохраняется последняя записанная версия заметки и её вложений.
- [ ] **AC-03 (R-05).** Unit- и instrumented-тесты проходят успешно, `git diff --check` без замечаний.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  .\gradlew.bat :app:compileDebugAndroidTestKotlin
  .\gradlew.bat :app:connectedDebugAndroidTest
  ```