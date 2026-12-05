# Room и Repository

Модели хранятся в `DATA_MODEL.md`, сигнатуры репозиториев — в `APP_CONTRACTS.md`, транзакции файлов — в `FILE_STORAGE_RECOVERY.md`. Примеры ниже описывают требуемое поведение DAO и Repository.

## 1. Основные правила

- Единственный источник истины о заметках и метаданных — Room в `:app`; `:crypto` никогда не импортирует Room.
- Ровно три таблицы первой версии (`NoteEntity`, `CategoryEntity`, `AttachmentEntity`). Постоянного журнала файловых операций нет.
- UUID хранить как **канонический TEXT**; epoch milliseconds в `Long`/SQLite INTEGER, UTC; булевы значения в SQLite INTEGER `0/1`; body-note ciphertext — `BLOB` **целиком с IV** (SNNB), не отдельная колонка IV.
- Текст обычной заметки — `plainContent` (включая `""`); у защищённой — только `encryptedContent` (SNNB). Недопустимо иметь оба значения либо оба NULL.
- Заголовок, категория, избранное, метаданные вложений открыты; эти поля можно менять у protected-заметки после обычной аутентификации, не вызывая decrypt.
- `updatedAt`, `revision` меняются при любой успешной модификации заметки или её набора вложений. `revision` — монотонный счётчик optimistic concurrency; не путать с `keyVersion` или `formatVersion` шифрования.
- Не использовать destructive migration или `REPLACE` для записи уже существующих заметок: `REPLACE` может вызвать неочевидные эффекты с FK.

## 2. Схема и миграции

Названия таблиц для первой реализации рекомендуется явно указать как `notes`, `categories`, `attachments` в `@Entity(tableName=...)`; последовательно использовать их в SQL и экспортированной схеме Room.

| Таблица | Первичный ключ | Внешние ключи / индексы | Особенности |
|---|---|---|---|
| `notes` | `id TEXT` | `categoryId → categories.id` (`ON DELETE SET NULL`); индексы `categoryId`, `updatedAt`, `(isFavorite, updatedAt)` | `revision >= 0`; `plainContent` и `encryptedContent` взаимоисключающие |
| `categories` | `id TEXT` | — | `name` после `trim()` не пуст; уникальность имён не навязываем |
| `attachments` | `id TEXT` | `noteId → notes.id` (`ON DELETE CASCADE`); индекс `noteId`; `storageName` уникален | Размер **исходного** файла `0..50_000_000` байт |

**Schema gate:** `@Database(entities=[...], version=1, exportSchema=true)`; папка schema exports хранится в Git. Проверить реальные индексы и FK на устройстве или эмуляторе. У `@Entity` нет переносимой универсальной аннотации SQLite `CHECK`: инварианты проверять в едином пути записи, DAO и инструментальных тестах; если внедряется собственное DDL, оно обязано совпадать с экспортом Room и проверкой схемы. Схему нельзя менять ad hoc после первой пользовательской записи без миграции.

## 3. DTO и маппинг

- **DAO Entity** — исключительно формат хранения; `encryptedContent: ByteArray?` не передавать на экран списка.
- `NoteSummary` — `id`, `title`, `isProtected`, `isFavorite`, `categoryId`, `updatedAt`, `revision` (см. `APP_CONTRACTS.md`). Не содержит `plainContent` или `encryptedContent`.
- `NoteBodySnapshot` — plaintext тела *только после проверки доступа*, `noteId`, `markdown`, `revision`. Не кэшировать на диск, не помещать в SavedStateHandle.
- `AttachmentSummary` — открытые метаданные. `storageName` — **не** часть доменного UI DTO; никогда не строить путь из `displayName`.
- Конвертер UUID↔TEXT должен быть одинаковым для всех таблиц; запрещено сериализовать UUID то как BLOB, то как TEXT.

### Пример DAO для атомарного body-only CAS

```kotlin
@Query("""
    UPDATE notes
       SET plainContent = :markdown,
           revision = revision + 1,
           updatedAt = :updatedAt
     WHERE id = :id AND isProtected = 0
       AND revision = :expectedRevision
""")
suspend fun updateOrdinaryBodyCas(
    id: String, markdown: String, expectedRevision: Long, updatedAt: Long
): Int
```

