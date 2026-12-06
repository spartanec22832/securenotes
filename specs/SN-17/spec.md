# SN-17 — Схема Room v1 и DAO

## 1. Цель

Реализовать локальный слой хранения данных первой версии (`version = 1`) на базе Room в модуле `:app`: сущности базы данных (`notes`, `categories`, `attachments`), конвертеры типов, класс базы данных `AppDatabase` с экспортом схемы и набор DAO-интерфейсов с поддержкой оптимистической блокировки (`revision` CAS) и транзакционных операций.

Результат задачи должен создать надёжный фундамент хранения открытых метаданных, обычных заметок и зашифрованных контейнеров без преждевременной реализации репозиториев, криптографии и UI.

## 2. Источники и предпосылки

- **Jira:** [SN-17](https://specvuz-securenotes.atlassian.net/browse/SN-17).
- **Эпик:** SN-7 — Заметки и база данных.
- **Предшествующие задачи:** SN-5 — Подготовка документации по проекту и плана разработки (выполнена). Завершение SN-17 разблокирует задачи SN-18 и SN-41.
- **Технические документы:**
    - [ARCHITECTURE.md](../../docs/architecture/ARCHITECTURE.md) — структура пакетов `:app` (`core/database/`, `data/local/`) и границы слоёв.
    - [DATA_MODEL.md](../../docs/architecture/DATA_MODEL.md) — схема локальных данных Room v1, сущности, индексы, инварианты и правила поиска.
    - [ROOM_IMPLEMENTATION.md](../../docs/architecture/ROOM_IMPLEMENTATION.md) — правила реализации DAO, CAS-запросов, транзакционных границ, экспорта схемы и тестов.
    - [APP_CONTRACTS.md](../../docs/architecture/APP_CONTRACTS.md) — модели и контракты бизнес-слоя, использующие слой данных.
    - [JIRA_BACKLOG.md](../../docs/development/JIRA_BACKLOG.md) — критерии готовности задачи SN-17.
- **Исходное состояние:** в проекте подключён модуль `:crypto` и создана базовая структура `:app` (`AppContainer`, `MainActivity`). В `app/build.gradle.kts` объявлены зависимости Room `2.6.1` (`room-runtime`, `room-ktx`, `room-compiler` через KSP `2.0.21-1.0.25`), используется AGP `8.9.0`, Kotlin `2.0.21`, Java 17, `minSdk 26`, `compileSdk 35`. Пакеты `core/database/` и `data/local/` отсутствуют, экспорт схемы Room (`room.schemaLocation` / папка schemas в Git) и тестовая зависимость `androidx.room:room-testing` ещё не настроены.

Перед реализацией агент обязан сверить эти сведения с актуальным состоянием репозитория. При обнаружении существенных расхождений необходимо запросить согласование.

## 3. Границы задачи

### Входит

- Настройка экспорта схемы Room (`exportSchema = true`) в `app/build.gradle.kts` и сохранение экспортированного JSON-файла схемы `version = 1` в репозитории.
- Добавление тестовой зависимости для проверки Room (включая `room-testing` при необходимости для Android-тестов).
- Реализация конвертеров типов (`UUID ↔ TEXT`) в пакете `com.sfedu.securenotes.core.database`.
- Реализация Room-сущностей `CategoryEntity` (`categories`), `NoteEntity` (`notes`) и `AttachmentEntity` (`attachments`) в пакете `com.sfedu.securenotes.data.local` со всеми индексами, внешними ключами и ограничениями.
- Реализация DAO-интерфейсов (`NoteDao`, `CategoryDao`, `AttachmentDao`) для:
    - создания и чтения заметок без раскрытия `encryptedContent` в запросах списков и поиска;
    - атомарного обновления тела (`plainContent` и `encryptedContent`) с проверкой `revision` (CAS);
    - изолированного обновления открытых метаданных (`title`, `isFavorite`, `categoryId`) с проверкой `revision` без чтения и перезаписи тела заметки;
    - CRUD-операций категорий и транзакционного сброса `categoryId` с обновлением `revision`/`updatedAt` затронутых заметок при удалении категории;
    - добавления и удаления вложений с одновременным обновлением `revision`/`updatedAt` родительской заметки;
    - экранированного `LIKE`-поиска по заголовкам всех заметок и `plainContent` только обычных заметок;
    - транзакционного переключения статуса защиты и привязанных вложений.
- Реализация `AppDatabase` (`version = 1`, `exportSchema = true`) без `fallbackToDestructiveMigration()`.
- Написание Android instrumented-тестов для проверки схемы v1, индексов, внешних ключей, инвариантов хранения и DAO-операций.

### Не входит

- Реализация `NoteRepository`, `CategoryRepository`, `AttachmentRepository` и Use Cases — SN-18, SN-19, SN-20, SN-21, SN-22.
- Подключение Room к `AppContainer` и экранам Compose — SN-18, SN-24.
- Реализация шифрования/расшифрования заметок и вложений — SN-34–SN-37.
- Реализация файлового хранилища, staging и copy-on-write на диске — SN-41–SN-43.
- Реализация `SessionManager`, PIN и биометрии — SN-30–SN-33.
- Написание migration-тестов для перехода между версиями схемы (добавляются при появлении версии схемы `> 1` согласно `DATA_MODEL.md` и `ROOM_IMPLEMENTATION.md`).

## 4. Требования

- **R-01.** Определить в `data/local` три таблицы Room v1 с явными именами согласно `ROOM_IMPLEMENTATION.md`:
    - `categories` (`CategoryEntity`): `id: UUID` (PK, `TEXT`), `name: String` (`NOT NULL`), `createdAt: Long` (`NOT NULL`).
    - `notes` (`NoteEntity`): `id: UUID` (PK, `TEXT`), `title: String` (`NOT NULL`), `plainContent: String?`, `encryptedContent: ByteArray?` (`BLOB`), `isProtected: Boolean` (`INTEGER 0/1`), `categoryId: UUID?` (FK → `categories.id`, `ON DELETE SET NULL`), `isFavorite: Boolean` (`INTEGER 0/1`, default `false`), `createdAt: Long` (`NOT NULL`), `updatedAt: Long` (`NOT NULL`), `revision: Long` (`NOT NULL`, default `0`).
    - `attachments` (`AttachmentEntity`): `id: UUID` (PK, `TEXT`), `noteId: UUID` (FK → `notes.id`, `ON DELETE CASCADE`), `displayName: String` (`NOT NULL`), `mimeType: String?`, `sizeBytes: Long` (`NOT NULL`), `storageName: String` (`NOT NULL`), `isEncrypted: Boolean` (`INTEGER 0/1`), `createdAt: Long` (`NOT NULL`).

- **R-02.** Настроить индексы и ограничения целостности:
    - в `notes`: индексы по `categoryId`, `updatedAt`, составной индекс `(isFavorite, updatedAt)`;
    - в `attachments`: индекс по `noteId` и уникальный индекс по `storageName` (`unique = true`);
    - единый конвертер `UUID ↔ TEXT` (каноническое строковое представление) для всех таблиц; хранение `UUID` в виде `BLOB` запрещено;
    - отсутствие отдельных колонок для IV или метаданных криптоконтейнера (`SNNB`/`SNCF` хранятся целиком).

- **R-03.** Обеспечить инварианты данных на уровне слоя записи/DAO и валидации перед вставкой/обновлением:
    - взаимоисключаемость содержимого: `isProtected == false` требует `plainContent != null && encryptedContent == null`; `isProtected == true` требует `plainContent == null && encryptedContent != null`;
    - `revision >= 0`, `sizeBytes` в диапазоне `0..50_000_000`, `CategoryEntity.name` не пустое после `trim()`, `NoteEntity.title` не `NULL` (пустая строка допускается).
    - Не добавлять ad hoc DDL-изменения схемы, не отражённые в экспортируемой схеме Room.

- **R-04.** Реализовать запросы чтения и поиска с защитой от утечки конфиденциальных данных:
    - запросы списка заметок используют проекцию метаданных (без `plainContent` и `encryptedContent`) и сортируются строго по `updatedAt DESC, id ASC`;
    - поисковый SQL-запрос ищет по `title` всех заметок и по `plainContent` **только** при `isProtected = 0` с использованием `LIKE :pattern ESCAPE '\'`, без обращения к `encryptedContent` и без FTS-индексации защищённого текста.

- **R-05.** Реализовать атомарные мутации с оптимистическим контролем версий (`revision` CAS) и соблюдением транзакционных границ:
    - не использовать `@Insert(onConflict = OnConflictStrategy.REPLACE)` и общий `@Update` всей `NoteEntity` для обновления существующих заметок;
    - отдельные `UPDATE`-запросы с условием `WHERE id = :id AND revision = :expectedRevision` и инкрементом `revision = revision + 1`, `updatedAt = :updatedAt`:
        - обновление `plainContent` (только при `isProtected = 0`);
        - обновление `encryptedContent` (только при `isProtected = 1`);
        - независимое обновление каждого из открытых полей (`title`, `isFavorite`, `categoryId`) без чтения и изменения `plainContent`/`encryptedContent`;
    - транзакционное удаление категории: сброс `categoryId = NULL` и инкремент `revision`/`updatedAt` у всех заметок данной категории до удаления записи из `categories` в рамках одной транзакции;
    - транзакционные операции вложений: вставка/удаление `AttachmentEntity` вместе с инкрементом `revision` и обновлением `updatedAt` родительской заметки в одной транзакции;
    - транзакционное переключение защиты заметки: атомарное обновление полей заметки (`isProtected`, `plainContent`, `encryptedContent`, `revision`, `updatedAt`) и ссылок вложений (`storageName`, `isEncrypted`, `sizeBytes`) с проверкой `expectedRevision`.

- **R-06.** Настроить `AppDatabase` (`version = 1`, `exportSchema = true`), включить экспорт схемы через конфигурацию KSP/Room в `app/build.gradle.kts`, сохранить экспортированную схему в Git и исключить `fallbackToDestructiveMigration()`.

- **R-07.** Реализовать набор Android instrumented-тестов в `app/src/androidTest`, проверяющих:
    - создание базы версии 1, наличие всех таблиц, индексов и внешних ключей (`ON DELETE SET NULL`, `ON DELETE CASCADE`);
    - соблюдение инвариантов `isProtected` / `plainContent` / `encryptedContent` при записи через DAO;
    - корректность `revision` CAS при конкурентных обновлениях (ровно одно обновление с одинаковой `expectedRevision` возвращает `1`, второе — `0`);
    - неизменность `encryptedContent` байт-в-байт при изменении `title`, `isFavorite`, `categoryId`;
    - обновление `revision` и `updatedAt` затронутых заметок при удалении категории и при добавлении/удалении вложений;
    - фильтрацию поиска по `title` и `plainContent` (защищённый текст не находится, спецсимволы `LIKE` экранируются).

## 5. Технические ограничения и контракты

- Модуль `:crypto` не должен импортировать Room или классы из `:app`; весь слой Room размещается строго в `:app`.
- Использовать API установленной в проекте версии Room `2.6.1` (не переносить конструкции из Room 3).
- `NoteEntity` и `AttachmentEntity` являются внутренним форматом хранения слоя данных (`data/local`) и не должны передаваться в Compose UI напрямую.
- Не логировать `plainContent`, `encryptedContent` или пользовательские поисковые запросы в коде DAO/Database и тестах.
- Не вводить четвёртую таблицу журнала файловых операций (по спецификации используются ровно три таблицы: `notes`, `categories`, `attachments`).
- Изменения в `app/build.gradle.kts` ограничить настройкой экспорта схемы Room и необходимыми тестовыми зависимостями, не выполняя массового обновления библиотек (SN-16).

## 6. Критерии приёмки

- [ ] **AC-01 (R-01, R-02).** Созданы сущности `NoteEntity`, `CategoryEntity`, `AttachmentEntity` и конвертеры `UUID ↔ TEXT` с требуемыми типами колонок, первичными/внешними ключами и индексами.
- [ ] **AC-02 (R-03).** Инварианты взаимоисключения `plainContent`/`encryptedContent` и ограничения значений полей соблюдаются на уровне слоя записи/DAO и подтверждены тестами.
- [ ] **AC-03 (R-04).** Запросы списков и поиска возвращают только открытые метаданные в порядке `updatedAt DESC, id ASC`, не обращаются к `encryptedContent` и корректно обрабатывают экранирование `LIKE`.
- [ ] **AC-04 (R-05).** Реализованы атомарные CAS-обновления тела и отдельных метаданных, а также транзакционные операции для категорий, вложений и переключения статуса защиты.
- [ ] **AC-05 (R-06).** `AppDatabase` имеет `version = 1`, `exportSchema = true`, не использует destructive migration, а JSON-схема `1.json` сгенерирована и добавлена в репозиторий.
- [ ] **AC-06 (R-07).** Проект собирается, и все добавленные Android-тесты схемы v1 и DAO проходят успешно.
- [ ] **AC-07 (R-01, R-05).** Реализация не выходит за границы SN-17 и не содержит преждевременной реализации репозиториев, шифрования или UI.

## 7. Проверка результата

**Автоматические проверки:**

- Сборка `:app` и компиляция KSP-процессора Room с генерацией схемы:
  ```powershell
  .\gradlew.bat :app:assembleDebug :app:compileDebugAndroidTestKotlin