# Контракты бизнес-слоя и интеграции `:app`

Интерфейсы ниже определяют взаимодействие слоёв `:app`. Внутренние вспомогательные классы не входят в публичный контракт. При изменении сигнатур необходимо одновременно обновлять вызывающий код и тесты.

## 1. Публичные UI/domain-модели

```kotlin
package com.sfedu.securenotes.domain.model

import java.util.UUID

data class NoteSummary(
    val id: UUID,
    val title: String,
    val isProtected: Boolean,
    val isFavorite: Boolean,
    val categoryId: UUID?,
    val updatedAt: Long,
    val revision: Long
)

data class CreateNoteInput(
    val title: String,
    val markdown: String,
    val categoryId: UUID? = null,
    val isFavorite: Boolean = false
) {
    override fun toString(): String = "CreateNoteInput(<redacted>)"
}

data class NoteBodySnapshot(
    val noteId: UUID,
    val markdown: String,
    val revision: Long
) {
    override fun toString(): String = "NoteBodySnapshot(noteId=$noteId, markdown=<redacted>, revision=$revision)"
}

data class CategorySummary(val id: UUID, val name: String)

data class AttachmentSummary(
    val id: UUID,
    val noteId: UUID,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val createdAt: Long
)

enum class SaveStatus { DIRTY, SAVING, SAVED, ERROR }
```

Тело защищённой заметки существует в `NoteBodySnapshot` **только** после подтверждённого `OPEN`. Никакие `observeSummaries`, `search` и `observeAttachments` не читают и не расшифровывают защищённое тело; они возвращают **открытые** метаданные. `markdown` не помещается в `SavedStateHandle`, кеш на диске, логи и системные intents. Классы, содержащие пользовательский текст, переопределяют `toString()` без раскрытия содержимого. Не выводить их `markdown`/`copy()`/`componentN()` и вложенные значения в логи или crash-отчёты даже в debug-сборке; безопасный `toString()` — дополнительная защита, а не разрешение на логирование. Все даты — `Long`, UTC epoch milliseconds; `UUID` в Room хранится каноническим TEXT.

## 2. Состояние доступа: разные результаты и разные привилегии

```kotlin
package com.sfedu.securenotes.domain.auth

import java.util.UUID

interface AccessGate {
    suspend fun requireAppUnlocked(): AppAccessResult
    suspend fun reauthenticateForProtected(
        noteId: UUID,
        action: ProtectedAction
    ): ProtectedAccessResult
}

enum class ProtectedAction { OPEN, DELETE_NOTE, DISABLE_PROTECTION }

sealed interface AppAccessResult {
    data object Unlocked : AppAccessResult
    data object Locked : AppAccessResult
}

sealed interface ProtectedAccessResult {
    data class Granted(val token: ProtectedActionToken) : ProtectedAccessResult
    data object Denied : ProtectedAccessResult
    data object Cancelled : ProtectedAccessResult
}

/** Opaque handle, созданный только SessionManager; НЕ Kotlin data class. */
class ProtectedActionToken internal constructor(internal val handleId: UUID)

/** Opaque handle открытого защищённого редактора; НЕ Kotlin data class. */
class ProtectedEditLease internal constructor(internal val handleId: UUID)
```

`AppAccessResult` **не содержит** note/action token. `ProtectedActionToken` — одноразовая capability после **фактической** проверки PIN/биометрии; SessionManager ведёт внутренний реестр `{handleId, sessionEpoch, noteId, action, expiry, consumed}`. В UI нельзя создавать или подменять разрешения; перед критической операцией Use Case атомарно проверяет и погашает одноразовый токен по реестру. Время его жизни — не больше **30 секунд** до потребления; это техническая константа, а не время действия прав открытого редактора. PIN-lockout на 30 секунд — **другой** независимый таймер.

