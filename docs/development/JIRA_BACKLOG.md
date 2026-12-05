
# Jira Backlog — Secure Notes

## Организация задач

Проект использует иерархию **Epic → Task**. В таблицах указаны ключи Jira: эпики `SN-6`–`SN-12`, задачи `SN-5` и `SN-13`–`SN-48`.

Колонка «Зависит от» содержит ключи задач, которые необходимо завершить перед выполнением текущей задачи. Независимые задачи можно выполнять параллельно. Ответственный — ведущий исполнитель; изменения общих контрактов согласуются с затронутыми участниками.

## Эпики

| ID | Epic | Область |
|---|---|---|
| SN-6 | Архитектура и конфигурация | Проектная документация, модули, каркас и зависимости |
| SN-7 | Заметки и база данных | Room, DAO, Repository, поиск и операции с заметками |
| SN-8 | Интерфейс и Markdown | Compose-экраны, навигация и редактор |
| SN-9 | Аутентификация и блокировка | PIN, биометрия и сессии |
| SN-10 | Криптографическая библиотека | `:crypto`, Keystore, AES-GCM и тесты |
| SN-11 | Вложения | Picker, файловое хранилище, copy-on-write |
| SN-12 | Интеграция и QA | Сквозные сценарии, проверки и релиз |

## Задачи

### Epic SN-6 — Архитектура и конфигурация

| ID | Задача | Ответственный | Зависит от | Критерий готовности |
|---|---|---|---|---|
| SN-5 | Подготовить проектную документацию и первые задачи Jira | №1 | — | Архитектура, модели, публичные контракты и backlog подготовлены; документы включены в репозиторий; backlog и описания первых Jira-задач подготовлены |
| SN-13 | Создать Gradle-модуль `:crypto` и подключить к `:app` | №1 | SN-5 | Модули собираются независимо, зависимость только `:app → :crypto`; входные интерфейсы доступны разработчику криптомодуля |
| SN-14 | Создать AppContainer и каркас навигации | №1 | SN-5 | Приложение запускается; DI-контейнер и базовые точки входа экранов доступны, реализация экранов остаётся в SN-24; хост BiometricPrompt совместим с FragmentActivity |
| SN-15 | Отключить backup + device transfer | №4 | SN-5 | Manifest/rules, проверка поведения на API 26/31+ |
| SN-16 | Проверить Gradle-зависимости и конфигурацию сборки | №1 | SN-5 | Проверены совместимость и актуальность зависимостей, deprecated API оценены; сборка и синхронизация проходят без повторения первичной настройки проекта |

### Epic SN-7 — Заметки и база данных

| ID | Задача | Ответственный | Зависит от | Критерий готовности |
|---|---|---|---|---|
| SN-17 | Схема Room v1 и DAO | №1 | SN-5 | Note/Category/Attachment tables, `revision` CAS, FK, инварианты protected body и [ROOM_IMPLEMENTATION](../architecture/ROOM_IMPLEMENTATION.md), schema v1 tests (migration tests при версии >1) |
| SN-18 | Repository и CRUD обычных заметок | №1 | SN-17 | Создать/редактировать/удалить/прочитать после перезапуска |
| SN-19 | Категории, избранное, сортировка | №1 | SN-18 | CategoryRepository CRUD, favorite, metadata-only update protected без reauth/decrypt, updatedAt/revision, удаление категории |
| SN-20 | Поиск по заголовкам и обычному тексту | №1 | SN-18 | Тест по title/plainContent, без protected plaintext в индексе |
| SN-21 | Подключить protected body к NoteCryptoService | №1 | SN-18,SN-36,SN-32 | В Room открыт title, body зашифрован; доступ через ProtectedActionToken OPEN / ProtectedEditLease; защищённые методы не обходят SessionManager |
| SN-22 | Реализовать переключение защиты заметки и Room commit | №1 | SN-21,SN-42,SN-32 | Use Case координирует Room commit с файлами SN-42; CAS, сессия и recovery проверены; при ошибке сохраняется последняя записанная версия |
| SN-23 | Тесты ограничений поиска защищённых заметок | №1 | SN-20,SN-21 | Title protected ищется; body protected не ищется; decrypt/reauth не вызываются |

### Epic SN-8 — UI и Markdown

| ID | Задача | Ответственный | Зависит от | Критерий готовности |
|---|---|---|---|---|
| SN-24 | Compose navigation, список и экран заметки | №3 | SN-14 | Навигация и пустые/error состояния |
| SN-25 | Редактор Markdown и форматированный просмотр | №3 | SN-24 | Заголовки/списки/выделение/код, переключение режимов |
| SN-26 | Автосохранение 700 мс | №3 | SN-18,SN-25 | Dirty/Saving/Saved/Error; уход в фон сразу скрывает UI и запускает ограниченный финальный body-only flush, без ожидания debounce и без новых операций |
| SN-27 | UI категорий, избранного и поиска | №3 | SN-19,SN-20 | Категории/favorite/search с экрана списка; metadata protected меняется без reauth и decrypt |
| SN-28 | UI Protected note и повторной аутентификации | №3 | SN-32,SN-21 | Protected body не показывается до проверки, editor lease действует до close/lock, delete/unprotect — новая reauth |
| SN-29 | UI прикреплённых файлов | №3 | SN-41,SN-42,SN-32 | Показывает имя/размер/тип; protected attach/delete разрешены по editor lease без второго PIN |

### Epic SN-9 — Аутентификация и блокировка

