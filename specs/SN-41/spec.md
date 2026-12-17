# SN-41 — Приватное файловое хранилище и метаданные

## 1. Цель
Реализовать в модуле `:app` работу с приватным файловым хранилищем вложений (`files/attachments/` и `files/staging/`) и репозиторий метаданных вложений (`AttachmentRepository`) для **обычных (незащищённых) заметок** (`isProtected = false`) в строгом соответствии с контрактами `APP_CONTRACTS.md`, `DATA_MODEL.md`, `ROOM_IMPLEMENTATION.md` и `FILE_STORAGE_RECOVERY.md`.

Результат задачи должен обеспечивать потоковое копирование входящего файла из `content://` URI в приватный staging с проверкой лимита `50_000_000` байт по фактически прочитанным байтам, атомарную публикацию в `files/attachments/` под случайным внутренним именем (без использования недоверенного `displayName` в путях), фиксацию `AttachmentEntity` и инкремент `Note.revision` / обновление `Note.updatedAt` в одной транзакции Room при активной сессии, безопасное удаление вложений и базовую сверку (reconciliation) непривязанных/staging-файлов.

## 2. Источники и предпосылки
- **Jira:** `SN-41` (*Приватное файловое хранилище и метаданные*).
- **Эпик:** `SN-11` — Вложения заметок.
- **Предшествующие задачи:** `SN-17` (*Схема Room и DAO*) и `SN-40` (*System file picker, входные ограничения 50 МБ*). Завершение `SN-41` разблокирует `SN-42` (*Реализовать файловое преобразование защищённых вложений*) и `SN-29` (*UI прикреплённых файлов*).
- **Технические документы:**
    - `docs/architecture/APP_CONTRACTS.md` (разделы 1, 3, 5) — интерфейс `AttachmentRepository` (`observeAttachments`, `attach`, `deleteAttachment`), модель `AttachmentSummary`, лимит `50_000_000` байт, работа с `ContentResolver` и `SessionManager`.
    - `docs/architecture/FILE_STORAGE_RECOVERY.md` (разделы 1–3, 5–7) — каталоги `files/attachments/` и `files/staging/`, случайные внутренние имена, запрет пути из `displayName`/`storageName` без проверки, порядок `staging → sync → promote → Room transaction → cleanup` и reconciliation.
    - `docs/architecture/DATA_MODEL.md` (разделы 1–3, 8) — таблица `attachments`, уникальность `storageName`, `sizeBytes` в диапазоне `0..50_000_000`, транзакционные границы добавления/удаления вложений.
    - `docs/architecture/ROOM_IMPLEMENTATION.md` (разделы 1–3, 5–8) — `AttachmentDao`, повторная проверка сессии перед выдачей данных или commit, запрет `REPLACE`.
- **Исходное состояние:** в `:app` реализованы `AppDatabase`, `AttachmentDao`, `NoteDao`, `SessionManager`, `AttachmentMetadataSanitizer`, `PickedInputStreamReader`, `ContentResolverInputSource` и `MAX_ATTACHMENT_SIZE_BYTES = 50_000_000L`. `AttachmentRepository` и координатор приватного файлового хранилища ещё не реализованы.

## 3. Границы задачи

### Входит
- Реализация доменной модели `AttachmentSummary` (в `com.sfedu.securenotes.domain.model` согласно `APP_CONTRACTS.md`) и интерфейса `AttachmentRepository` (`observeAttachments`, `attach`, `deleteAttachment` в `com.sfedu.securenotes.domain.repository`).
- Реализация приватного файлового хранилища в `:app` (`com.sfedu.securenotes.core.files`):
    - каталоги `files/attachments/` и `files/staging/` внутри приватного каталога приложения (`context.filesDir`), с безопасным построением путей по доверенным идентификаторам и защитой от path traversal / выхода за пределы приватного каталога;
    - потоковое копирование потока из `content://` URI в новый файл в `files/staging/` (с эксклюзивным созданием файла и контролем лимита `50_000_000` байт по фактически прочитанным байтам), `sync` и публикация под новым случайным именем в `files/attachments/` до Room commit;
    - удаление неиспользуемых/staging-файлов при ошибке или после commit удаления вложения, а также метод сверки (`reconcileOrphanFiles`) по списку `storageName` из `AttachmentDao` (удаление файлов из `staging/` и непривязанных файлов из `attachments/`, без удаления файлов, на которые ссылается Room).
