# Публичный API `:crypto`

## 1. Назначение

Библиотека принимает бинарные данные или поток и выполняет проверяемое AES-256-GCM шифрование/расшифрование с неэкспортируемым Android Keystore-ключом. Не знает о PIN, биометрии, сессиях, Room, NoteEntity или Android UI.

**Зависимость:** `:app -> :crypto`; public package `com.sfedu.securenotes.crypto.api`. Реализации и кодеки находятся во внутренних пакетах и не импортируются из `:app`.
**Доступ к API:** `:crypto` не получает `ProtectedEditLease` или `ProtectedActionToken`. Только `:app` проверяет их при вызовах. В частности, `decryptForUnprotect()` вызывается исключительно после новой reauth `DISABLE_PROTECTION` и перед согласованным Room commit; при отзыве сессии до commit `:app` удаляет staging и не меняет ссылки.

## 2. API заметок

```kotlin
package com.sfedu.securenotes.crypto.api

import java.util.UUID

data class NoteCryptoContext(val noteId: UUID)

sealed interface CryptoResult<out T> {
    data class Ok<T>(val value: T) : CryptoResult<T>
    data class Err(val code: CryptoError) : CryptoResult<Nothing>
}

enum class CryptoError {
    KEY_MISSING,
    KEY_UNAVAILABLE,
    INTEGRITY_CHECK_FAILED,
    INVALID_PAYLOAD,
    UNSUPPORTED_VERSION,
    SIZE_LIMIT_EXCEEDED,
    IO_ERROR,
    INTERNAL_ERROR
}

interface NoteCryptoService {
    /** Возвращает полный бинарный envelope формата SNNB v1. */
    fun encrypt(
        plaintext: ByteArray,
        context: NoteCryptoContext
    ): CryptoResult<ByteArray>

    /** При ошибке целостности не возвращает ни байта plaintext. */
    fun decrypt(
        encryptedEnvelope: ByteArray,
        context: NoteCryptoContext
    ): CryptoResult<ByteArray>
}
```

`noteId` генерируется `:app` **до** шифрования и сохраняется без изменения. Текст приложения кодируется UTF-8 в `:app`; `:crypto` ничего не знает о Markdown/Unicode и не занимается поиском.

Из-за изменяемости `ByteArray` API не гарантирует deep immutability; реализация обязана не удерживать внешние массивы после возврата, не модифицировать входной массив и не публиковать внутренние буферы. Вызывающая сторона очищает временные байтовые буферы, если позволяет код.

## 3. API вложений

```kotlin
package com.sfedu.securenotes.crypto.api

import java.io.File
import java.io.InputStream
import java.util.UUID

data class AttachmentCryptoContext(
    val noteId: UUID,
    val attachmentId: UUID
)

data class FileCryptoReceipt(val originalSizeBytes: Long)

interface AttachmentCryptoService {
    /**
     * Шифрует поток прямо в новый приватный staging-файл.
     * Успех не означает перенос в постоянное хранилище; этим управляет :app.
     * При ошибке удаляет созданный staging-файл.
     */
    fun encrypt(
        input: InputStream,
        encryptedStaging: File,
        context: AttachmentCryptoContext
    ): CryptoResult<FileCryptoReceipt>

    /**
     * Только для санкционированной операции protected → ordinary.
     * Принимает защищённый файл; создаёт новый PRIVATE plaintext staging.
     * Возвращает Ok только после проверки всех DATA, FINAL и EOF.
     * При любой ошибке не возвращает путь и удаляет staging.
     * Не является API предпросмотра, экспорта или внешнего открытия.
     */
    fun decryptForUnprotect(
        encryptedFile: File,
        plaintextStaging: File,
        context: AttachmentCryptoContext
    ): CryptoResult<FileCryptoReceipt>
}
```

**Предусловия:** `encryptedStaging`/`plaintextStaging` — новые пути в private app storage; файлы ещё не существуют; имена случайные. `:crypto` создаёт выход через `CREATE_NEW`, закрывает/синхронизирует и удаляет при ошибке; `:app` отвечает за перенос готовой версии в постоянное хранилище и за cleanup после сбоя. Вызывающая сторона владеет переданным `InputStream` и закрывает его сама. **Публичного метода расшифрования вложений ради просмотра в MVP нет.** Исключение — строго целевой `decryptForUnprotect`, который вызывается `:app` после повторной аутентификации для санкционированного снятия защиты; он пишет в приватный непубликуемый staging, а `:app` владеет его commit/cleanup. Не выдавать путь наружу до полной проверки. Функция просмотра защищённых вложений отложена.