Возвращаемое число строк: `1` — успех; `0` — строка отсутствует, защищена или revision изменился. При `0` сделать **отдельный read** для точного отображения `NOT_FOUND`/`ACCESS_DENIED`/`CONFLICT` (не делать вывод только по `0`). Все связанные изменения через DAO выполняются внутри `db.withTransaction {... }`, если требуется обновление нескольких таблиц. Для защищённого body аналогичный CAS меняет **только** `encryptedContent`, `revision`, `updatedAt` при `isProtected=1`; шифрование вызывается **до** транзакции и только при действующем разрешении на запись.

### Метаданные — отдельные UPDATE

Три метода `renameNote`, `setFavorite`, `setCategory` обновляют только одно выбранное поле плюс `revision/updatedAt` с CAS. Запрещено использовать общий `@Update` со старым `NoteEntity`, который случайно перезапишет уже изменённые body или метаданные. Перед `setCategory(non-null)` проверить существование категории в той же транзакции; FK остаётся последней защитой.

## 4. Поиск

Логика SQL:

```sql
SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
FROM notes
WHERE title LIKE :pattern ESCAPE '\'
   OR (isProtected = 0 AND plainContent LIKE :pattern ESCAPE '\')
ORDER BY updatedAt DESC, id ASC;
```

`:pattern` формировать как `%` + `escapeLike(query)` + `%`, где `escapeLike` в пользовательском запросе экранирует **в этом порядке** обратную косую черту, `%`, `_`; затем передать строго как bind-parameter. Пустая строка может интерпретироваться как получение всех summaries. Нет вызова `NoteCryptoService.decrypt`, нет FTS с protected plaintext. `title` у protected-записи участвует в поиске, body — нет.

## 5. Транзакционные сценарии

| Сценарий | Шаги до Room | Внутри одной Room-транзакции | После транзакции |
|---|---|---|---|
| Создать обычную | Создать UUID | `INSERT notes (plainContent, encryptedContent=NULL)` | Обновление Flow |
| Создать защищённую | Получить id; шифровать UTF-8 через `NoteCryptoService` | `INSERT notes (plainContent=NULL, encryptedContent=SNNB)` | Flow только с метаданными |
| Autosave ordinary | Проверить app session; при `LOCKING` только действительный `BackgroundSavePermit` для одного снимка | `UPDATE... WHERE revision=? AND isProtected=0` | `Saved/Conflict` или безопасная отмена при отзыве permit |
| Autosave protected | Проверить lease; зашифровать body. При `LOCKING` только последний снимок и действительный `BackgroundSavePermit` | Перед commit проверить обычный lease либо строго привязанный permit; `UPDATE... WHERE revision=? AND isProtected=1` | Уничтожить промежуточные доступные буферы по возможности |
| `rename`/`favorite`/`category` | App unlocked | Только одно поле + revision/updatedAt; CAS | Никакого decrypt |
| Удаление категории | App unlocked | Обновить note categoryId=NULL и revision/updatedAt у затронутых; удалить Category | UI наблюдает обновление |
| Attach | Подготовить файл в новом имени | Проверить защиту/lease/состав+revision; вставить Attachment и обновить родительский Note | cleanup orphan при отказе |
| Удалить Attachment | Проверить app или lease | Удалить метаданные; обновить родительский Note | Удалить больше не referenced-файл |
| Toggle protection | Подготовить **все** версии файлов COW и тело | Проверить session permit, note revision, **полный список attachments**; обновить Note и Attachment ссылки | Удалить старые orphan файлы |
| Удалить Note | Для protected — свежий DELETE_NOTE | Удалить Note; FK CASCADE убирает метаданные вложений | Удалить orphan файлы |

Для `Toggle protection` запрещено обращаться к файловой системе внутри Room-транзакции. Файлы новой версии должны быть уже закрыты, проверены и опубликованы под **новыми внутренними** именами до Room commit. При ошибке транзакции удаляем лишь новые unreferenced-файлы. Строгий порядок и reconciliation — [FILE_STORAGE_RECOVERY.md](FILE_STORAGE_RECOVERY.md).

## 6. Конкурентность и revision

