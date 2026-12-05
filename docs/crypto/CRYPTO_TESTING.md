# План проверки криптографической библиотеки

## Команды (после создания модуля)

```powershell
.\gradlew.bat :crypto:testDebugUnitTest
.\gradlew.bat :crypto:connectedDebugAndroidTest
.\gradlew.bat :app:assembleDebug
```

JVM unit-тесты запускаются с тестовым software AES-ключом без обращения к реальному Keystore. Instrumented-тесты используют **свой тестовый alias**, не `secure_notes_master_v1`, и проверяют реальный AndroidKeyStore. Заявления об аппаратной защите по эмулятору запрещены.

Для защищённых вложений round-trip и проверка целостности выполняются внутренним декодером и публичной **узкой** операцией `decryptForUnprotect` в тестовом приватном staging. Оба варианта должны полностью проверить DATA, SHA-256 FINAL и EOF. Это не preview/export API; после теста staging удаляется.

## Unit-тесты AES-GCM / codec

| ID | Проверка | Ожидаемый результат |
|---|---|---|
| U-01 | Note UTF-8/Markdown round trip | Байты исходного UTF-8 совпадают |
| U-02 | Note пустой plaintext | Декодируется пустой plaintext; tag присутствует |
| U-03 | Две операции с одинаковым текстом | Разные IV; ciphertext обычно отличается |
| U-04 | Смена `noteId` | Отказ целостности |
| U-05 | Порча tag/ciphertext | `INTEGRITY_CHECK_FAILED`; нет частичного plaintext |
| U-06 | Порча magic/version/keyVersion | `INVALID_PAYLOAD` либо `UNSUPPORTED_VERSION` |
| U-07 | Envelope короче минимального | `INVALID_PAYLOAD` |
| U-08 | Empty file round trip | Файл 0 байт, есть FINAL |
| U-09 | File sizes 1, 1 MiB, 1 MiB+1, 50 MB | Round trip и размер совпадают |
| U-10 | File 50 000 001 байт | `SIZE_LIMIT_EXCEEDED`, staging удалён |
| U-11 | Потерян/подменён DATA frame | Decrypt Err, plaintext не опубликован |
| U-12 | Потерян/подменён FINAL frame | Decrypt Err, plaintext не опубликован |
| U-13 | Чужие noteId/attachmentId | Decrypt Err |
| U-14 | Трейлинг после FINAL | `INVALID_PAYLOAD` |
| U-15 | IO exception в input / output | `IO_ERROR`, staging удалён |
| U-16 | Oversized frame length | Отказ до выделения чрезмерного буфера |
| U-17 | Последовательности пропущены/дублированы | Отказ; кадры не собираются произвольно |
| U-18 | Границы AAD, 16-байтовые UUID, big-endian | Тестируемое идентичное кодирование |
| U-19 | Смешать валидные DATA из двух зашифрованных версий того же attachmentId, одинакового размера | Ошибка проверки FINAL digest, staging удалён |
| U-20 | protected→ordinary, несколько файлов, повреждён один | Все исходные файлы остались доступны, смена статуса отклонена |
| U-21 | `decryptForUnprotect`: ошибка на любом DATA/FINAL/EOF | Нет успешного receipt; private plaintext staging удалён |

## Android instrumented-тесты

| ID | Проверка | Ожидаемый результат |
|---|---|---|
| A-01 | Создание тестового AES-ключа AndroidKeyStore | Успех при поддержке алгоритма |
| A-02 | Запуск шифрования/дешифрования с KeyStore | Round trip |
| A-03 | Повторное создание CryptoFactory | Ключ найден без регенерации |
| A-04 | Удалён ожидаемый alias | `KEY_MISSING`, ключ не создаётся |
| A-05 | KeyInfo / software/TEE/StrongBox | Классификация соответствует реальному SecurityLevel |
| A-06 | Сбой попытки StrongBox | Контролируемый fallback; не подменять software-key вне Keystore |
| A-07 | API 26 и современный API | Сборка и криптооперации работают |
| A-08 | Сбой во время шифрования файла | Отказ; staging убран; готовый файл не изменён |

## Интеграционные тесты в :app

