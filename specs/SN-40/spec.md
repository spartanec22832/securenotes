# SN-40 — System file picker, входные ограничения 50 МБ

## 1. Цель
Реализовать в модуле `:app` безопасный механизм работы с входящими потоками файлов из системного file picker (`content://` URI) для вложений заметок с проверкой лимита размера `50_000_000` байт по фактически прочитанным байтам, без запроса широких разрешений хранилища (`READ_EXTERNAL_STORAGE` / `WRITE_EXTERNAL_STORAGE` / `MANAGE_EXTERNAL_STORAGE`) и без доверия непроверенным метаданным (`displayName`, `mimeType`).

## 2. Источники и предпосылки
- **Jira:** `SN-40` (*System file picker, входные ограничения 50 МБ*).
- **Эпик:** `SN-11` — Вложения заметок.
- **Предшествующие задачи:** `SN-14` (*AppContainer и каркас навигации*) — выполнена. Завершение `SN-40` разблокирует `SN-41` (*Приватное файловое хранилище и метаданные*).
- **Технические документы:**
    - `docs/architecture/APP_CONTRACTS.md` (разделы 1, 3, 5) — модель `AttachmentSummary`, лимит исходного файла `50_000_000` байт, работа с потоком от системного picker через `ContentResolver` и недоверие `displayName`/`mimeType`.
    - `docs/architecture/FILE_STORAGE_RECOVERY.md` (разделы 2, 3, 7) — ограничение `50_000_000` байт по фактически прочитанному объёму, работа через `ContentResolver` и потоковое чтение.
    - `docs/architecture/DATA_MODEL.md` (разделы 1, 8) — ограничения вложений (`sizeBytes` в диапазоне `0..50_000_000`, недоверенные `displayName` и `mimeType`).
    - `docs/crypto/CRYPTO_API.md` (разделы 3, 6, 11) — подсчёт реально прочитанных байт из `InputStream` без опоры на `available()` / `length` и закрытие `InputStream` вызывающей стороной.
- **Исходное состояние:** в `:app` настроен `AppContainer` и слой `data/local` (`LocalStorageValidation.kt` с `MAX_ATTACHMENT_SIZE_BYTES = 50_000_000L`), но компоненты выбора/чтения файлов через `ContentResolver` и нормализации метаданных вложений ещё не реализованы.

## 3. Границы задачи

### Входит
- Реализация безопасного загрузчика/ридера входящих файлов из `Uri` через `ContentResolver` в пакете `:app` (например, `com.sfedu.securenotes.core.files` или `com.sfedu.securenotes.data.attachment`):
    - открытие потока по `Uri` через `ContentResolver.openInputStream(uri)` без запроса широких разрешений на чтение/запись хранилища;
    - подсчёт **фактически прочитанных** байт при чтении потока в буфер/приёмник (не полагаясь на `available()` или метаданные размера URI), с отклонением потока (`FILE_TOO_LARGE` / `INVALID_INPUT`) при превышении `50_000_000` байт;
    - корректная нормализация/санитизация недоверенных `displayName` и `mimeType` (очистка управляющих символов/разделителей путей, ограничение длины, безопасный fallback при пустом/невалидном значении).
- Подключение компонента в `AppContainer` без нарушения границ модулей (`:app → :crypto`).
- Написание модульных (JVM) и Android instrumented-тестов для проверки подсчёта байт (включая границы `0`, `50_000_000` и `50_000_001` байт), санитизации метаданных и ошибок чтения `Uri`.

### Не входит
- Постоянное файловое хранилище (`files/attachments/`), staging (`files/staging/`), запись `AttachmentEntity` в Room и `AttachmentRepository` — `SN-41`.
- Потоковое шифрование вложений `SNCF` (`AttachmentCryptoService`) — `SN-37` и `SN-42`.
- UI-компоненты системного picker (`ActivityResultContracts.OpenDocument` / `GetContent`) в Jetpack Compose и экран вложений — `SN-29`.

## 4. Требования
- **R-01.** Приложение не запрашивает и не требует широких разрешений хранилища (`READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`) для работы с выбранными через системный picker `content://` URI.
- **R-02.** Размер файла проверяется по **фактически прочитанному** количеству байт из `InputStream`: потоки размером `<= 50_000_000` байт допускаются, а потоки размером `>= 50_000_001` байт отклоняются с типизированной ошибкой (`AppFailure.FILE_TOO_LARGE`) даже при неизвестной или заниженной длине потока/URI.
- **R-03.** Передаваемый `InputStream` всегда закрывается после завершения или прерывания чтения, а `displayName` и `mimeType` обрабатываются как недоверенные входные данные (не используются для построения путей на диске и очищаются от опасных символов/разделителей).
- **R-04.** Ошибки недоступного/некорректного `Uri`, сбои `ContentResolver` и `IOException` маппятся в типизированные `AppFailure` (`INVALID_INPUT`, `FILE_TOO_LARGE`, `STORAGE_FAILURE`, `INTERNAL_ERROR`) без утечки чувствительных данных в логи.
- **R-05.** Покрыть логику подсчёта байт, санитизации метаданных и работы с `ContentResolver` JVM unit- и Android instrumented-тестами.

## 5. Технические ограничения и контракты
- Сохранять однонаправленную зависимость `:app → :crypto`; не изменять `AndroidManifest.xml` для добавления широких storage permissions.
- Использовать существующую константу `50_000_000L` (`MAX_ATTACHMENT_SIZE_BYTES`) без расхождений между слоями.
- Не логировать содержимое файлов и пользовательские пути.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-03).** Работа с `Uri` через `ContentResolver` не требует широких storage permissions, корректно закрывает `InputStream` и не доверяет `displayName` / `mimeType`.
- [ ] **AC-02 (R-02, R-04).** Файлы до `50_000_000` байт проходят проверку, а `50_000_001` байт и более отклоняются с `AppFailure.FILE_TOO_LARGE` по фактически прочитанным байтам; ошибки маппятся в `AppFailure`.
- [ ] **AC-03 (R-05).** Unit- и instrumented-тесты проходят успешно, `git diff --check` без замечаний.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  .\gradlew.bat :app:compileDebugAndroidTestKotlin
  .\gradlew.bat :app:connectedDebugAndroidTest
  ```