- Сериализовать модификации **одной** заметки одним keyed mutex в координаторе; отдельно защитить глобальный reconciliation. Не блокировать Main thread.
- Optimistic CAS остаётся необходимым даже при keyed mutex: он обнаруживает перезапись через другой путь к данным или устаревший UI snapshot.
- Если во время набора текста пользователь пометил заметку избранной, body-autosave получит `CONFLICT`, перечитает **актуальную** revision и пересохранит body **только если** сам body в хранилище не изменён и режим защиты/допуск всё ещё действуют. Иначе предложить разрешить конфликт, не затирать чужой body.
- Поскольку один `revision` учитывает изменения вложений, категория/favorite тоже вызывают CAS-conflict у body; это ожидаемо, а не повод убрать revision.
- Перед Room commit защищённой операции сделать согласованный с SessionManager checkpoint. При `UNLOCKED` проверяется sessionEpoch и lease/permit. После начала `LOCKING` новые операции отклоняются; исключение — одна заранее зафиксированная dirty-body версия с ещё действительным `BackgroundSavePermit` и неистёкшим лимитом ожидания. Разрешение применимо только к body-only CAS выбранной заметки и локальной версии текста. После отзыва permit commit не авторизуется; commit, уже прошедший checkpoint, может завершиться позднее. UI скрывает чувствительные данные сразу. Синхронизация проверки и допуска к commit должна исключать гонку с отзывом разрешения.
- Для UI editor отслеживать последнюю **успешно сохранённую** версию тела и пользовательскую следующую версию; не запускать одновременно два независимых body-save по одной заметке.

## 7. Session-aware Flow

DAO может наблюдать записи постоянно, но доменный Flow не выдаёт свежие данные при `LOCKED`: источники комбинируются с `SessionManager` и перекрываются пустым/закрытым результатом. Любая поздняя эмиссия Room после смены epoch обязана проверять актуальность сессии, не выдавая данные уже заблокированному UI. `ViewModel` немедленно сбрасывает предыдущий state. У Flow списка **никогда** нет поля body protected, даже в `UNLOCKED`. `loadOrdinaryBody()` проверяет актуальный `isProtected` при чтении, а `ProtectedNoteUseCases.open` отдельно валидирует `OPEN` grant.

## 8. Ошибки и тесты

**Вызовы обязаны возвращать предусмотренные в `APP_CONTRACTS.md` `AppResult` ошибки, а не отдавать сырой `SQLiteException` UI.**

Проверочные случаи для SN-17/SN-18/SN-19/SN-20/SN-21/SN-22/SN-23:

1. `INSERT` protected без `plainContent`; plaintext не находится в текущей DB версии; у старой plain→protected заметки допустим остаточный исторический plaintext вне актуальной row.
2. Два сохранения с одинаковым `revision`: ровно одно успешно.
3. Изменение `title`, `favorite`, `category` protected не вызывает `decrypt`; исходный SNNB **байт-в-байт** сохраняется.
4. Add/delete вложения меняет revision и updatedAt родительской заметки в одной транзакции.
5. Удаление Category для нескольких Note меняет все затронутые ревизии в одной транзакции.
6. Поиск по заголовку protected находит запись, по единственному совпадению в protected body — не находит.
7. Стейджинг и prepared files во время ошибки commit не появляются в UI; reconciliation не удаляет файлы на которые ссылается Room.
8. Reauth отменена: protected body не читается. После loss ключа ordinary-note операции продолжают работать.
9. Экспорт Room schema v1 и тест FKs/индексов на Android; migration tests добавить **при появлении версии >1**, без destructive migration.
10. Фон при dirty-body до завершения 700-мс debounce: экран скрыт немедленно, финальный flush запускается сразу; по действительному permit проходит один body-only CAS, последующее обращение со старым lease отклоняется.
11. Таймаут фонового flush до checkpoint, ошибка Keystore или `CONFLICT`: нет позднего неавторизованного commit или перезаписи чужого текста; пользователь снова проходит аутентификацию.
12. Сохранение с уже пройденным checkpoint может закончить Room commit после блокировки, но `Flow` и UI не открывают данные; внезапный process kill может потерять последние изменения.

## 9. Проверки реализации

- SN-17: фактические Entity/DAO/индексы/constraints и экспорт schema; Android database tests.
- SN-18/SN-19/SN-20: DAO+Repository+UseCases подключены к UI без прямых DAO-вызовов из ViewModel.
- SN-21/SN-22: операции encrypted body, переключение защиты и COW проходят интеграционные тесты на двух вложениях и ошибке второго файла.
- SN-23: search regression tests без decrypt.
- Для изменений прав доступа и криптографических контрактов обязательна проверка соответствующих интеграционных тестов; реализация соответствует публичным интерфейсам.

## 10. Источники и оговорки

Ориентиры реализации: [Room DAO](https://developer.android.com/training/data-storage/room/accessing-data), [Room `withTransaction`](https://developer.android.com/reference/androidx/room/RoomDatabaseKt). При установленном в проекте Room 2.6.1 использовать API **этой версии**, не копировать автоматически примеры Room 3. Зафиксировать версии зависимостей непосредственно в Gradle при реализации.
