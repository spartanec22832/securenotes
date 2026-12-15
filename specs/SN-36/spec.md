# SN-36 — NoteCryptoService AES-GCM

## 1. Цель
Реализовать внутренний движок шифрования/расшифрования `AesGcmEngine` и сервис шифрования тел заметок `AndroidNoteCrypto` (реализующий публичный интерфейс `NoteCryptoService` формата `SNNB` v1 с 32-байтовым AAD и проверкой целостности GCM через явный `Cipher.doFinal()`), а также связать `notes` в `CryptoFactory.create(context)` без автосоздания ключей.

## 2. Источники и предпосылки
- **Jira:** `SN-36` (*NoteCryptoService AES-GCM*).
- **Эпик:** `SN-10` — Криптографическая библиотека.
- **Предшествующие задачи:** `SN-34` (*Keystore provisioning + KeyInfo + fallback*) и `SN-35` (*Реализовать SNNB v1 codec и AAD*). Завершение `SN-36` разблокирует `SN-21`, `SN-37` и `SN-38`.
- **Технические документы:**
    - `docs/crypto/CRYPTO_API.md` — публичный интерфейс `NoteCryptoService`, `NoteCryptoContext`, `CryptoResult`, `CryptoError`, `CryptoFactory` и правила работы с `ByteArray`.
    - `docs/crypto/CRYPTO_INTERNAL_DESIGN.md` — внутренняя архитектура `:crypto`, `AesGcmEngine`, `AndroidNoteCrypto`, явный вызов `Cipher.doFinal()` и обработка `AEADBadTagException`.
    - `docs/crypto/ENCRYPTED_FORMAT.md` — формат `SNNB` v1 (`AES/GCM/NoPadding`, 128-бит tag, 96-бит IV от провайдера, 32-байтовый AAD).
    - `docs/crypto/CRYPTO_TESTING.md` — проверки `U-01`..`U-07` и `A-02`..`A-04`.
- **Исходное состояние:** в `:crypto` реализованы `AndroidKeyManager` / `KeyProvider` (SN-34) и `NoteEnvelopeCodec` / `UuidBytes` (SN-35). `AesGcmEngine` и `AndroidNoteCrypto` пока отсутствуют, а `CryptoFactory.create(context)` ещё не возвращает рабочий `NoteCryptoService`.

## 3. Границы задачи

### Входит
- Реализация `AesGcmEngine` в пакете `com.sfedu.securenotes.crypto.internal` (конструктор `AesGcmEngine(keyProvider: KeyProvider)` и тестовый конструктор для JCA `SecretKey` в unit-тестах), выполняющего операции `AES/GCM/NoPadding` (128-бит tag, свежий 96-бит IV при шифровании от `Cipher`, передача AAD до `doFinal()`, явный `Cipher.doFinal()` при расшифровании и маппинг `AEADBadTagException` в `CryptoError.INTEGRITY_CHECK_FAILED`).
- Реализация `AndroidNoteCrypto` в пакете `com.sfedu.securenotes.crypto.internal` (конструктор `AndroidNoteCrypto(engine, codec)`), реализующего `NoteCryptoService`:
    - `encrypt(plaintext, context)` — получает ключ версии 1 через `KeyProvider`, шифрует байты UTF-8/payload с 32-байтовым AAD (`SN-NOTE-v1`), упаковывает IV и `ciphertextAndTag` в `SNNB` v1 через `NoteEnvelopeCodec`;
    - `decrypt(encryptedEnvelope, context)` — декодирует `SNNB` v1 через `NoteEnvelopeCodec`, получает ключ соответствующей версии без создания нового ключа, проверяет tag/AAD через `AesGcmEngine.decrypt` и при любой ошибке целостности/формата не возвращает ни байта plaintext.
- Подключение `AndroidNoteCrypto(engine, NoteEnvelopeCodec())` в `CryptoFactory.create(context)`.
- Защитное копирование и зануление чувствительных промежуточных буферов (`ByteArray`) там, где это безопасно и не портит входные массивы вызывающей стороны.
- Написание JVM unit-тестов (`AesGcmEngineTest`, `AndroidNoteCryptoTest`) и Android instrumented-тестов с `NoteCryptoService` на изолированном тестовом alias.

### Не входит
- Реализация `FileFrameCodec` (`SNCF` v1) и `AttachmentCryptoService` — `SN-37`.
- Интеграция с `RoomNoteRepository` / `ProtectedNoteUseCases` и `SessionManager` в `:app` — `SN-21`.
- Расширенный сквозной набор тестов криптомодуля — `SN-38`.

## 4. Требования
- **R-01.** При `encrypt` создаётся новый экземпляр `Cipher.getInstance("AES/GCM/NoPadding")` с 128-битным tag; `cipher.iv` проверяется (ровно 12 байт), AAD задаётся до `doFinal()`. Повторное шифрование одинакового plaintext и `NoteCryptoContext` генерирует новый случайный IV.
- **R-02.** При `decrypt` IV берётся только из декодированного envelope, AAD строится из `context.noteId` и заголовка `SNNB` v1, проверка целостности выполняется явным вызовом `Cipher.doFinal()` (без `CipherInputStream`). При `AEADBadTagException` возвращается `CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED)` и ни одного байта plaintext не возвращается.
- **R-03.** Отсутствие ключа при `decrypt` или `encrypt` возвращает `CryptoResult.Err(CryptoError.KEY_MISSING)` (или `KEY_UNAVAILABLE` при сбое Keystore) и никогда не вызывает создание нового ключа.
- **R-04.** Ошибки декодирования конверта (`INVALID_PAYLOAD`, `UNSUPPORTED_VERSION`) и ошибки движка/ограничений корректно возвращаются в `CryptoResult.Err(...)` без утечки plaintext, ключей или бинарных дампов в логи и исключения.
- **R-05.** Входные массивы вызывающей стороны не мутируются; внутренние буферы с расшифрованным plaintext при ошибках зануляются. Модуль `:crypto` не зависит от `:app`, Room, Compose, PIN или `SessionManager`.

## 5. Технические ограничения и контракты
- Соблюдать сигнатуры конструкторов `AesGcmEngine(keys)` и `AndroidNoteCrypto(engine, codec)` и публичный контракт `NoteCryptoService` из `CRYPTO_API.md`.
- Инструментальные тесты используют только тестовый alias и не трогают `secure_notes_master_v1`.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** `NoteCryptoService` выполняет round-trip шифрования/расшифрования (включая пустой plaintext и UTF-8/Markdown) с разными IV при повторном шифровании; неверный tag, изменённый ciphertext или другой `noteId` в `NoteCryptoContext` приводят к `INTEGRITY_CHECK_FAILED` без выдачи plaintext.
- [ ] **AC-02 (R-03, R-04).** Отсутствие ключа возвращает `KEY_MISSING` без генерации нового ключа; битые заголовки и неподдерживаемые версии возвращают `INVALID_PAYLOAD` / `UNSUPPORTED_VERSION`.
- [ ] **AC-03 (R-05).** Входные массивы не мутируются, чувствительные буферы не утекают, unit- и instrumented-тесты проходят успешно.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и тесты модуля `:crypto` и сборка `:app`:
  ```powershell
  .\gradlew.bat :crypto:testDebugUnitTest
  .\gradlew.bat :crypto:connectedDebugAndroidTest
  .\gradlew.bat :app:assembleDebug
  ```