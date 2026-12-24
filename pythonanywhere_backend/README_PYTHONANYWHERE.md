# MAKADON 0.2.1 — Настройка PythonAnywhere HTTPS Relay

## Честно о WebSocket на PythonAnywhere
Стандартные **WSGI-приложения PythonAnywhere** (Flask/Django на бесплатном и обычных платных тарифах) **не поддерживают нативные постоянные WebSocket-соединения** (`ws://` / `wss://`).

Поэтому backend реализован как **совместимый с PythonAnywhere HTTPS Relay**:
- `POST /api/v1/messages/send` — принимает сообщение, проверяет **Firebase ID Token**, проверяет права доступа (`DIRECT` пара / `GROUP memberIds`), гарантирует уникальность `messageId` внутри транзакции Firestore, записывает сообщение в Firestore (**единственный источник истины**) и мгновенно уведомляет подключённых участников через `EventHub`.
- `GET /api/v1/events/poll?cursor=<n>&timeout=10` — безопасный **HTTPS long-polling** с ограниченным таймаутом (до 20 сек). Если сервер перезапустился или клиент отстал, возвращается `resyncRequired: true`, и Android автоматически догружает пропущенное из Firestore.
- `POST /api/v1/messages/ack` — обновление статусов `DELIVERED`/`READ` получателем с уведомлением отправителя.
- `GET /health` — проверка доступности (`transport: "https-longpoll"`, `websocketSupported: false`).

## 1. Переменные окружения
| Переменная | Назначение |
|---|---|
| `FIREBASE_PROJECT_ID` | ID проекта Firebase (`gen-lang-client-0537330491`) |
| `FIRESTORE_DATABASE_ID` | ID базы Firestore (`ai-studio-android-makadonm-e0e81af2-2a23-408d-8cd8-0cae9fefa2f6`) |
| `FIREBASE_SERVICE_ACCOUNT_PATH` | Путь к приватному Service Account JSON **вне** репозитория (`chmod 600`) |
| `FIREBASE_SERVICE_ACCOUNT_JSON` | Альтернатива пути: JSON-ключ строкой в переменной окружения |
| `ALLOWED_ORIGINS` | Белый список Origin для веб-клиентов (для Android оставить пустым) |
| `LOG_LEVEL` | Уровень логов (`INFO` / `WARNING`) |

> **Важно:** никогда не помещайте Firebase Service Account Private Key в APK, `strings.xml`, `BuildConfig` или публичный Git-репозиторий.

## 2. Пошаговый деплой на PythonAnywhere
1. Откройте **Consoles → Bash** и создайте каталог проекта:
   ```bash
   mkdir -p ~/makadon_relay ~/private
   ```
2. Загрузите файлы из папки `pythonanywhere_backend/` (`app.py`, `requirements.txt`) в `~/makadon_relay`.
3. В Firebase Console (**Project Settings → Service Accounts → Generate new private key**) скачайте JSON-ключ и загрузите его в `~/private/firebase-sa.json`, затем ограничьте права:
   ```bash
   chmod 600 ~/private/firebase-sa.json
   ```
4. Создайте virtualenv и установите зависимости:
   ```bash
   mkvirtualenv --python=/usr/bin/python3.11 makadon-venv
   pip install -r ~/makadon_relay/requirements.txt
   ```
5. Вкладка **Web → Add a new web app → Manual configuration → Python 3.11**:
   - **Virtualenv:** `/home/YOUR_USERNAME/.virtualenvs/makadon-venv`
   - **WSGI configuration file:** вставьте содержимое `wsgi_example.py`, заменив `YOUR_USERNAME`.
6. Нажмите **Reload** и проверьте:
   ```bash
   curl -s https://YOUR_USERNAME.pythonanywhere.com/health
   ```
   Ожидается: `"status":"ok"`, `"transport":"https-longpoll"`, `"websocketSupported":false`, `"firestoreConfigured":true`.

## 3. Подключение Android-клиента MAKADON 0.2.1
1. Откройте приложение **Makadon → Settings → Message Relay (PythonAnywhere)**.
2. Введите HTTPS URL вашего сервера (например, `https://YOUR_USERNAME.pythonanywhere.com`).
3. Нажмите **Save & Test** — клиент выполнит запрос `GET /health`.
4. Включите переключатель **Use PythonAnywhere Relay**.
5. При сбое/отключении сервера Android автоматически переключается на прямую отправку и синхронизацию с **Firestore** с тем же `messageId` (дубликаты исключены). При отказе сервера по правам/авторизации (`401`/`403`) обхода нет — сообщение помечается как `Failed`.

## 4. Известные ограничения бесплатного тарифа PythonAnywhere
- Ограниченное число одновременных HTTP-воркеров (один активный long-poll занимает поток до 10–20 сек).
- При нескольких воркерах память `EventHub` не разделяется между процессами — гарантированную доставку между воркерами обеспечивает Firestore.
- При простое или лимитах CPU запросы могут отвечать медленнее или с `502`/`504`; Android автоматически переподключается и синхронизируется с Firestore.
- Исходящий интернет на бесплатном тарифе ограничен белым списком (для `*.googleapis.com` проверьте актуальный whitelist PythonAnywhere для вашей учётной записи — **на некоторых Free-аккаунтах доступ к `firebase-admin` / Firestore gRPC может быть ограничен**).
- Бесплатные сайты требуют ручного продления каждые 3 месяца.

## 5. Локальный запуск тестов backend
```bash
python3 -m unittest pythonanywhere_backend/test_backend.py -v
```