**Ограничение:** исходный размер каждого файла `<= 50_000_000` байт. Источник InputStream может не сообщить длину; библиотека считает реально прочитанные байты, отказывает и чистит staging при превышении. Файлы обрабатываются кадрами не более `1_048_576` байт, не одним 50-MB массивом. `decryptForUnprotect` возвращает размер проверенного plaintext; при проверке FINAL также аутентифицируется SHA-256 конкретной последовательности DATA. Бинарный формат — [ENCRYPTED_FORMAT.md](ENCRYPTED_FORMAT.md).

## 4. API управления ключами

```kotlin
package com.sfedu.securenotes.crypto.api

enum class ProtectionLevel {
    STRONGBOX, TRUSTED_ENVIRONMENT, SOFTWARE, UNKNOWN
}

data class KeyState(
    val keyVersion: Int,
    val protectionLevel: ProtectionLevel
)

interface KeyAdministration {
    /** Вызывать только в заведомо новом vault. Идемпотентен для существующего ключа. */
    fun initializeNewVault(): CryptoResult<KeyState>

    /** Только инспекция. При отсутствии ключа KEY_MISSING; ничего не создаёт. */
    fun inspectExisting(): CryptoResult<KeyState>
}
```

Публичный API не возвращает `SecretKey`, alias ключа или сырой ключ. Версия ключа v1 однозначно соответствует внутреннему alias `secure_notes_master_v1`. Ключ AES-256-GCM генерируется внутри AndroidKeyStore; StrongBox запрашивается при доступности, при отказе пробуется поддерживаемый Keystore, реальный уровень затем проверяется. Software-backed Keystore допускается и отражается как `SOFTWARE`.

**Существенное правило:** `decrypt(...)`, `inspectExisting()` и `decryptForUnprotect(...)` **никогда** не инициируют создание ключа. `initializeNewVault()` нельзя вызывать при наличии каких-либо ciphertext без требуемого ключа.

## 5. Создание зависимостей

```kotlin
package com.sfedu.securenotes.crypto.api

import android.content.Context
import com.sfedu.securenotes.crypto.internal.AndroidKeyManager
import com.sfedu.securenotes.crypto.internal.AesGcmEngine
import com.sfedu.securenotes.crypto.internal.AndroidNoteCrypto
import com.sfedu.securenotes.crypto.internal.AndroidFileCrypto
import com.sfedu.securenotes.crypto.internal.NoteEnvelopeCodec
import com.sfedu.securenotes.crypto.internal.FileFrameCodec

data class CryptoComponents(
    val notes: NoteCryptoService,
    val attachments: AttachmentCryptoService,
    val keys: KeyAdministration
)

object CryptoFactory {
    fun create(context: Context): CryptoComponents {
        val keys = AndroidKeyManager(context.applicationContext)
        val engine = AesGcmEngine(keys)
        return CryptoComponents(
            notes = AndroidNoteCrypto(engine, NoteEnvelopeCodec()),
            attachments = AndroidFileCrypto(engine, FileFrameCodec()),
            keys = keys
        )
    }
}
```

Фабрика использует `context.applicationContext`, не требует `Activity`, `BiometricPrompt`, `Room` или `ViewModel`. Конструкторы `AndroidKeyManager(context)`, `AesGcmEngine(keys)`, `AndroidNoteCrypto(engine, codec)` и `AndroidFileCrypto(engine, codec)` определяют компоновку внутренних классов `:crypto` (см. [CRYPTO_INTERNAL_DESIGN.md](CRYPTO_INTERNAL_DESIGN.md)); их реализации должны соответствовать указанным зависимостям. `CryptoFactory.create()` не создаёт и не регенерирует AES-ключ. В `:app` экземпляр создаётся один раз в `AppContainer`.

## 6. Правила результатов и исключений

