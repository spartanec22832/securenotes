# SN-30 — Первый запуск, 6-значный PIN и его проверка

## 1. Цель
Реализовать подсистему первичной инициализации хранилища (vault provisioning), хранения проверочных данных и проверки 6-значного PIN-кода в модуле `:app` в соответствии со спецификациями `AUTHENTICATION_IMPLEMENTATION.md` и `VAULT_LIFECYCLE.md`.

Результат задачи должен обеспечить криптографически корректную генерацию и верификацию PIN-verifier на основе медленного KDF (`PBKDF2WithHmacSHA256`), безопасную машину состояний первого запуска и восстановления (`UNINITIALIZED → SET_PIN → PROVISIONING → READY_LOCKED`, `RECOVERY_REQUIRED`, `DEGRADED`) без сохранения открытого PIN на диске и без скрытой регенерации мастер-ключа.

## 2. Источники и предпосылки
- **Jira:** [SN-30](https://specvuz-securenotes.atlassian.net/browse/SN-30).
- **Эпик:** SN-9 — Аутентификация и блокировка.
- **Предшествующие задачи:** SN-5 (Документация) — выполнена. Завершение SN-30 разблокирует SN-31, SN-32 и SN-33.
- **Технические документы:**
    - [AUTHENTICATION_IMPLEMENTATION.md](../../docs/security/AUTHENTICATION_IMPLEMENTATION.md) — компоненты `PinVerifier`, `VaultStateRepository`, формат хранения в DataStore и алгоритм первичной установки (разделы 1–3).
    - [VAULT_LIFECYCLE.md](../../docs/security/VAULT_LIFECYCLE.md) — состояния vault (`UNINITIALIZED`, `SET_PIN`, `PROVISIONING`, `READY_LOCKED`, `DEGRADED`, `RECOVERY_REQUIRED`), протокол первичной настройки и сценарии обрыва (разделы 1–3, 7–8).
    - [SECURITY_DESIGN.md](../../docs/security/SECURITY_DESIGN.md) — общие требования к PIN, KDF и запрет на логирование чувствительных данных.
    - [CRYPTO_API.md](../../docs/crypto/CRYPTO_API.md) — интерфейс `KeyAdministration` (`initializeNewVault()`, `inspectExisting()`).
- **Исходное состояние:** в `:crypto` определён интерфейс `KeyAdministration` (SN-13), в `:app` реализована база данных Room v1 (SN-17). Пакет `core/auth/` и зависимость Jetpack DataStore в `:app` пока отсутствуют; реализация `KeyAdministration` запланирована в SN-34.

## 3. Границы задачи

### Входит
- Подключение Jetpack DataStore (Preferences DataStore) в `gradle/libs.versions.toml` и `app/build.gradle.kts`.
- Реализация `PinVerifier` в `com.sfedu.securenotes.core.auth`:
    - валидация формата PIN (строго 6 десятичных цифр `0..9`);
    - генерация случайной соли длиной не менее 16 байт (`SecureRandom`);
    - вычисление verifier через `PBKDF2WithHmacSHA256` с сохраняемыми параметрами (`algorithm`, `iterations`, `salt`, `verifier`);
    - проверка PIN в постоянном времени (`MessageDigest.isEqual`) без возврата или логирования PIN.
- Реализация `VaultStateRepository` поверх приватного DataStore для атомарного хранения состояния vault (`PROVISIONING` / `READY`), метаданных PIN-verifier (`pinSalt`, `pinVerifier`, `kdfAlgorithm`, `kdfIterations`), настроек (`biometricEnabled = false` по умолчанию) и полей счётчика попыток (`failedAttempts`, `lockUntil` для дальнейшего использования в SN-33).
- Реализация оркестратора первичной настройки и диагностики состояния при старте (`VaultProvisioningManager` / `VaultInitializer`), координирующего `VaultStateRepository`, проверку наличия пользовательских данных в Room и `KeyAdministration` (`initializeNewVault()` / `inspectExisting()`):
    - `UNINITIALIZED` → `SET_PIN` → атомарная запись `PROVISIONING` + verifier → вызов `KeyAdministration.initializeNewVault()` → `inspectExisting()` → атомарная запись `READY` → `READY_LOCKED`;
    - обработка состояний восстановления при обрыве (`PROVISIONING` без ключа → `RECOVERY_REQUIRED`; `PROVISIONING` с существующим ключом → завершение в `READY` без замены ключа; `READY` + `KEY_MISSING` → `DEGRADED`; несогласованные данные/ciphertext без verifier → отказ без генерации нового ключа).
- Написание модульных (JVM) и интеграционных (Android) тестов для `PinVerifier`, `VaultStateRepository` и всех переходов/сбоев `VAULT_LIFECYCLE.md`.

### Не входит
- Ограничение попыток ввода PIN и 30-секундный lockout (`PinAttemptLimiter`) — SN-33.
- Интеграция системной биометрии (`BiometricGateway`, `FragmentActivity`) — SN-31.
- Полноценный `SessionManager`, `AccessGateImpl`, `ProtectedActionToken`, `ProtectedEditLease` и фоновый `LOCKING` — SN-32.
- Реализация `AndroidKeyManager` в модуле `:crypto` — SN-34.
- UI-экраны ввода и установки PIN в Jetpack Compose — SN-24/SN-28.

## 4. Требования
- **R-01.** Принимать только PIN из **ровно 6 десятичных цифр** (`^\d{6}$`); пустые, короткие, длинные или нецифровые значения должны отклоняться до запуска KDF и записи на диск.
- **R-02.** Никогда не сохранять PIN в открытом виде в DataStore, Room, SharedPreferences, SavedStateHandle или логах. Использовать соль не менее 16 байт и `PBKDF2WithHmacSHA256` (ориентир 300 000 итераций по умолчанию с сохранением фактического числа итераций рядом с verifier; при проверке использовать сохранённые параметры, а не захардкоженную константу). Сравнение verifier выполнять через `MessageDigest.isEqual`.
- **R-03.** Соблюдать строгий порядок первичной инициализации vault:
    1. Проверка отсутствия существующего vault (DataStore marker, записи Room, состояние `KeyAdministration.inspectExisting()`).
    2. Задание и подтверждение 6-значного PIN в памяти.
    3. Атомарная запись verifier, параметров KDF и статуса `PROVISIONING` в DataStore (с `biometricEnabled = false`).
    4. Вызов `KeyAdministration.initializeNewVault()` и верификация через `inspectExisting()` исключительно в состоянии `PROVISIONING`.
    5. Атомарный переход в `READY` и состояние `READY_LOCKED`.
- **R-04.** Соблюдать инварианты восстановления и деградации:
    - в состоянии `READY` при `KEY_MISSING` переводить систему в `DEGRADED` (обычный вход по PIN остаётся рабочим, новый ключ **не** генерируется);
    - при обрыве после `PROVISIONING` без ключа переводить в `RECOVERY_REQUIRED` без скрытого сброса данных;
    - при обрыве после `PROVISIONING` с уже созданным ключом завершать настройку в `READY` без перегенерации ключа;
    - при наличии данных/ciphertext без валидного verifier переходить в состояние ошибки/диагностики без создания нового ключа.
- **R-05.** Не вводить фиктивных реализаций `KeyAdministration` в продакшн-код (`src/main`); в тестах использовать тестовые двойники `KeyAdministration`.
- **R-06.** Покрыть `PinVerifier`, `VaultStateRepository` и все сценарии инициализации/обрыва/восстановления JVM unit- и Android instrumented-тестами.

## 5. Технические ограничения и контракты
- Сохранять однонаправленную зависимость `:app → :crypto`; не изменять публичные интерфейсы модуля `:crypto`.
- Все чувствительные модели и буферы (`CharArray` / `ByteArray` для PIN и ключей KDF) очищать после использования, не раскрывать данные в `toString()` и исключениях.
- Исключить DataStore из резервного копирования (уже покрыто `backup_rules.xml` и `data_extraction_rules.xml` для доменов `file` / `sharedpref` / `root`).

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** `PinVerifier` валидирует 6-значный PIN, вычисляет и проверяет `PBKDF2WithHmacSHA256` verifier с солью `>= 16` байт в постоянном времени; открытый PIN не сохраняется на диске и не логируется.
- [ ] **AC-02 (R-03).** Первичная настройка записывает `PROVISIONING` и PIN-verifier до вызова `KeyAdministration.initializeNewVault()`, затем переводит vault в `READY` (`READY_LOCKED`).
- [ ] **AC-03 (R-04).** Сценарии обрыва (`RECOVERY_REQUIRED`, продолжение при существующем ключе), утраты ключа (`READY` + `KEY_MISSING` → `DEGRADED`) и несогласованного хранилища обрабатываются без скрытой перегенерации ключа.
- [ ] **AC-04 (R-05, R-06).** В продакшн-коде отсутствуют заглушки криптографии; все JVM unit- и Android instrumented-тесты успешно проходят.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  .\gradlew.bat :app:connectedDebugAndroidTest
  ```