После успешного `OPEN` Use Case выдаёт `ProtectedEditLease` с реестром `{handleId, sessionEpoch, noteId, activeEditorId, revoked}`. Lease разрешает `saveProtectedBody`, `attach` и `deleteAttachment` только в рамках текущего редактора и активной сессии. Он отзывается при выходе, переходе к другой заметке, блокировке или ошибке авторизации; не разрешает `DELETE_NOTE`/`DISABLE_PROTECTION`. При уходе в фон lease перестаёт разрешать новые операции немедленно; отдельное внутреннее разрешение на **одно финальное сохранение** уже накопленного текста описано в разделе 7. Проверка lease выполняется **внутренним SessionManager**, а не сравнением присланного из UI boolean/UUID. При завершении блокировки инвалидируется `sessionEpoch`, старые handles не используются повторно. При потере процесса реестры handles исчезают, поэтому они не сериализуются в SavedState/Room/Preferences. Методы reauthenticate и issue lease вызываются только в сценариях доступа; `:crypto` никогда не видит этих объектов.

> Примечание по синтаксису: `internal constructor` исключает внешнее конструирование **из другого Kotlin-модуля**. Внутри общего `:app`-модуля защиту от подделки даёт **проверяемый реестр выдачи и потребления**, а не видимость конструктора сама по себе.

## 3. Типизированные результаты домена

```kotlin
package com.sfedu.securenotes.domain.model

sealed interface AppResult<out T> {
    data class Success<T>(val value: T) : AppResult<T>
    data class Failure(val reason: AppFailure) : AppResult<Nothing>
}

enum class AppFailure {
    NOT_FOUND, ACCESS_DENIED, CONFLICT, INVALID_INPUT,
    CATEGORY_NOT_FOUND, KEY_MISSING, KEY_UNAVAILABLE,
    INTEGRITY_FAILURE, STORAGE_FAILURE, FILE_TOO_LARGE,
    CANCELLED, INTERNAL_ERROR
}
```

Маппинг `CryptoError` → `AppFailure` выполняется внутри `:app` (не в UI). Не показывать секреты в `Throwable.message`. Если CAS не выполнен, вернуть `CONFLICT` и **не** переписывать body/метаданные молча. При отсутствии AES-ключа ordinary-note операции продолжают работать после входа.

## 4. Репозитории и пользовательские сценарии

```kotlin
package com.sfedu.securenotes.domain.repository

import java.util.UUID
import kotlinx.coroutines.flow.Flow
import com.sfedu.securenotes.domain.model.*
import com.sfedu.securenotes.domain.auth.*

interface NoteRepository {
    fun observeSummaries(): Flow<List<NoteSummary>>
    fun search(query: String): Flow<List<NoteSummary>>
    suspend fun createOrdinary(input: CreateNoteInput): AppResult<UUID>
    suspend fun loadOrdinaryBody(noteId: UUID): AppResult<NoteBodySnapshot>
    suspend fun saveOrdinaryBody(
        noteId: UUID, markdown: String, expectedRevision: Long
    ): AppResult<Long>

    /** Открытые поля: разрешены после обычного входа, даже у protected. */
    suspend fun renameNote(
        noteId: UUID, title: String, expectedRevision: Long
    ): AppResult<Long>
    suspend fun setFavorite(
        noteId: UUID, isFavorite: Boolean, expectedRevision: Long
    ): AppResult<Long>
    suspend fun setCategory(
        noteId: UUID, categoryId: UUID?, expectedRevision: Long
    ): AppResult<Long>
}

interface CategoryRepository {
    fun observeCategories(): Flow<List<CategorySummary>>
    suspend fun create(name: String): AppResult<UUID>
    suspend fun rename(id: UUID, name: String): AppResult<Unit>
    suspend fun delete(id: UUID): AppResult<Unit>
}
```

Требуется активная сессия для каждого публичного метода, раскрывающего/изменяющего пользовательские данные; при `LOCKING` допускается только отдельный внутренний `BackgroundBodySaver` (раздел 7). **Нормативное правило:** реализации всех репозиториев повторно проверяют `SessionManager` перед выдачей данных или commit, даже если вызывающий Use Case уже проверил `AccessGate`. `ViewModel` получает данные через Use Cases, а не вызывает DAO/Repository напрямую; одного только UI-gate недостаточно. Для `Flow` обновления после lock не раскрываются, подписчики получают очищенное/закрытое состояние; ViewModel немедленно очищает старый UI state. **Недопустим** обход этой проверки через прямое обращение к DAO из UI. `loadOrdinaryBody()` отклоняет protected note. `saveOrdinaryBody()` изменяет **только** `plainContent`, `revision` и `updatedAt` (не title/favorite/category). Методы открытых метаданных меняют **только** соответствующее поле и `revision`/`updatedAt`, не расшифровывая protected content. `setCategory(...,null)` удаляет привязку; при `categoryId != null` проверяется существование категории. `CategoryRepository.delete` устанавливает `Note.categoryId = NULL` через FK `ON DELETE SET NULL`; для затронутых заметок также обновляются `revision/updatedAt` в транзакции (см. [DATA_MODEL.md](DATA_MODEL.md)).