| Code | Семантика | Поведение приложения |
|---|---|---|
| `KEY_MISSING` | Ожидаемый ключ не существует | Не создавать другой, не удалять ciphertext |
| `KEY_UNAVAILABLE` | AndroidKeyStore временно/постоянно отказал | Оставить данные, показать ошибку |
| `INTEGRITY_CHECK_FAILED` | GCM tag/AAD не совпадает | Не возвращать plaintext; не переименовывать файл |
| `INVALID_PAYLOAD` | Плохой magic/IV/размер/структура | Не угадывать параметры |
| `UNSUPPORTED_VERSION` | Версия формата или ключа не поддерживается | Остановить операцию, не мигрировать автоматически |
| `SIZE_LIMIT_EXCEEDED` | Исходный файл больше 50 MB | Удалить staging, показать ограничение |
| `IO_ERROR` | Чтение/запись/ФС | Удалить staging; сохранённое не изменять |
| `INTERNAL_ERROR` | Непредвиденная ошибка движка | Безопасный отказ без чувствительных логов |

Ошибки не несут plaintext, ключ, PIN, user-visible stacktrace или confidential-детали. Проверка PIN происходит в `:app`, поэтому неверный PIN **не** является `INTEGRITY_CHECK_FAILED`.

## 7. Совместимость криптографических форматов

`Crypto API` использует бинарные форматы, определённые в [ENCRYPTED_FORMAT.md](ENCRYPTED_FORMAT.md). **После сохранения пользовательских данных трактовка версии формата неизменна**. Изменения, влияющие на ciphertext/AAD/кодек, требуют версии 2 и миграционного плана. Новый код должен продолжать декодировать v1 либо явно выводить `UNSUPPORTED_VERSION`.

## 8. Границы интеграции

- `NoteRepository` вызывает `NoteCryptoService` через Use Cases и не содержит собственных реализаций AES.
- `AttachmentStorage` использует `AttachmentCryptoService` для обработки потоков; пути, staging и commit принадлежат `:app`.
- UI получает только разрешённые `NoteUiState` и результаты аутентификации; криптография не вызывается из экранов.

Команды тестов:

```powershell
.\gradlew.bat :crypto:testDebugUnitTest
.\gradlew.bat :crypto:connectedDebugAndroidTest
```

## 9. Ограничения

- `:crypto` не реализует PIN, биометрическую проверку, права доступа или UI.
- Keystore **не** требует аппаратной аутентификации перед каждой AES-операцией; повторный PIN и биометрия проверяются на уровне `:app`.
- Файловое шифрование обязано соблюдать финальный кадр с аутентифицированным SHA-256 **всей последовательности DATA-кадров**, лимит 50 MB и запрет публикации частично проверенного plaintext. Узкий `decryptForUnprotect` доступен только для преобразования защищённого вложения в обычное; API просмотра/экспорта отсутствует.
- Не применять `CipherInputStream` при GCM decrypt как механизм гарантированной передачи ошибок аутентификации: требуется явная проверка `Cipher.doFinal()`.

## 10. Источники

- [Android Keystore](https://developer.android.com/privacy-and-security/keystore)
- [KeyGenParameterSpec](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder)
- [CipherInputStream authenticated encryption caveat](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/javax/crypto/CipherInputStream.html)

## 11. Потоки исполнения и test seams

- Все вызовы API синхронные и могут блокировать на Keystore/FS; `:app` вызывает их вне main thread (например, `withContext(Dispatchers.IO)`). При отмене coroutine она должна обеспечить своевременное закрытие входного потока и удаление незавершённых выходных файлов; простая отмена Job не прерывает обязательно blocking Java I/O.
- `CryptoFactory.create(context.applicationContext)` — только production wiring. Внутренний engine/KeyProvider и internal test-only factory позволяют тестировать JCA-ключи и AndroidKeyStore test alias. **Тесты никогда не используют и не удаляют `secure_notes_master_v1`.**
- Переданный `InputStream` закрывает вызывающая сторона, новый staging-output целиком обслуживает библиотека. Защититься от существующего файла и замены пути при записи, не разрешать создание произвольных файлов за пределами private storage.
- Отсутствие alias — `KEY_MISSING`; исключения доступа/деградация Keystore — `KEY_UNAVAILABLE`. В UI этот статус не запрещает открывать ordinary заметки после обычной аутентификации; protected ciphertext не изменяется.
- Подробная внутренняя архитектура: [CRYPTO_INTERNAL_DESIGN.md](CRYPTO_INTERNAL_DESIGN.md).
