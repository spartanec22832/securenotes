# SN-18 — Repository и CRUD обычных заметок

## 1. Цель
Реализовать доменный слой репозитория обычной заметки (`NoteRepository` для ordinary notes) и сопутствующие Use Cases / мапперы поверх созданного в SN-17 слоя Room DAO в модуле `:app`.

Результат задачи должен обеспечить полноценный CRUD обычных заметок (создание, чтение метаданных и тела, редактирование текста, удаление, а также изменение открытых метаданных — названия, избранного и категории) с сохранением состояния после перезапуска и соблюдением CAS-конкурентности и контрактных требований `APP_CONTRACTS.md`.

## 2. Источники и предпосылки
- **Jira:** [SN-18](https://specvuz-securenotes.atlassian.net/browse/SN-18).
- **Эпик:** SN-7 — Заметки и база данных.
- **Предшествующие задачи:** SN-17 (Схема Room v1 и DAO) — выполнена.
- **Технические документы:**
    - [APP_CONTRACTS.md](../../docs/architecture/APP_CONTRACTS.md) — публичные модели (`NoteSummary`, `CreateNoteInput`, `NoteBodySnapshot`), `AppResult`, `AppFailure` и интерфейс `NoteRepository`.
    - [ROOM_IMPLEMENTATION.md](../../docs/architecture/ROOM_IMPLEMENTATION.md) — особенности работы с Room DAO, CAS-обновления и маппинг.
    - [ARCHITECTURE.md](../../docs/architecture/ARCHITECTURE.md) — границы слоёв (Repository, Use Cases, DAO).
    - [AUTHENTICATION_IMPLEMENTATION.md](../../docs/security/AUTHENTICATION_IMPLEMENTATION.md) — требования к сессиям и проверке доступа.
- **Исходное состояние:** в модуле `:app` успешно реализована схема Room v1 и DAO (`NoteDao`, `CategoryDao`, `AttachmentDao`). Интерфейсы доменного слоя и репозиториев описаны в документации архитектуры, но их фактические реализации в пакетах `data/repository/` и `domain/` требуют реализации.

## 3. Границы задачи

### Входит
- Реализация мапперов между Room Entity (`NoteEntity`, `NoteMetadata`, `OrdinaryNoteBody`) и доменными моделями (`NoteSummary`, `NoteBodySnapshot`).
- Реализация `NoteRepository` (или её части для ordinary notes и метаданных) согласно контракту `APP_CONTRACTS.md`:
    - `observeSummaries()` / `search()`
    - `createOrdinary()`
    - `loadOrdinaryBody()`
    - `saveOrdinaryBody()` (с оптимистическим CAS и проверкой `revision`)
    - `renameNote()`, `setFavorite()`, `setCategory()`
- Обработка ошибок и маппинг DAO-результатов в типизированные `AppResult.Failure` (`NOT_FOUND`, `CONFLICT`, `STORAGE_FAILURE`, `INVALID_INPUT`, `INTERNAL_ERROR`).
- Реализация соответствующих Use Cases для CRUD обычных заметок.
- Написание unit- и integration-тестов для репозитория и Use Cases.

### Не входит
- Работа с защищёнными заметками (`NoteCryptoService`, `ProtectedNoteUseCases`, `open`, `saveProtectedBody`, шифрование тела) — SN-21, SN-22.
- Управление сессиями, PIN и биометрией (`SessionManager`, `AccessGate`) — если в рамках SN-18 требуется базовая интеграция с проверкой сессии, она должна соответствовать требованиям контрактов, но полная аутентификация реализуется в Epic SN-9.
- Вложения (`AttachmentRepository`, `attach`, `deleteAttachment`) — SN-41, SN-42.
- UI, экраны списка и редактор Compose — SN-24, SN-25, SN-26.

## 4. Требования
- **R-01.** Реализовать `NoteRepository` в соответствии с сигнатурами из `APP_CONTRACTS.md`. Все методы загрузки и изменения данных должны возвращать типизированные `AppResult<T>` или `Flow<List<NoteSummary>>`.
- **R-02.** Реализовать создание обычной заметки (`createOrdinary`): генерация нового UUID, установка `isProtected = false`, вставка `plainContent` и `encryptedContent = NULL`, инициализация `revision = 0` и текущего времени в UTC epoch milliseconds.
- **R-03.** Реализовать чтение тела обычной заметки (`loadOrdinaryBody`): отклонять вызов или возвращать ошибку (`NOT_FOUND` или `ACCESS_DENIED`), если заметка является защищённой (`isProtected = true`); для обычной заметки возвращать `NoteBodySnapshot` с `markdown` и актуальной `revision`.
- **R-04.** Реализовать сохранение текста обычной заметки (`saveOrdinaryBody`): проверять ожидаемую ревизию (`expectedRevision`) через CAS в DAO; при конфликте (`0` обновлённых строк) возвращать `AppResult.Failure(AppFailure.CONFLICT)` и не перезаписывать чужие изменения.
- **R-05.** Реализовать методы обновления открытых метаданных (`renameNote`, `setFavorite`, `setCategory`) с использованием изолированных CAS-обновлений DAO, обновляя только выбранное поле, `revision` и `updatedAt`, не затрагивая тело заметки.
- **R-06.** Обеспечить безопасный `toString()` для моделей, содержащих текст (`CreateNoteInput`, `NoteBodySnapshot`), исключающий попадание содержимого в логи (согласно `APP_CONTRACTS.md`).
- **R-07.** Написать модульные и интеграционные тесты, проверяющие успешный CRUD обычных заметок, работу CAS при конфликтах ревизий, корректность сохранения после перезапуска базы данных и отказ `loadOrdinaryBody` для защищённых заметок.

## 5. Технические ограничения и контракты
- Сохранять однонаправленную зависимость модулей (`:app → :crypto`), не добавлять криптографию в репозиторий обычных заметок.
- Не использовать `REPLACE` для существующих записей; применять строго CAS-обновления.
- Ошибки базы данных и SQLite исключения перехватывать и маппить в доменные `AppFailure`.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** Создание обычной заметки сохраняет запись в Room с `isProtected = false`, заполненным `plainContent` и `encryptedContent = NULL`.
- [ ] **AC-02 (R-01, R-03).** `loadOrdinaryBody` успешно возвращает текст обычной заметки и корректно отклоняет запросы для защищённых заметок.
- [ ] **AC-03 (R-01, R-04).** `saveOrdinaryBody` корректно проверяет `revision` через CAS и возвращает `CONFLICT` при устаревшей ревизии.
- [ ] **AC-04 (R-01, R-05).** Методы `renameNote`, `isFavorite` и `setCategory` обновляют только соответствующие метаданные и ревизию, не меняя тело заметки.
- [ ] **AC-05 (R-06).** Чувствительные доменные модели переопределяют `toString()` без раскрытия текста.
- [ ] **AC-06 (R-07).** Добавленные тесты репозитория и CRUD проходят успешно, подтверждая сохранение данных.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон unit- и instrumented-тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  .\gradlew.bat :app:connectedDebugAndroidTest