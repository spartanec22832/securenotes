# Схема локальных данных — Room v1

## 1. Сущности

### CategoryEntity

| Поле | Тип | Ограничения |
|---|---|---|
| `id` | TEXT | PK, UUID |
| `name` | TEXT | NOT NULL, не пустое после trim |
| `createdAt` | INTEGER | NOT NULL |

### NoteEntity

| Поле | Тип | Ограничения |
|---|---|---|
| `id` | TEXT | PK, UUID |
| `title` | TEXT | NOT NULL, хранится открыто |
| `plainContent` | TEXT NULL | для обычной заметки, включая пустую строку |
| `encryptedContent` | BLOB NULL | полный сериализованный `SNNB` envelope из `ENCRYPTED_FORMAT.md` |
| `isProtected` | INTEGER | NOT NULL, boolean |
| `categoryId` | TEXT NULL | FK → Category.id; удаление категории → SET NULL |
| `isFavorite` | INTEGER | NOT NULL, default false |
| `createdAt` | INTEGER | NOT NULL |
| `updatedAt` | INTEGER | NOT NULL |
| `revision` | INTEGER | NOT NULL, default 0, оптимистическое сравнение при записи |

**Инварианты:**

```text
isProtected=false  => plainContent != NULL AND encryptedContent == NULL
isProtected=true   => plainContent == NULL AND encryptedContent != NULL
```

Нельзя сохранять открытый текст защищённой заметки в дополнительных колонках, индексе, SharedPreferences, SavedStateHandle или логах. Заголовок остаётся открытым; его изменение не требует перешифрования тела.

**IV хранится внутри BLOB `encryptedContent`**, поскольку это полное представление `SNNB` envelope: `magic | version | keyVersion | iv | ciphertextAndTag`. Отдельная колонка `iv` не требуется; ключ AES остаётся в Android Keystore, а не в Room. После конвертации ранее обычной заметки история plaintext могла остаться в SQLite/WAL; физическое стирание старых копий не гарантируется.

### AttachmentEntity

| Поле | Тип | Ограничения |
|---|---|---|
| `id` | TEXT | PK, UUID |
| `noteId` | TEXT | FK → Note.id, ON DELETE CASCADE для метаданных |
| `displayName` | TEXT | Открытое имя исходного файла (не доверять при построении пути) |
| `mimeType` | TEXT NULL | MIME из системного picker (проверять как недоверенные данные) |
| `sizeBytes` | INTEGER | Исходный размер 0..50 000 000 |
| `storageName` | TEXT | Случайное внутреннее имя, только под контролем приложения |
| `isEncrypted` | INTEGER | NOT NULL |
| `createdAt` | INTEGER | NOT NULL |

Для файловых контейнеров IV, keyVersion и версия формата хранятся **в самом файле**, без дублирующих колонок. `isEncrypted` должен совпадать с `Note.isProtected` после успешного завершения операции переключения защиты. Имена файлов и метаданные остаются в БД открытыми.

## 2. Индексы и сортировка

- `Note(categoryId)`; `Note(updatedAt DESC)`; `Note(isFavorite,updatedAt DESC)`.
- `Attachment(noteId)` и уникальность `storageName`.
- Список заметок сортируется по `updatedAt DESC, id ASC` для устойчивого порядка.
- Поиск по открытым заголовкам и `plainContent` с экранированным LIKE или FTS **только для открытых** данных; защищённый текст в FTS не индексируется.

## 3. Операции и транзакционные границы

- **Создать обычную заметку:** вставить `plainContent`, `encryptedContent=NULL`.
- **Создать защищённую заметку:** сначала успешно зашифровать текст, затем вставить единый Room row с `encryptedContent`.
- **Изменить protected-статус:** Создать все новые файлы по copy-on-write, проверить и перенести под новыми именами, затем одной Room-транзакцией переключить содержимое/`isProtected`/`revision` и все ссылки Attachment; после commit удалить старые версии. **Без дополнительной таблицы журнала.** При сбое старые referenced-файлы остаются целы; cleanup сравнивает постоянные файлы с актуальными ссылками Room, см. [FILE_STORAGE_RECOVERY.md](FILE_STORAGE_RECOVERY.md).
- **Удалить заметку:** сначала удалить метаданные Room (FK CASCADE), затем очистить физические файлы; после сбоя выполнить reconciliation orphan-файлов, без скрытого удаления метаданных или ciphertext. Для protected обязательно новый reauth token.
- **Изменить открытые метаданные:** `renameNote`, `setFavorite`, `setCategory` обновляют только одно выбранное поле, `revision` и `updatedAt`, **не** читают и не перезаписывают `plainContent/encryptedContent`. Это разрешено после обычного входа и для protected-заметки без reauth.
- **Добавить/удалить вложение:** в **одной** Room-транзакции сохранить/удалить `AttachmentEntity` и увеличить `Note.revision`, обновить `Note.updatedAt`; для protected обязательно проверить действующий lease соответствующего noteId. При конфликте CAS/Race ничего не коммитить.
- **Удалить категорию:** до удаления категории в той же Room-транзакции сбросить categoryId у всех связанных заметок, увеличить их `revision/updatedAt` (включая protected), затем удалить категорию. FK `ON DELETE SET NULL` остаётся страховкой, но сам по себе **не** повышает revision.
- **Сохранение:** сериализовать изменения по `noteId` и проверять ожидаемую `revision` в той же Room-транзакции; body-only save не изменяет title/category/favorite, а metadata-only операции не перезаписывают тело. Устаревший autosave возвращает конфликт, не затирая новую версию. Повтор разрешён только после корректной сверки текущего пользовательского body и статуса защиты.

