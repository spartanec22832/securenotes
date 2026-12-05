# Внутренняя архитектура `:crypto`

## 1. Пакеты и зависимости

```text
crypto/src/main/java/com/sfedu/securenotes/crypto/
├── api/                      # публичные интерфейсы, результаты, контексты
└── internal/
    ├── AndroidKeyManager.kt   # Keystore alias, генерация, инспекция
    ├── AesGcmEngine.kt       # Cipher.init, updateAAD, doFinal
    ├── NoteEnvelopeCodec.kt  # SNNB v1, строгая сериализация
    ├── FileFrameCodec.kt     # SNCF v1, chunking, final digest
    ├── AndroidNoteCrypto.kt  # NoteCryptoService
    ├── AndroidFileCrypto.kt  # AttachmentCryptoService
    └── CryptoExceptionMap.kt # ограниченный mapping исключений
```

Никаких imports из `:app`, Room, Compose, Activity или UI. `KeyManager` никогда не отдаёт ключи наружу. `CryptoFactory.create(applicationContext)` строит Android реализацию и использует production alias. Для unit-тестов `AesGcmEngine` получает тестовый JCA `SecretKey`; для instrumented тестов — **тестовый alias**, изолированный от `secure_notes_master_v1`, через internal/test-only фабрику. Продакшн alias тесты никогда не удаляют.

## 2. KeyManager

- При создании: сначала проверить поддержку StrongBox; запросить аппаратную защиту, если доступна; при отказе попытаться обычный Android Keystore; после создания проверить фактический `KeyInfo`.
- При обычном открытии и decrypt: вызвать только поиск существующего alias. Если alias отсутствует, `KEY_MISSING`; **никакой regenerate**.
- На API 31+ определять `KeyInfo.securityLevel`, на старых API использовать поддерживаемую проверку и консервативный `UNKNOWN` при неоднозначности. Не обещать аппаратную защиту по одному лишь факту AndroidKeyStore.
- AES 256, GCM, NoPadding, ENCRYPT/DECRYPT, randomized encryption required. Параметр `userAuthenticationRequired=false`: проверка PIN и биометрии выполняется в `:app`, без аппаратной привязки каждого AES-вызова.

## 3. Crypto engine и note codec

- Cipher для каждого encrypt и DATA/FINAL кадра создаётся и инициализируется заново. IV получает от `Cipher` после `init(ENCRYPT_MODE)`.
- Декодер проверяет `magic`, `formatVersion`, `keyVersion`, минимальный размер и предельные размеры до выделения больших буферов.
- `NoteCryptoService` принимает `ByteArray`, кодировку UTF-8 выполняет вызывающая сторона. AAD включает домен + header + 16-байтовый UUID; `noteId` в payload не дублируется.
- По ошибке GCM не выдавать никаких проверяемых данных вызывающему коду; `AEADBadTagException` преобразуется в `INTEGRITY_CHECK_FAILED`.

## 4. File codec: потоковая запись и проверка

1. Вычитывать InputStream блоками до 1 048 576 байт, не доверяя `available()`, `length` и `read()` на одном вызове. Считать реально прочитанные байты, отвергать 50 000 001+.
2. Каждый DATA: отдельный `Cipher.init`/IV, AAD фиксированных полей, `doFinal()` целого блока (до ~1 MiB), запись заголовка кадра/IV/ciphertextAndTag.
3. **Одновременно** поддерживать потоковый SHA-256 по точным байтам сериализованных DATA-кадров в их порядке, включая frame metadata, IV и ciphertextAndTag.
4. FINAL: AES-GCM encrypt пустого plaintext с AAD, включающим домен, file header, stable UUID, count, total plaintext bytes и **32-байтовый DATA digest**. Успех только после полной записи, sync и закрытия; при ошибке staging очищается.
5. Проверяющий декодер отвергает неверные frameType/sequence/length/IV/tag, пересчитывает DATA digest, проверяет FINAL-tag с digest и EOF до возврата `Ok`.
6. **`decryptForUnprotect`** создаёт новый приватный staging-файл без опубликования; проверка и запись могут идти последовательно по проверенным DATA-кадрам, но `Ok` возвращается **только после проверки FINAL и EOF**. При любой ошибке staging закрывается и удаляется. Только `:app` после reauth вправе запускать эту операцию для снятия защиты. Никаких функций `preview`/`export`.
7. Чтобы отклонить файл, где каждый DATA-кадр корректен по отдельности, но кадры взяты из двух разных валидных версий, проверка FINAL обязана включать DATA digest. Это центральный регрессионный тест формата v1.

## 5. Безопасность файловых I/O

- Все 50 MB операции блокирующие: приложение вызывает их только на `Dispatchers.IO`. Реализация должна проверять thread interruption/IO failure и очищать staged output; отмена корутины в `:app` требует explicit cleanup (interrupt сам по себе недостаточен).
- Входной поток открывает и закрывает вызывающая сторона; библиотека **не закрывает** InputStream переданный вызывающей стороной. Выходной staging-файл создаёт, синхронизирует и закрывает библиотека. Не открывать пути, которые уже существуют; запрет overwrite/symlink/outside-private-directory проверяет и caller, и implementation в пределах возможностей API.
- Проверять GCM через явный `Cipher.doFinal()`; `CipherInputStream` не используется как способ верификации тега.
- Открытый staging файл при `decryptForUnprotect` — допустимое **только** временное промежуточное состояние перехода protected→plain; не использовать его для UI или внешнего обмена.

## 6. Ошибки и тестируемость

Mapping: missing alias→`KEY_MISSING`; Keystore failure→`KEY_UNAVAILABLE`; malformed header/length→`INVALID_PAYLOAD`; version→`UNSUPPORTED_VERSION`; bad GCM tag/AAD→`INTEGRITY_CHECK_FAILED`; file read/write→`IO_ERROR`; > limit→`SIZE_LIMIT_EXCEEDED`. Не логировать plaintext, PIN, alias тестового ключа вместе с чувствительными данными или binary dumps. Не скрывать programmer errors без фиксации причины в debug-only telemetry (без секретов).

Тесты: JVM фиксированные software AES keys и заранее рассчитанные test vectors; instrumented AndroidKeyStore с выделенным alias; fault-injection output/input; splice двух версий; пустой файл, 1 MiB, 50 MB и > limit; помехи при закрытии файла; совместимость заголовков и AAD между модулями. Уровень аппаратной защиты проверяется только на реальном подходящем устройстве.