| ID | Задача | Ответственный | Зависит от | Критерий готовности |
|---|---|---|---|---|
| SN-30 | Первый запуск, 6-значный PIN и его проверка | №4 | SN-5 | Нет plaintext PIN на диске; [AUTHENTICATION_IMPLEMENTATION](../security/AUTHENTICATION_IMPLEMENTATION.md), настройка PIN предшествует provisioning Keystore-ключа |
| SN-31 | Добровольное включение BiometricPrompt после PIN | №4 | SN-30 | Включение только по согласию; отсутствие биометрии не блокирует PIN-вход |
| SN-32 | SessionManager, блокировка в фоне и reauth для защищённых заметок | №4 | SN-30 | Unlocked/Locking/Locked, одноразовые action tokens и editor lease; внутренний BackgroundSavePermit на один body-only flush до 1 500 мс, затем отзыв; системные диалоги отдельно |
| SN-33 | Ограничение попыток PIN и тесты UX безопасности | №4 | SN-30,SN-32 | 5 ошибок → PIN-only lockout 30 секунд; биометрия работает; счётчик устойчив к перезапуску |

### Epic SN-10 — Криптографическая библиотека `:crypto`

| ID | Задача | Ответственный | Зависит от | Критерий готовности |
|---|---|---|---|---|
| SN-34 | Keystore provisioning + KeyInfo + fallback | №2 | SN-13 | Нет auto-create при decrypt, SecurityLevel правдивый; [KEY_MANAGEMENT](../security/KEY_MANAGEMENT.md) |
| SN-35 | Реализовать SNNB v1 codec и AAD | №2 | SN-13 | Формат и отрицательные тесты, версия 1 immutable |
| SN-36 | `NoteCryptoService` AES-GCM | №2 | SN-34,SN-35 | Round-trip, неверный AAD/tag отвергается |
| SN-37 | `AttachmentCryptoService` SNCF chunked AEAD | №2 | SN-34,SN-36 | max 50 MB, SHA-256 DATA digest в AAD FINAL и splice-test, `decryptForUnprotect` для снятия защиты; preview API отсутствует |
| SN-38 | Unit + Android instrumented crypto tests | №2 | SN-36,SN-37 | CRYPTO_TESTING U/A test matrix, documented N/A |
| SN-39 | Документировать фактический API и test vectors | №2 | SN-38 | CRYPTO_API/ENCRYPTED_FORMAT соответствуют реализации |

### Epic SN-11 — Вложения

| ID | Задача | Ответственный | Зависит от | Критерий готовности |
|---|---|---|---|---|
| SN-40 | System file picker, входные ограничения 50 MB | №4 | SN-14 | URI без широких storage permissions, bytes counted |
| SN-41 | Приватное файловое хранилище и метаданные | №4 | SN-17,SN-40 | Обычные файлы сохранены, информация показана, delete работает |
| SN-42 | Реализовать файловое преобразование защищённых вложений | №4 | SN-37,SN-41,SN-32 | Файловый сервис stage/promote/cleanup и `decryptForUnprotect` работают с `:crypto`; protected attach/delete требуют lease; при отзыве доступа до commit staging удаляется |
| SN-43 | Удаление связанных файлов и очистка temp после crash | №4 | SN-42 | Reconciliation orphan без журнала, referenced-файлы не удаляются; parent revision/updatedAt и fault-injection lock-before-commit проверены |

### Epic SN-12 — Интеграция и QA

| ID | Задача | Ответственный | Зависит от | Критерий готовности |
|---|---|---|---|---|
| SN-44 | Сквозной CRUD, Markdown, категории, поиск, offline | №1 | SN-18,SN-19,SN-20,SN-25,SN-26,SN-27 | CRUD, Markdown, категории и поиск проходят сквозные проверки |
| SN-45 | Сквозная Auth + Crypto проверка | №2 | SN-32,SN-38,SN-21,SN-28 | protected не раскрывается без проверки, permission/lease tests, metadata without decrypt, повреждение отклонено; чувствительные модели не выводят markdown в toString/logs |
| SN-46 | Сквозная проверка вложений и 50 MB | №4 | SN-42,SN-43,SN-29 | 0/50 MB/50 MB+1, сбои, revoke во время deprotect, не оставляет открытые temp |
| SN-47 | Проверка backup, lifecycle, потери ключа | №4 | SN-15,SN-32,SN-34,SN-26 | Фон: немедленный hide, один bounded flush, timeout/error/process kill, повторная авторизация; backup и потеря ключа проверены |
| SN-48 | Финальная Release-сборка и отчёт QA | №4 | SN-44,SN-45,SN-46,SN-47,SN-22,SN-23,SN-29,SN-31,SN-33,SN-39,SN-43,SN-16 | Release, smoke tests, выполнены SN-22/SN-23, SN-31/SN-33, SN-39 и все задачи Epic SN-11; проверка зависимостей и перечень ограничений |

## Требования к выполнению задач

- Задача считается выполненной после проверки критериев приёмки, успешной сборки и слияния PR в защищённый `master`.
- Одна задача — одна рабочая ветка с **реальным ключом Jira** (`feat/SN-<номер>-...`, `fix/SN-<номер>-...`); коммиты и PR содержат этот ключ. Пуш напрямую в `master` запрещён.
- Изменения публичных интерфейсов, форматов шифрования и схемы Room сопровождаются соответствующими тестами и обновлением профильной спецификации в том же PR.
- Перед разработкой задачи проверяются её зависимости из таблицы. Для независимой параллельной реализации UI допускаются fake-репозитории, но не использование fake-шифрования с пользовательскими секретами.