```kotlin
package com.sfedu.securenotes.domain.usecase

import java.util.UUID
import com.sfedu.securenotes.domain.auth.*
import com.sfedu.securenotes.domain.model.*

// Результат подтверждённого открытия protected note; только память.
data class ProtectedOpened(val snapshot: NoteBodySnapshot, val lease: ProtectedEditLease) {
    override fun toString(): String = "ProtectedOpened(<redacted>)"
}

interface ProtectedNoteUseCases {
    /** Требует свежий одноразовый токен OPEN; потребляет его. */
    suspend fun open(id: UUID, grant: ProtectedActionToken): AppResult<ProtectedOpened>
    /** Пользователь должен быть уже вошедшим в приложение. */
    suspend fun createProtected(input: CreateNoteInput): AppResult<UUID>
    suspend fun saveProtectedBody(
        id: UUID, markdown: String,
        lease: ProtectedEditLease, expectedRevision: Long
    ): AppResult<Long>
    /** enable=true: достаточно app unlocked; enable=false: свежий DISABLE_PROTECTION */
    suspend fun setProtection(
        id: UUID, enable: Boolean, grant: ProtectedActionToken? = null
    ): AppResult<Unit>
    /** protected: свежий DELETE_NOTE; ordinary: app unlocked */
    suspend fun deleteNote(
        id: UUID, grant: ProtectedActionToken? = null
    ): AppResult<Unit>
}
```

`saveProtectedBody` изменяет только encrypted body и поля времени/версии. Создание защищённой заметки шифрует тело до Room insert, а id генерируется до вызова `:crypto`. Токены для `DELETE_NOTE` и `DISABLE_PROTECTION` невозможно заменить edit lease. Превращение в protected без повторной аутентификации допускается после обычного входа, но смена защиты требует удержания mutex конкретной заметки.

## 5. Вложения: открытые метаданные и ограниченные мутации

```kotlin
package com.sfedu.securenotes.domain.repository

import android.net.Uri
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import com.sfedu.securenotes.domain.auth.ProtectedEditLease
import com.sfedu.securenotes.domain.model.*

interface AttachmentRepository {
    fun observeAttachments(noteId: UUID): Flow<List<AttachmentSummary>>
    suspend fun attach(
        noteId: UUID,
        inputUri: Uri,
        displayName: String,
        mimeType: String?,
        lease: ProtectedEditLease? = null
    ): AppResult<UUID>
    suspend fun deleteAttachment(
        attachmentId: UUID,
        lease: ProtectedEditLease? = null
    ): AppResult<Unit>
}
```

Выполнить проверку из Room: `noteId`, существование заметки и её **актуальное** `isProtected`. Если защищена: `lease != null`, принадлежит `noteId`, редактор открыт, sessionEpoch совпадает. Проверка повторяется **перед транзакцией Room**, после всех долгих операций с файлами. Если обычная: lease не требуется, но приложение должно быть разблокировано. `attach` принимает только поток от системного picker через `ContentResolver`; `displayName` и `mimeType` считаются недоверенными, физические пути формируются по внутреннему случайному имени. `observeAttachments` возвращает открытые метаданные и не открывает физический файл. Лимит исходного файла: `50_000_000` байт.

Успешные `attach/deleteAttachment` изменяют также `Note.revision` и `Note.updatedAt` в **той же Room-транзакции**, что и запись/удаление `AttachmentEntity`. Ошибка по crypto/файлу/CAS не оставляет частично доступных метаданных и не вызывает изменение родительского Note. `AppResult.Failure(ACCESS_DENIED)` для неверного lease — обязательная ветка, в том числе при `null` для защищённой записи.

## 6. Внутренний протокол copy-on-write (`:app`, не UI)

