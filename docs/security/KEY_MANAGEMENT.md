# Android Keystore — управление мастер-ключом Secure Notes

Публичный контракт управления ключом определён в `CRYPTO_API.md`. AES-ключ не требует аппаратного подтверждения каждого использования.

## 1. Одна версия ключа на vault

| Параметр | Значение |
|---|---|
| Algorithm | `AES`, 256 бит |
| Mode | `GCM`, без padding |
| Alias | `secure_notes_master_v1` внутри `:crypto` |
| Key version | `1`, в SNNB/SNCF |
| Android Keystore provider | `AndroidKeyStore` |
| Purposes | `ENCRYPTION` + `DECRYPTION` |
| Randomized encryption | `true` |
| `userAuthenticationRequired` | `false` |
| Предпочтение | StrongBox, затем доступный TEE, затем software-backed Keystore |
| Key export | Запрещён: никакого raw key в app/Room/DataStore/логах |

Защищённые note/attachment payload используют один и тот же мастер-ключ, но **каждая операция GCM получает новый IV**, а AAD жёстко привязывает данные к `noteId`/`attachmentId`. Не переиспользовать IV. При decrypt брать IV **только из envelope** и передавать его в `GCMParameterSpec`.

## 2. `initializeNewVault()` — только новая установка

Вызывать исключительно из `:app` после принятого PIN и durable маркера `PROVISIONING`, когда проверено отсутствие предыдущих пользовательских данных. Сама `:crypto` не знает об этом marker и никогда не имеет прямого доступа к Room.

1. Открыть `KeyStore.getInstance("AndroidKeyStore")`, загрузить хранилище.
2. Проверить существование alias. Если alias существует — **не заменять его**; выполнить инспекцию и вернуть существующий `KeyState` (идемпотентное поведение).
3. Если alias отсутствует и вызов явно разрешён новым vault — сформировать `KeyGenParameterSpec` с AES/GCM/NoPadding/256 и randomized encryption.
4. На API 28+ при доступной StrongBox использовать `setIsStrongBoxBacked(true)`; обрабатывать `StrongBoxUnavailableException` и другие документированные ошибки, после которых допустим обычный Keystore.
5. Если StrongBox не создана — повторить **без** StrongBox, но не выдавать software-ключ за hardware-backed.
6. Выполнить `inspectExisting()`, записать **только** `keyVersion`, `protectionLevel` в результат. При отказе не записывать ложный READY marker.

**Гонка:** создание одного alias сериализовать внутри AndroidKeyManager. В новом vault допустимо вернуть уже существующий alias без перегенерации; при состояниях `READY + missing key` вызывающий код **не** вызывает `initializeNewVault()`.

## 3. `inspectExisting()` и `decrypt()`

`inspectExisting()` исключительно читает alias и параметры; при отсутствии — `CryptoError.KEY_MISSING`, **никаких** новых KeyGenerator. При `decrypt` сначала прочитать и проверить `keyVersion` заголовка; затем получить именно существующий alias и проверить GCM/tag/AAD. Незнакомая версия → `UNSUPPORTED_VERSION`, а не создание v1 под видом пропавшего старого ключа.

Различать:

- `KEY_MISSING`: нужного alias объективно нет.
- `KEY_UNAVAILABLE`: alias существует, но Android Keystore не выполняет запрос или временно недоступен.
- `INTEGRITY_CHECK_FAILED`: ключ был использован, но tag/AAD не сошёлся; не путать с неправильным PIN.
- `INVALID_PAYLOAD`/`UNSUPPORTED_VERSION`: неприемлемый формат или версия контейнера.

При `KEY_MISSING` приложение **не удаляет** ciphertext; после PIN/биометрии ordinary заметки доступны без удаления зашифрованных данных.

## 4. Аппаратный уровень защиты

`KeyInfo` по выбранному alias:

| Устройство/API | Проверка | Как отразить |
|---|---|---|
| API 31+ | `KeyInfo.securityLevel` | StrongBox/TrustedEnvironment/Software/Unknown |
| API 26–30 | Поддерживаемый `KeyInfo.isInsideSecureHardware` | аппаратная защита обнаружена, но уровень StrongBox/TEE может быть неоднозначен — при невозможности доказательства конкретного типа вернуть `UNKNOWN` |
| Keystore ошибку проверки | Не подменять догадкой | `UNKNOWN` или `KEY_UNAVAILABLE` согласно контракту |

На Android 12+ точный уровень можно определить через `KeyInfo.getSecurityLevel()`. На старых устройствах осторожно трактовать `isInsideSecureHardware`, не приписывать конкретный TEE без надёжной проверки. Для истинной проверки аппаратного уровня нужны соответствующие физические устройства; эмулятор не подтверждает наличие StrongBox.

