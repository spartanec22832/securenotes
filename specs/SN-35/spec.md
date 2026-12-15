# SN-35 — Реализовать SNNB v1 codec и AAD

## 1. Цель
Реализовать внутренний бинарный кодек формата `SNNB` v1 и генератор AAD (`NoteEnvelopeCodec`) в модуле `:crypto` для сериализации и строгой валидации зашифрованных тел заметок, зафиксировав неизменяемость (immutability) байтового формата версии 1 и покрыв его положительными, отрицательными и golden-vector JVM-тестами.

## 2. Источники и предпосылки
- **Jira:** `SN-35` (*Реализовать SNNB v1 codec и AAD*).
- **Эпик:** `SN-10` — Криптографическая библиотека.
- **Предшествующие задачи:** `SN-13` (Создание gradle-модуля `:crypto` и подключение) — выполнена. Завершение `SN-35` (вместе с `SN-34`) разблокирует `SN-36` (*NoteCryptoService AES-GCM*).
- **Технические документы:**
    - `docs/crypto/ENCRYPTED_FORMAT.md` — спецификация формата `SNNB` v1 (разделы 1, 2, 4, 6): раскладка байтов, big-endian, 16-байтовый UUID, состав AAD.
    - `docs/crypto/CRYPTO_INTERNAL_DESIGN.md` — внутренняя архитектура `:crypto`, `NoteEnvelopeCodec` (разделы 1, 3, 6).
    - `docs/crypto/CRYPTO_API.md` — коды ошибок `CryptoResult` / `CryptoError` (`INVALID_PAYLOAD`, `UNSUPPORTED_VERSION`) и правила работы с `ByteArray`.
    - `docs/crypto/CRYPTO_TESTING.md` — требования к unit-тестам кодека и AAD (`U-06`, `U-07`, `U-18`, golden hex-векторы).
- **Исходное состояние:** в модуле `:crypto` определены публичные типы (`CryptoResult`, `CryptoError`, `NoteCryptoContext`) и `AndroidKeyManager` / `KeyProvider` (SN-34). `NoteEnvelopeCodec` пока не реализован.

## 3. Границы задачи

### Входит
- Реализация `NoteEnvelopeCodec` и внутренних неизменяемых структур распарсенного/кодируемого envelope в пакете `com.sfedu.securenotes.crypto.internal`:
    - кодирование `SNNB` v1: `magic(4 = "SNNB") | version(u8 = 0x01) | keyVersion(u8 = 0x01) | iv(12) | ciphertextAndTag(N >= 16)`;
    - декодирование и строгая валидация `SNNB` v1 с возвратом `CryptoResult.Ok(...)` или типизированных ошибок `CryptoError.INVALID_PAYLOAD` / `CryptoError.UNSUPPORTED_VERSION`;
    - построение 32-байтового AAD: `ASCII("SN-NOTE-v1") | magic[4] | version[u8] | keyVersion[u8] | noteId[16]` (big-endian: `mostSignificantBits`, затем `leastSignificantBits`).
- Защитное копирование `ByteArray` на границах кодека (отсутствие мутации входных массивов и утечки внутренних буферов).
- Написание исчерпывающих JVM unit-тестов (`NoteEnvelopeCodecTest`): round-trip сериализации/десериализации, проверка всех отрицательных сценариев, проверка точного байтового формата AAD и фиксированные golden hex-векторы версии 1.

### Не входит
- Реализация `AesGcmEngine` и `AndroidNoteCrypto` (`NoteCryptoService`) — `SN-36`.
- Реализация `FileFrameCodec` (`SNCF` v1) и `AttachmentCryptoService` — `SN-37`.
- Изменение публичного API `:crypto` (`crypto.api`) или кода модуля `:app`.

## 4. Требования
- **R-01.** Байтовая структура `SNNB` v1 строго фиксирована и неизменяема:
    - offset `0`, 4 байта: `magic` = ASCII `"SNNB"` (`0x53, 0x4E, 0x4E, 0x42`);
    - offset `4`, 1 байт: `version` = `0x01`;
    - offset `5`, 1 байт: `keyVersion` = `0x01`;
    - offset `6`, 12 байт: `iv` (ровно 12 байт);
    - offset `18`, `N` байт (`N >= 16`): `ciphertextAndTag`;
    - минимальная общая длина валидного envelope — **34 байта** (соответствует пустому plaintext + 16-байтовый GCM tag).
- **R-02.** AAD заметки строго равен конкатенации без разделителей (32 байта):
  `ASCII("SN-NOTE-v1") (10 байт) || "SNNB" (4 байта) || version (1 байт) || keyVersion (1 байт) || noteId (16 байт big-endian)`.
  IV и заголовок заметки `title` в AAD не включаются.
- **R-03.** При декодировании некорректных данных кодек не пытается «восстанавливать» или угадывать параметры и не выделяет избыточные буферы:
    - пустой/усечённый буфер, неверный `magic` или длина `< 34` байт для v1 → `CryptoResult.Err(CryptoError.INVALID_PAYLOAD)`;
    - валидный `magic`, но неизвестный `version != 1` или `keyVersion != 1` → `CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION)`.
- **R-04.** При кодировании кодек проверяет инварианты входных данных (`version == 1`, `keyVersion == 1`, `iv.size == 12`, `ciphertextAndTag.size >= 16`) и возвращает `CryptoResult.Err(CryptoError.INVALID_PAYLOAD)` / `UNSUPPORTED_VERSION` при их нарушении.
- **R-05.** Кодек не модифицирует переданные вызывающей стороной `ByteArray` и не делится ссылками на внутренние массивы. Модуль `:crypto` не имеет зависимостей от `:app`, Room, Compose, PIN или `SessionManager`.
- **R-06.** Покрыть кодек и генерацию AAD JVM unit-тестами, включая воспроизводимые golden hex-векторы, подтверждающие неизменяемость формата v1.

## 5. Технические ограничения и контракты
- Все новые классы кодека должны быть `internal` в `com.sfedu.securenotes.crypto.internal`.
- Не изменять публичные интерфейсы `com.sfedu.securenotes.crypto.api`.
- Не логировать чувствительные данные или бинарные дампы.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** `NoteEnvelopeCodec` точно кодирует и декодирует `SNNB` v1 и формирует 32-байтовый AAD по спецификации `ENCRYPTED_FORMAT.md`.
- [ ] **AC-02 (R-03, R-04).** Все отрицательные случаи (короткий буфер, плохой magic, неподдерживаемые `version`/`keyVersion`, неверная длина IV или ciphertext+tag) возвращают корректные `CryptoError`.
- [ ] **AC-03 (R-05, R-06).** Входные/выходные `ByteArray` изолированы от мутаций; JVM unit-тесты и golden hex-векторы формата v1 проходят успешно.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :crypto:testDebugUnitTest
  .\gradlew.bat :app:assembleDebug
  ```