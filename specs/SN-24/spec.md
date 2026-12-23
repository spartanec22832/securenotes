# SN-24 — Compose navigation, список и экран заметки

## 1. Цель

Заменить демонстрационные экраны SN-14 на рабочую навигацию: список заметок и экран заметки (просмотр/создание обычной заметки) с empty- и error-состояниями. UI получает данные только через Use Cases / ViewModel, без прямого доступа к DAO и `:crypto`.

## 2. Источники и предпосылки

- **Jira:** SN-24 (Compose navigation, список и экран заметки).
- **Эпик:** SN-8 — UI и Markdown.
- **Предшествующие задачи:** SN-14 (AppContainer и каркас навигации); доменная часть SN-17–SN-21 (Room, OrdinaryNoteUseCases, protected body).
- **Технические документы:**
    - [ARCHITECTURE.md](../../docs/architecture/ARCHITECTURE.md) — feature/notes, слои UI → ViewModel → Use Case.
    - [APP_CONTRACTS.md](../../docs/architecture/APP_CONTRACTS.md) — NoteSummary, CreateNoteInput, OrdinaryNoteUseCases, AppResult.
    - [AGENTS.md](../../AGENTS.md) — границы изменений и security.
- **Исходное состояние:** `SecureNotesApp` содержит demo-маршруты home / navigation-demo; `AppContainer` предоставляет `ordinaryNoteUseCases`; feature-пакеты notes ещё не созданы.

## 3. Границы задачи

### Входит

- Маршруты списка и экрана заметки (существующая / новая).
- Список заметок через `OrdinaryNoteUseCases.observeSummaries()`.
- Empty state (нет заметок) и error state (сбой загрузки / операции).
- Создание обычной заметки через `create`.
- Просмотр тела обычной заметки через `loadBody`.
- Отображение protected-заметок в списке по метаданным; на экране детали — индикатор защиты **без** расшифровки тела (открытие protected — SN-28).
- Замена demo-экранов SN-14 на рабочий NavHost.

### Не входит

- Markdown-редактор и preview (SN-25).
- Автосохранение (SN-26).
- UI категорий, избранного, поиска (SN-27).
- Reauth и открытие protected body (SN-28).
- Вложения (SN-29).
- Полноценный PIN/unlock UI (SN-30+).
- Изменение Room-схемы, `:crypto`, публичных контрактов domain.

## 4. Требования

- **R-01.** NavHost стартует со списка заметок; есть переход к экрану заметки по id и возврат назад.
- **R-02.** Список строится из `Flow<List<NoteSummary>>` через Use Case / ViewModel; UI не обращается к DAO, Repository напрямую и к `:crypto`.
- **R-03.** При пустом списке показывается empty state; при ошибке операции — error state с возможностью повтора или понятным сообщением.
- **R-04.** Создание обычной заметки выполняется через `OrdinaryNoteUseCases.create`; после успеха открывается экран этой заметки.
- **R-05.** Для ordinary-заметки экран показывает title и body (plain text); для protected — title/метаданные и сообщение о необходимости повторной аутентификации, без decrypt.
- **R-06.** Демо-маршруты SN-14 удаляются или больше не являются startDestination.

## 5. Технические ограничения и контракты

- Слой: UI (Compose) → ViewModel → `OrdinaryNoteUseCases` / контракты из `APP_CONTRACTS.md`.
- `AppContainer` — единственная точка DI; ViewModel получает зависимости через factory, не через глобальные синглтоны вне Application.
- Не логировать содержимое заметок, PIN, ключи.
- Не вызывать `ProtectedNoteUseCases.open` и не обходить SessionManager.
- Минимальные изменения; без новых DI-фреймворков и без расширения публичных API domain.

## 6. Критерии приёмки

- [ ] **AC-01 (R-01, R-06).** Приложение открывается на списке заметок; demo-home больше не startDestination.
- [ ] **AC-02 (R-02, R-03).** Пустая БД → empty state; при наличии заметок — список title / badges (protected, favorite).
- [ ] **AC-03 (R-04).** Создание ordinary-заметки добавляет её в список и открывает detail.
- [ ] **AC-04 (R-05).** Ordinary detail показывает body; protected detail не показывает plaintext body.
- [ ] **AC-05 (R-02).** В UI-коде нет импортов DAO / Room / `:crypto` API.
- [ ] **AC-06.** `:app:assembleDebug` проходит успешно.

## 7. Проверка результата

**Автоматические проверки:**

```powershell
.\gradlew.bat :app:assembleDebug