- **Изначально protected:** тело отсутствует в `plainContent` и его содержимое не сохраняется в открытом виде в актуальных данных/индексах Room. **Ранее ordinary→protected:** проверять активную запись, отсутствие новых plaintext-копий в приложении и `plainContent=NULL`, но не требовать физического исчезновения исторических следов SQLite/WAL/flash.
- Защищённое вложение на диске не начинается с исходного содержимого, и round trip совпадает.
- Удаление заметки удаляет метаданные и файлы (с cleanup после сбоя); после обрыва file/Room commit выполняется reconciliation по ссылкам Room без отдельной таблицы журнала.
- При уходе в фон UI сразу очищает protected state и SessionManager входит в `LOCKING`. Ожидающий body-autosave запускается без debounce по одному внутреннему permit; после успеха, ошибки или таймаута 1 500 мс наступает `LOCKED` и необходима новая аутентификация.
- При отсутствии ключа старый ciphertext не затрагивается, **обычные** заметки доступны после PIN/биометрии, а защищённые — нет.
- Отключены cloud backup и device-to-device transfer в пределах возможностей Android/OEM.

## Матрица тестирования устройств

| Среда | Что можно проверить | Чего нельзя заявлять |
|---|---|---|
| JVM | Алгоритм, кодек, ошибки, чанки | Реальное Android Keystore / TEE |
| Эмулятор Android | AndroidKeyStore, instrumented-код, fallback | Аппаратное подтверждение TEE/StrongBox |
| Телефон с TEE | Реальный KeyInfo + encryption/decryption | StrongBox, если отсутствует |
| Телефон со StrongBox | Реальная поддержка и KeyInfo | Ничего о других моделях устройства |

## Критерий Done для Crypto Epic

Все U-01..U-21 проходят, A-01..A-08 проходят в поддерживаемых условиях или имеют явную пометку `N/A` с причиной и log без секретов, документация актуальна, PR прошёл review и merge в `master`. Не выдавать `N/A` за пройденный тест. После реализации добавить тестовые hex-векторы для codec/AAD и зафиксировать среду выполнения.

## Дополнительные интеграционные проверки перед Release

- Crash injection для каждого шага copy-on-write: до завершения staging, после rename, до/после Room commit, до orphan cleanup; старая либо новая полная версия доступна.
- PIN lockout: после пяти ошибок блокируется только PIN на 30 секунд, активная биометрия работает; процесс перезапущен — счётчик остаётся.
- Vault provisioning: сбой до/после записи PROVISIONING, до/после создания ключа и READY не порождает автоматический key reset или потерю данных.
- Реальная биометрия через FragmentActivity-совместимый host; protected delete/disable требует отдельного `ProtectedActionToken`.
- Проверить `AppAccessResult` отдельно от `ProtectedAccessResult`: app unlocked не выдаёт note-bound token; token нельзя использовать повторно, с другим action, noteId или старой sessionEpoch.
- Открытая защищённая заметка с lease: attach/delete вложений допускаются без нового PIN; закрытие/lock/смена заметки прекращают доступ. Удаление самой заметки и отключение защиты требуют новую reauth.
- Метаданные protected (`title`, `isFavorite`, `categoryId`) меняются без decrypt и reauth после обычного входа; `revision/updatedAt` возрастают; body-encryptedBytes до и после побайтово одинаковы.
- Race: metadata edit, category delete и attach/delete изменяют revision; старый body autosave отвергается с CONFLICT; безопасный retry не теряет пользовательский текст и не затирает метаданные.
- Принудительный lock во время защищённого attach и во время многофайлового `DISABLE_PROTECTION` до Room commit: staging удаляется, исходные файлы доступны, сессия становится LOCKED; после commit полные данные остаются читаемы после новой аутентификации.
- Фоновый autosave: dirty protected/ordinary body во время debounce получает одну финальную попытку, UI немедленно скрыт; тесты success, `CONFLICT`, Keystore error, timeout до checkpoint, late IO без полномочий, ранее допущенный Room commit и process kill. Текст не появляется в `toString()` моделей или логах.
- Room schema v1: direct DAO и сценарии Repository не допускают `isProtected/plainContent/encryptedContent` в некорректной комбинации; FK/category delete/CAS проверяются инструментальными тестами.
- Тест совместимости конкретного SNNB/SNCF v1 codec по golden vectors должен быть в PR реализации, прежде чем сохранять пользовательские ciphertext.