## 4. Правила поиска

- Поиск по `title`: **все** заметки (`isProtected=true/false`), заголовок хранится открыто.
- Поиск по `plainContent`: **только обычные** заметки (`isProtected=false`).
- Поиск **не вызывает** `NoteCryptoService.decrypt`, не требует повторной аутентификации и не строит plaintext-индекс защищённых заметок.
- Содержимое защищённых заметок не проверяется на совпадение, даже когда пользователь вошёл в приложение и ранее открывал эту заметку.
- Экран списка и результаты поиска отображают только открытые метаданные защищённых заметок, без фрагментов тела.

## 5. Отдельное состояние инициализации vault

`NoteEntity` и связанные таблицы сами по себе не доказывают, что система установлена впервые: отсутствие заметок может наблюдаться и у существующего vault. `:app` хранит устойчивый маркер завершённой первичной настройки и сверяет его с фактическим состоянием ключа и локальных данных. При маркере существующего vault и отсутствии ключа — безопасный отказ (`KEY_MISSING`), без нового ключа. Протокол установки и восстановления описан в [VAULT_LIFECYCLE.md](../security/VAULT_LIFECYCLE.md); PIN-verifier независим от AES-ключа заметок.

## 6. Границы API бизнес-логики

Точные сигнатуры `NoteSummary`, `NoteBodySnapshot`, `ProtectedNoteUseCases`, `AccessGate`, `ProtectedActionToken`, `ProtectedEditLease`, `CategoryRepository`, `AttachmentRepository` и внутреннего `FileTransitionCoordinator` заданы в [APP_CONTRACTS.md](APP_CONTRACTS.md). `observeSummaries()` **не** возвращает/расшифровывает protected-тела; `loadOrdinaryBody(noteId)` обязан отказать для защищённой заметки.

## 7. Миграции

Начальная схема `version=1`. Не использовать destructive migration в production: риск потери зашифрованных данных и вложений. Любое изменение колонок, индексов, форматов предусматривает Room Migration и тест пути обновления.

## 8. Проверки уровня базы и API

- **Обязательно** обеспечить инвариант `isProtected=0 => plainContent IS NOT NULL AND encryptedContent IS NULL` и `isProtected=1 => plainContent IS NULL AND encryptedContent IS NOT NULL`; SQLite `CHECK` при поддерживаемом управлении схемой либо строго эквивалентная проверка в DAO/Repository с интеграционными тестами, включая прямые DAO write paths. `isProtected` допустим только 0/1, `revision` неотрицательная. **Room `@Entity` сам по себе не даёт универсальной аннотации CHECK**: не добавлять ad hoc изменение схемы, не поддерживаемое экспортируемой Room schema; подтвердить реализацию и schema test в SN-17.
- `title` не может быть `NULL`, пустая строка разрешена как черновик; `Category.name` нормализуется `trim`, пустое название запрещено. Уникальность имён категорий в MVP не навязывается без отдельного UX-решения.
- Поиск `LIKE` обязан экранировать `%`, `_` и сам escape-символ, чтобы пользовательский ввод трактовался буквально.
- Счётчик `revision` монотонен в рамках одной заметки и обновляется при каждом commit; ошибки устаревшего autosave возвращают конфликт, а не теряются молча.
- При изменениях attachment/metadata или удалении категории изменение `updatedAt`/`revision` у каждой затронутой заметки является частью того же commit; сортировка `updatedAt DESC, id ASC` сохраняется корректной. `revision` проверяет CAS, а не криптографическую целостность.
- Индексы и наличие/корректность FKs проверяются реальной миграцией и Android Room-тестами.
