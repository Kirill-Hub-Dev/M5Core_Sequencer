# M5Core2 Sequencer — Android-приложение (`Android App v1.1.2`)

Мобильное приложение для Android (**Kotlin**, Material 3, Foreground Service) для управления программами контроллера **M5Stack Core2** (`Firmware v4.32–v4.36+`) с каталогом в **Firebase Cloud Storage**.

## Что нового в `Android App v1.1.2` (устранение пауз между кусками при передаче)

- **Одноразовое разрешение IPv4 и кэширование Wi-Fi `Network` на всю сессию (`NetworkUtils.kt`):**
  - Имя `m5sequencer.local` разрешается в числовой IPv4 один раз перед `POST /api/upload/start`, а не на каждом 1 МБ куске — это полностью убирает паузы ~1 с на mDNS-резолвинг и периодические таймауты `UnknownHostException` (4–8 с), вызывавшие лишние `GET /api/upload/status`.
- **Двойная буферизация и асинхронный предчитатель (`ProgramTransferService.kt`):**
  - Файл открывается один раз (`RandomAccessFile`), а следующий 1 МБ читается в фоне (`async(Dispatchers.IO)`) во второй буфер, пока текущий 1 МБ уходит по сети. После ответа `200 OK` от `PUT /api/upload/chunk` следующий кусок отправляется мгновенно без дисковой задержки.
- **HTTP/1.1 Keep-Alive (`ControllerApiClient.kt`):**
  - Убран принудительный `Connection: close` и `conn.disconnect()` после успешных кусков (если контроллер поддерживает keep-alive, TCP-сокет переиспользуется; если контроллер шлёт `Connection: close`, клиент закрывает его штатно).
- **Чистая работа `/api/upload/status`:**
  - Запрашивается строго после реального сетевого сбоя в полёте или обрыва Wi-Fi (никакого таймера во время передачи; при отказе до отправки байтов выполняется быстрый повтор без лишней задержки).

## Как собрать APK на GitHub

1. Загрузите содержимое распакованной папки `M5Core2_Sequencer_Android` поверх файлов в корне репозитория на GitHub и нажмите **Commit changes**.
2. Перейдите во вкладку **Actions** → дождитесь зелёной галочки у **Build Android APK** → скачайте `M5Core2-Sequencer-Android-APK` в блоке **Artifacts**.