`CryptoFactory.create(context.applicationContext)` не создаёт ключ и не раскрывает alias. Реальный уровень проверяется только после получения существующего ключа.

## 5. AES-GCM и IV

- Для encrypt: новый экземпляр `Cipher.getInstance("AES/GCM/NoPadding")`, `init(ENCRYPT_MODE, key)` **без вручную заданного IV**, `cipher.iv` должен быть ровно 12 байт для формата v1. При другом размере — безопасный отказ без записи несовместимого payload.
- До `doFinal()` ввести правильный AAD: для SNNB — домен/заголовок/noteId, для каждого SNCF DATA/FINAL — домен/заголовок/UUID/метаданные/FINAL digest, строго по [ENCRYPTED_FORMAT.md](../crypto/ENCRYPTED_FORMAT.md).
- Для decrypt: строго распарсить magic/version/length/IV, `Cipher.init(DECRYPT_MODE, key, GCMParameterSpec(128, iv))`, затем `updateAAD` и `doFinal`. На `AEADBadTagException` не возвращать plaintext.
- Тексты шифруются как UTF-8 в `:app`; `:crypto` видит `ByteArray`/`InputStream`, не Markdown.
- Запрет публичного export key / кастомного IV в производственном API. Тестовые фиксированные ключи/IV допустимы только внутри JVM unit-тестов на выделенном engine.

## 6. Смена/утрата ключа и несовместимость данных

- Утеря alias после READY — статус `DEGRADED` на стороне `:app` и `KEY_MISSING` на стороне `:crypto`, не генерация нового ключа.
- При отсутствии ключа старые ciphertext остаются и отображаются как недоступные, пока пользователь отдельно не выполнит не входящую в MVP процедуру очистки/восстановления.
- Нельзя сделать secure notes доступными после reinstall, переноса через backup, удаления приложения без отдельной стратегии экспорта/переноса ключа (в MVP её нет).
- При обновлении формата v1→v2 потребуются поддержка чтения старой версии, keyVersion и отдельный миграционный план. **Не** менять AAD/serialized byte layout версии v1 после первой сохранённой записи.
- При очень редком полном переполнении/пересечении пространства случайных IV риск GCM связан с уникальностью IV; не подменять генератор кастомным счётчиком без новой спецификации.

## 7. Правила ошибок и логирования

`AndroidKeyManager` переводит платформенные исключения в `CryptoResult.Err(code)` по [CRYPTO_API.md](../crypto/CRYPTO_API.md). Не логировать keys, PIN, plaintext, raw ciphertext, stack traces содержащие чувствительные поля. Разрешены безопасные статусы `KEY_MISSING`, `UNSUPPORTED_VERSION`, `IO_ERROR` в диагностике без пользовательских данных. Нельзя маскировать GCM integrity failure как успешное пустое содержимое.

## 8. Тестовые случаи

| ID | Проверка | Ожидаемо |
|---|---|---|
| KM-01 | Новый vault, генерация ключа | `inspectExisting()` возвращает `KeyState` |
| KM-02 | Повтор `initializeNewVault()` при существующем alias | Тот же ключ; старый payload расшифровывается |
| KM-03 | Удалён **тестовый** alias; decrypt | `KEY_MISSING`, никаких новых aliases |
| KM-04 | StrongBox доступен | Возвращён реально подтверждённый уровень |
| KM-05 | StrongBox недоступен | Fallback без ложной аппаратной маркировки |
| KM-06 | Два разных encrypt одинакового plaintext/context | Отличающиеся IV и контейнеры, оба decrypt работают |
| KM-07 | Неверный noteId/AAD/tag | `INTEGRITY_CHECK_FAILED` |
| KM-08 | Перезапуск процесса с существующим ключом | Старый payload расшифровывается |
| KM-09 | KeyVersion неизвестна | `UNSUPPORTED_VERSION` без замены ключа |
| KM-10 | API 26, 28, 31+ | Корректная поддержка/необоснованная аппаратная классификация отсутствует |

Все разрушительные тесты запускаются **только на тестовом alias**. `secure_notes_master_v1` нельзя удалять инструментальными тестами на устройстве с пользовательскими данными.

## 9. Технические источники

- [Android KeyGenParameterSpec.Builder](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder)
- [Android KeyInfo](https://developer.android.com/reference/android/security/keystore/KeyInfo)
- [Android Keystore](https://developer.android.com/privacy-and-security/keystore)
