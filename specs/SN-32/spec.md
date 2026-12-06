# SN-32 — SessionManager, блокировка в фоне и reauth для защищённых заметок

## 1. Цель
Реализовать менеджер сессий (`SessionManager`), шлюз доступа (`AccessGate`) и механизмы управления правами (`ProtectedActionToken`, `ProtectedEditLease`, `BackgroundSavePermit`) в модуле `:app` в строгом соответствии с архитектурными контрактами `APP_CONTRACTS.md` и спецификациями безопасности `AUTHENTICATION_IMPLEMENTATION.md` и `VAULT_LIFECYCLE.md`.

Результат задачи должен обеспечить разделение привилегий (разблокированное приложение vs одноразовые токены действий `OPEN`, `DELETE_NOTE`, `DISABLE_PROTECTION`, vs редакторские lease), мгновенный сброс сессии и сокрытие данных при уходе приложения в фон (`LOCKING`), а также безопасный фоновый flush несохранённого текста через ограниченный внутренний `BackgroundSavePermit` в течение таймаута 1500 мс.

## 2. Источники и предпосылки
- **Jira:** [SN-32](https://specvuz-securenotes.atlassian.net/browse/SN-32).
- **Эпик:** SN-9 — Аутентификация и блокировка.
- **Предшествующие задачи:** SN-30 (Первый запуск, 6-значный PIN и его проверка) — выполнена.
- **Технические документы:**
    - [APP_CONTRACTS.md](../../docs/architecture/APP_CONTRACTS.md) — интерфейсы `AccessGate`, модели `ProtectedActionToken`, `ProtectedEditLease`, `AppAccessResult`, `ProtectedAccessResult` (раздел 2), а также требования к фоновому сохранению и `BackgroundSavePermit` (раздел 7).
    - [AUTHENTICATION_IMPLEMENTATION.md](../../docs/security/AUTHENTICATION_IMPLEMENTATION.md) — структура `SessionManager`, жизненный цикл токенов (не более 30 секунд), инварианты перехода в `LOCKING` (разделы 6–7).
    - [VAULT_LIFECYCLE.md](../../docs/security/VAULT_LIFECYCLE.md) — переходы состояний `READY_LOCKED ↔ READY_UNLOCKED → LOCKING → READY_LOCKED`, инвалидация `sessionEpoch`.
    - [SECURITY_DESIGN.md](../../docs/security/SECURITY_DESIGN.md) — модель угроз, запрет на сериализацию прав в SavedStateHandle и логирование секретов.
- **Исходное состояние:** в `:app` реализованы `PinVerifier` и `VaultStateRepository` / `VaultProvisioningManager` (SN-30). Пакеты `core/auth/` и `core/session/` требуют реализации `SessionManager` и `AccessGate`.

## 3. Границы задачи

### Входит
- Реализация `SessionManager` и `AccessGate` (`AccessGateImpl`) в пакете `com.sfedu.securenotes.core.auth` (или `core/session/` согласно контрактам):
    - управление текущим статусом разблокировки (`READY_LOCKED` / `READY_UNLOCKED`), `sessionEpoch` (инкрементируется при каждой блокировке/смене сессии);
    - выдача и проверка одноразовых `ProtectedActionToken` для действий `OPEN`, `DELETE_NOTE`, `DISABLE_PROTECTION` (срок жизни <= 30 секунд, однократное потребление по RAM-реестру);
    - выдача и проверка `ProtectedEditLease` для редактирования и работы с вложениями открытой защищённой заметки (привязка к `noteId`, `editorId`, `sessionEpoch`);
    - перевод в состояние `LOCKING` при уходе в фон (немедленный отзыв прав на новые операции, очистка sensitive RAM-состояния);
    - поддержка протокола фонового сохранения (`BackgroundBodySaver`, `BackgroundSavePermit` с лимитом `BACKGROUND_FLUSH_TIMEOUT_MS = 1_500` от начала `LOCKING`).
- Интеграция `SessionManager` с `PinVerifier` / `VaultStateRepository` (успешный ввод PIN или биометрии переводит сессию в `READY_UNLOCKED`).
- Написание исчерпывающих юнит- и instrumented-тестов для проверки истечения токенов, однократности использования, отзыва прав при локе/фоне и фонового flush.

### Не входит
- UI-экраны разблокировки, диалоги ввода PIN и системный `BiometricPrompt` в Compose — SN-28 / SN-31.
- Ограничение попыток ввода PIN и 30-секундный lockout (`PinAttemptLimiter`) — SN-33.
- Реализация шифрования тела защищённых заметок в репозитории/Use Cases — SN-21.

## 4. Требования
- **R-01.** `SessionManager` должен вести строгий учет в оперативной памяти (`RAM-реестр`), не сериализуя токены (`ProtectedActionToken`), аренды (`ProtectedEditLease`) и разрешения (`BackgroundSavePermit`) в SavedStateHandle, Room или Preferences DataStore. При перезапуске процесса или блокировке все права автоматически инвалидируются через смену `sessionEpoch`.
- **R-02.** Одноразовые action tokens (`OPEN`, `DELETE_NOTE`, `DISABLE_PROTECTION`) обязаны иметь срок жизни не более 30 секунд, требовать предварительной успешной re-аутентификации (проверки PIN) и потребляться ровно один раз при вызове Use Case. Токен для одного действия (например, `OPEN`) не может быть использован для другого (например, `DELETE_NOTE`).
- **R-03.** `ProtectedEditLease` выдается только после успешного `OPEN` и действительного action token. Он разрешает модификацию тела и вложений только для конкретной заметки и текущей эпохи сессии, отзываясь при выходе, блокировке или смене заметки.
- **R-04.** При уходе приложения в фон (`LOCKING`) сессия должна мгновенно прекращать выдачу данных и отклонять новые критические операции, а для несохраненного текста открытого редактора запускать ровно одну попытку фонового flush через `BackgroundSavePermit` с жестким таймаутом `1500` мс, после чего отзывать permit, инкрементировать `sessionEpoch` и переходить в заблокированное состояние.
- **R-05.** Покрыть реализованные компоненты модульными и интеграционными тестами.

## 5. Технические ограничения и контракты
- Строго соблюдать сигнатуры и классы видимости из `APP_CONTRACTS.md` (`ProtectedActionToken`, `ProtectedEditLease`, `AccessGate`, `BackgroundSavePermit`, `PendingBodySave`, `BackgroundBodySaver`).
- Не логировать токены, lease, permits и пользовательский текст.

## 6. Критерии приёмки
- [ ] **AC-01 (R-01, R-02).** `AccessGate` и `SessionManager` выдают одноразовые `ProtectedActionToken` со сроком жизни до 30 секунд, которые корректно проверяются и уничтожаются при потреблении или смене эпохи.
- [ ] **AC-02 (R-03).** `ProtectedEditLease` защищает операции редактирования и вложений, отзываясь при блокировке или смене заметки.
- [ ] **AC-03 (R-04).** Переход в фон (`LOCKING`) блокирует новые операции и корректно управляет фоновым flush по `BackgroundSavePermit` в пределах 1500 мс.
- [ ] **AC-04 (R-05).** Все юнит- и instrumented-тесты сессий и блокировок проходят успешно.

## 7. Проверка результата
**Автоматические проверки:**
- Сборка и прогон тестов через Gradle Wrapper:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  .\gradlew.bat :app:connectedDebugAndroidTest
  ```