- Реализация `RoomAttachmentRepository` (и при необходимости Use Cases для вложений):
    - `observeAttachments(noteId)` возвращает открытые метаданные `AttachmentSummary` (без `storageName` и без открытия физических файлов);
    - `attach(noteId, inputUri, displayName, mimeType, lease)` проверяет активную сессию (`SessionManager`), существование заметки и её актуальный статус в Room: для обычной заметки (`isProtected == false`) копирует файл, проверяет сессию/ревизию и в одной транзакции Room (`AttachmentDao.insertAttachmentWithNoteRevision`) сохраняет `AttachmentEntity` и обновляет `Note.revision` / `Note.updatedAt`; для защищённой заметки (`isProtected == true`) без `AttachmentCryptoService` / `SN-42` возвращает безопасную ошибку (`ACCESS_DENIED` при неверном/отсутствующем `lease` либо отказ до реализации `SN-42`);
    - `deleteAttachment(attachmentId, lease)` проверяет сессию/права, в одной транзакции Room (`AttachmentDao.deleteAttachmentWithNoteRevision`) удаляет `AttachmentEntity` и обновляет `Note.revision` / `Note.updatedAt`, после чего удаляет физический файл (с безопасным поведением при сбое удаления).
- Подключение `AttachmentRepository` и файлового хранилища в `AppContainer`.
- Написание JVM unit-тестов и Android instrumented-тестов для проверки `attach`, `deleteAttachment`, `observeAttachments`, лимита `50_000_000` байт, запрета path traversal и reconciliation.

### Не входит
- Шифрование/расшифрование вложений через `AttachmentCryptoService` (`SNCF` v1) и copy-on-write при переключении защиты заметки — `SN-37` / `SN-42`.
- UI-экран вложений и запуск системного picker в Jetpack Compose — `SN-29`.
- Изменения схемы Room (`version = 1`) и публичного API `:crypto`.

## 4. Требования
- **R-01.** Физические файлы вложений хранятся исключительно в приватном хранилище приложения (`files/attachments/`, временные — в `files/staging/`) под случайными внутренними именами (`storageName`); недоверенные `displayName` и `mimeType` санитизируются и никогда не используются для формирования файловых путей.
- **R-02.** При `attach` размер проверяется по фактически прочитанным байтам (`<= 50_000_000` байт; при превышении возвращается `AppFailure.FILE_TOO_LARGE`, а staging-файл удаляется без создания записи в Room).
- **R-03.** Успешный `attach` и `deleteAttachment` обновляют `AttachmentEntity` и родительский `Note.revision` / `Note.updatedAt` в одной транзакции Room, предварительно проверяя активную сессию в `SessionManager` (и при потере сессии/конфликте CAS не коммитят запись и убирают orphan-файлы).
- **R-04.** При удалении заметки или при сверке (`reconciliation`) удаляются только файлы из `staging/` и файлы из `attachments/`, не входящие в актуальный набор `storageName` в Room; файлы, на которые ссылается Room, не удаляются.
- **R-05.** `AttachmentSummary` не раскрывает `storageName` и физические пути; ошибки маппятся в типизированные `AppFailure` без логирования содержимого файлов.

## 5. Технические ограничения и контракты
- Соблюдать однонаправленную зависимость `:app → :crypto`; не изменять публичный API `:crypto`.
- Все файловые и Room I/O операции выполнять вне main thread (`Dispatchers.IO`), сериализуя операции по `noteId` (`KeyedMutex<UUID>`).
- Не использовать `REPLACE` для существующих записей в Room.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** Обычные вложения потоково сохраняются в приватное хранилище под случайным именем с контролем лимита `50_000_000` байт и санитизацией `displayName`/`mimeType`.
- [ ] **AC-02 (R-03, R-05).** `attach`, `deleteAttachment` и `observeAttachments` работают через `AttachmentRepository` с проверкой `SessionManager`, CAS/транзакциями Room и типизированными `AppFailure`.
- [ ] **AC-03 (R-04).** Удаление вложения и reconciliation корректно убирают непривязанные/staging-файлы и сохраняют файлы, на которые ссылается Room; unit- и instrumented-тесты проходят успешно.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  .\gradlew.bat :app:compileDebugAndroidTestKotlin
  .\gradlew.bat :app:connectedDebugAndroidTest
  ```