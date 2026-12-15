# SN-34 — Keystore provisioning + KeyInfo + fallback

## 1. Цель
Реализовать управление мастер-ключом AES-256-GCM в Android Keystore внутри модуля `:crypto` через интерфейс `KeyAdministration` (`initializeNewVault()` и `inspectExisting()`), с честной классификацией уровня защиты (`KeyState` / `ProtectionLevel`), безопасным fallback при недоступности StrongBox и строгим запретом на создание ключа при `inspectExisting()`.

## 2. Источники и предпосылки
- **Jira:** `SN-34` (*Keystore provisioning + KeyInfo + fallback*).
- **Эпик:** `SN-10` — Криптографическая библиотека.
- **Предшествующие задачи:** `SN-13` (Создание gradle-модуля `:crypto` и подключение) — выполнена. Завершение `SN-34` разблокирует `SN-36` и `SN-37`.
- **Технические документы:**
    - `docs/crypto/CRYPTO_API.md` — публичный контракт `KeyAdministration`, `KeyState`, `ProtectionLevel`, `CryptoFactory` и правила отсутствия автосоздания ключа.
    - `docs/crypto/CRYPTO_INTERNAL_DESIGN.md` — внутренняя архитектура `:crypto`, `AndroidKeyManager`, изолированный тестовый alias для instrumented-тестов.
    - `docs/security/KEY_MANAGEMENT.md` — параметры ключа (`AES/GCM/NoPadding`, 256 бит, alias `secure_notes_master_v1`, `keyVersion = 1`, `userAuthenticationRequired = false`), протокол `initializeNewVault()` и `inspectExisting()`, классификация `KeyInfo` по версиям Android API.
    - `docs/crypto/CRYPTO_TESTING.md` — матрица тестирования устройств и критерии проверки Keystore (`A-01`..`A-08` / `KM-01`..`KM-10`).
- **Исходное состояние:** в модуле `:crypto` заданы публичные типы (`KeyAdministration`, `KeyState`, `ProtectionLevel`, `CryptoResult`, `CryptoError`), внутренний пакет `com.sfedu.securenotes.crypto.internal` пока не реализован.

## 3. Границы задачи

### Входит
- Реализация внутреннего менеджера ключей (`AndroidKeyManager` в `com.sfedu.securenotes.crypto.internal`), реализующего `KeyAdministration` и предоставляющего внутренний доступ к `SecretKey` для движка шифрования (`AesGcmEngine` в последующих задачах) без утечки ключей наружу.
- Поддержка производственного alias `secure_notes_master_v1` (`keyVersion = 1`) и изолированного тестового alias для instrumented-тестов (`debug` / `androidTest` seam, никогда не использующего и не удаляющего `secure_notes_master_v1`).
- Идемпотентная генерация ключа AES-256-GCM в `initializeNewVault()` с запросом StrongBox при доступности, контролируемым fallback на стандартный Android Keystore при отказе StrongBox и честной проверкой реального уровня защиты через `KeyInfo`.
- Инспекция ключа в `inspectExisting()` без создания нового ключа при отсутствии alias (возврат `CryptoError.Err(CryptoError.KEY_MISSING)`).
- Написание unit-тестов и Android instrumented-тестов (`KeyAdministration` / AndroidKeyStore).

### Не входит
- Реализация `AesGcmEngine`, `NoteEnvelopeCodec` (`SNNB` v1) и `NoteCryptoService` — SN-35 / SN-36.
- Реализация `FileFrameCodec` (`SNCF` v1) и `AttachmentCryptoService` — SN-37.
- Подключение `CryptoFactory` в `AppContainer` и изменение `:app` — задачи эпиков SN-7 / SN-9 / SN-12.

## 4. Требования
- **R-01.** `inspectExisting()` проверяет наличие и доступность ключа по alias и никогда не создаёт новый ключ; при отсутствии alias возвращает `CryptoResult.Err(CryptoError.KEY_MISSING)`.
- **R-02.** `initializeNewVault()` потокобезопасно/сериализованно создаёт ключ `AES/GCM/NoPadding` (256 бит, `setRandomizedEncryptionRequired(true)`, `userAuthenticationRequired = false`), если alias отсутствует; если ключ уже существует, не перезаписывает его и возвращает актуальный `KeyState` (`keyVersion = 1`).
- **R-03.** При создании ключа запрашивается StrongBox, если он поддерживается; при отказе StrongBox выполняется контролируемый fallback на обычный Android Keystore без выдачи программного/неподтверждённого ключа за аппаратный.
- **R-04.** Уровень `ProtectionLevel` (`STRONGBOX`, `TRUSTED_ENVIRONMENT`, `SOFTWARE`, `UNKNOWN`) определяется по фактическому `KeyInfo` (на API 31+ через `KeyInfo.securityLevel`, на API 26–30 с учётом `KeyInfo.isInsideSecureHardware` и возвратом `UNKNOWN` при неоднозначности) без ложных заявлений об аппаратной защите (особенно на эмуляторе).
- **R-05.** Ошибки Keystore маппятся в `CryptoError.KEY_MISSING`, `CryptoError.KEY_UNAVAILABLE` или `CryptoError.INTERNAL_ERROR` без логирования ключей или чувствительных данных. Модуль `:crypto` не импортирует Room, Compose, PIN или `SessionManager`.

## 5. Технические ограничения и контракты
- Строго соблюдать однонаправленную зависимость `:app → :crypto`; `:crypto` остаётся изолированной библиотекой.
- Публичный API `:crypto` не должен раскрывать `SecretKey`, имя alias или сырой ключ.
- Инструментальные тесты используют только тестовый alias и не трогают `secure_notes_master_v1`.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** `inspectExisting()` возвращает `KEY_MISSING` при отсутствии ключа и не создаёт его; `initializeNewVault()` создаёт ключ v1 и идемпотентен при повторном вызове.
- [ ] **AC-02 (R-03, R-04).** Реализован fallback при недоступности StrongBox, а `ProtectionLevel` отражает реальный `KeyInfo` без ложных утверждений об аппаратной защите.
- [ ] **AC-03 (R-05).** Ошибки маппятся в `CryptoError` без утечки секретов, модульные и instrumented-тесты проходят.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и тесты модуля `:crypto` и сборка `:app`:
  ```powershell
  .\gradlew.bat :crypto:testDebugUnitTest
  .\gradlew.bat :crypto:connectedDebugAndroidTest
  .\gradlew.bat :app:assembleDebug
  ```