```kotlin
package com.sfedu.securenotes.core.files

import java.util.UUID
import com.sfedu.securenotes.domain.model.AppResult

/** Владелец новых файлов до Room commit. Только внутренний код :app. */
internal class StagedFileSet internal constructor(
    internal val operationId: UUID,
    internal val noteId: UUID,
    internal val expectedRevision: Long,
    internal val files: List<StagedFileEntry>
)

internal data class StagedFileEntry(
    val attachmentId: UUID,
    val oldStorageName: String,
    val newStorageName: String,
    val plaintextSizeBytes: Long,
    val newIsEncrypted: Boolean
)

internal interface FileTransitionCoordinator {
    suspend fun stageChangeProtection(
        noteId: UUID,
        targetProtected: Boolean,
        expectedRevision: Long
    ): AppResult<StagedFileSet>

    /** Публикует готовые файлы по новым именам; старые не изменяет. */
    suspend fun promoteNewFiles(staged: StagedFileSet): AppResult<Unit>

    /** Убирает новые файлы, если Room commit ещё не произошёл. */
    suspend fun abortBeforeCommit(staged: StagedFileSet)

    /** Убирает прежние файлы после успешной Room transaction. */
    suspend fun cleanupAfterCommit(staged: StagedFileSet)
}
```

`StagedFileSet` — не сериализуемая во внешние компоненты capability объекта операции. `FileTransitionCoordinator` **не может** сам переключить Room: это делает `ProtectedNoteUseCases.setProtection` через Repository/DAO, проверив внутри транзакции `expectedRevision`, состав списка Attachment и текущий допуск сессии. Связь между подготовленными файлами и будущими путями фиксирует `StagedFileEntry`. Операции stage/promote/commit/cleanup сериализуются по `noteId` одним coordinator/usecase lock. До Room commit объект и новые файлы принадлежат операции; при ошибке `abortBeforeCommit` удаляет staging/promoted-orphans, но не удаляет файлы, на которые ещё ссылается Room. После commit старые файлы становятся orphan; `cleanupAfterCommit` удаляет их безопасно, после повторной сверки с Room. При process death срабатывает безопасная сверка при следующем запуске. Реальные файловые `Path` остаются строго внутри реализации `:app`.

## 7. Конкурентность, сессия и автосохранение

Фоновое сохранение не вызывает публичный `saveProtectedBody()` с уже недействующим editor lease. Оно использует отдельный **внутренний** вход `BackgroundBodySaver`, который повторно применяет ту же криптографию, сериализацию по `noteId` и body-only CAS, но проверяет исключительно выданный SessionManager `BackgroundSavePermit`. Публичные методы Repository/Use Cases продолжают требовать обычного `UNLOCKED` и не принимают этот permit.

```kotlin
package com.sfedu.securenotes.core.session

import java.util.UUID
import com.sfedu.securenotes.domain.model.AppResult

internal class PendingBodySave(
    val noteId: UUID,
    val editorId: UUID,
    val sessionEpoch: Long,
    val expectedRevision: Long,
    val editorVersion: Long,
    val markdown: String,
    val isProtected: Boolean
) {
    override fun toString(): String = "PendingBodySave(<redacted>)"
}

/** Выдаёт только SessionManager для одного PendingBodySave. */
internal class BackgroundSavePermit internal constructor(internal val handleId: UUID)

internal interface BackgroundBodySaver {
    suspend fun flushLastPendingBody(
        snapshot: PendingBodySave,
        permit: BackgroundSavePermit
    ): AppResult<Long>
}
```

Допуск определяется не переданными полями `PendingBodySave`, а внутренним реестром SessionManager: `handleId`, точный снимок, срок действия, исходный `sessionEpoch` и единственность использования. После проверки допуск потребляется, а stale/подменённый снимок не получает права на commit.

- Все модификации одной заметки сериализованы. Сценарий body-autosave записывает **только** body, не перезаписывает метаданные; `expectedRevision` проверяется в Room. После `CONFLICT` редактор перечитывает текущую revision и повторяет body-only сохранение, только если режим защиты, noteId, авторизация и актуальная пользовательская версия тела остались согласованы. Нельзя автоматически заменять чужие изменения тела.
- При реальном уходе в фон `SessionManager` немедленно переводит доступ в `LOCKING`: UI скрывает содержимое и прекращает выдачу данных, а новые действия и новые записи (в том числе вложения и `DISABLE_PROTECTION`) запрещаются. На main thread не ожидают сохранение, crypto или файловый I/O. Одноразовые action tokens становятся недействительны сразу.
- Если на момент начала `LOCKING` у открытого редактора есть несохранённая версия текста, координатор фиксирует её **последний** снимок в памяти (`noteId`, `editorId`, `sessionEpoch`, `expectedRevision`, локальная версия текста) и сразу запускает финальный body-only save **без ожидания debounce 700 мс**. `SessionManager` может выдать только этому снимку непередаваемое внутреннее разрешение `BackgroundSavePermit`. Оно не является `ProtectedEditLease`, не выдаётся UI и не допускает чтение, новые изменения, вложения, удаление либо снятие защиты. Одновременно может существовать только одна такая операция для текущего редактора; ранее начатые сохранения сериализованы с ней, чтобы новейший текст не был перезаписан старым.
- Ожидание финального сохранения ограничено таймаутом `BACKGROUND_FLUSH_TIMEOUT_MS = 1_500` от начала `LOCKING`. Сохранение выполняется асинхронно на IO; после успеха, ошибки или истечения лимита permit отзывается, `sessionEpoch` инвалидируется, состояние становится `LOCKED`, а временный plaintext в состоянии редактора и координатора освобождается. Если permit истёк **до согласованной контрольной точки Room commit**, новую запись запрещено фиксировать; уже допущенный commit может завершиться после отзыва, но UI остаётся закрытым. Отмена coroutine не гарантирует остановку системного I/O — поздняя работа без действительного checkpoint не должна получить право на commit.
- Для protected-body финальный save использует AES-GCM и `SNNB` до Room, а контрольная точка Room принимает только действительное внутреннее разрешение с привязкой к снимку и старому `sessionEpoch`. Для ordinary-body применяется тот же ограниченный протокол, без шифрования. Любая ошибка CAS/хранилища возвращает безопасную ошибку, а не разрешение перезаписать конфликтующее тело. Сбои и внезапное завершение процесса допускают потерю последних изменений.
- У уже выполнявшихся иных операций, например protected→ordinary или attach, нет права на фоновый flush: если lock/`LOCKING` предшествует их checkpoint, commit запрещён, исходные данные остаются, staging очищается. Операция, допущенная к Room commit **до** начала `LOCKING`, может закончить commit без восстановления UI. При возврате системного picker/biometric prompt нужно повторно проверить сессию; контролируемое системное окно не даёт общего исключения для произвольного background.
- При обычной навигации нужно попытаться завершить ожидающий body-autosave до закрытия редактора и отзыва lease. При внезапном process kill, включая `onStop()`, durable-запись не гарантируется. После возврата из фона пользователь повторно проходит аутентификацию: прежний editor lease и UI-body не восстанавливаются автоматически.

## 8. Сопоставление CryptoError и AppFailure

| CryptoError (`:crypto`) | AppFailure (`:app`) |
|---|---|
| `KEY_MISSING` | `KEY_MISSING` |
| `KEY_UNAVAILABLE` | `KEY_UNAVAILABLE` |
| `INTEGRITY_CHECK_FAILED` | `INTEGRITY_FAILURE` |
| `INVALID_PAYLOAD`, `UNSUPPORTED_VERSION` | `INTEGRITY_FAILURE` (показывать безопасную ошибку, внутренне различать) |
| `SIZE_LIMIT_EXCEEDED` | `FILE_TOO_LARGE` |
| `IO_ERROR` | `STORAGE_FAILURE` |
| `INTERNAL_ERROR` | `INTERNAL_ERROR` |

**Критерии приёмки:** три CRUD category-сценария, две операции favorite, metadata-only изменения protected без decrypt, lease attach/delete и отказ после lock; в фоне UI скрывается сразу, dirty body получает одну ограниченную попытку flush, при таймауте или конфликте не выполняется новый Room commit; отсутствуют гонки autosave, корректны `NOT_FOUND`/`CONFLICT`/`KEY_MISSING`; `toString()` чувствительных моделей не раскрывает текст, plaintext не попадает в логи или кеш.
