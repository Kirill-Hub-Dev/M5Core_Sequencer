# M5Core2 Sequencer — Android-приложение (`Android App v1.1.1`)

Мобильное приложение для Android (**Kotlin**, Material 3, Foreground Service) для управления программами контроллера **M5Stack Core2** (`Firmware v4.32+`) с каталогом в **Firebase Cloud Storage**.

## Что нового в `Android App v1.1.1`

- **Полное соответствие спецификации контрольных сумм [`CHECKSUM_SPEC_RU.md`](CHECKSUM_SPEC_RU.md) (v1.1):**
  - `FirebaseCatalogClient.kt`: при парсинге `manifest.json` поля `md5Hash` и `pcmSha256` игнорируются, а полный файловый `sha256` нормализуется к нижнему регистру.
  - `Sha256Utils.kt`: удалён устаревший временный fallback на WAV PCM-хэш — выполняется строгая проверка полного файлового `SHA-256` (от байта `0` до `EOF`).
  - `ControllerApiClient.kt`: в `POST /api/install` и `POST /api/upload/start` в `audioFiles[]` передаются строго 3 поля (`fileName`, `size`, `sha256` в нижнем регистре) для экономии 16 КБ буфера контроллера.
  - `ProgramTransferService.kt`: байты файлов передаются в `PUT /api/upload/chunk` как есть без модификации; при HTTP `422` (расхождение SHA-256) смещение сбрасывается в `0`, выполняется один повтор с байта `0`, а при повторной ошибке выводится понятное сообщение.
- **Быстрая установка через телефон по локальной сети (`/api/upload/*`):** Foreground Service (`dataSync`), `WifiLock` + `WakeLock`, привязка сокетов к Wi-Fi сети, докачка по `offset`, запасной переключатель «Контроллер качает сам».

## Как собрать APK на GitHub

1. Загрузите содержимое распакованной папки `M5Core2_Sequencer_Android` (включая `.github/workflows/build-apk.yml`) в корень репозитория на GitHub и нажмите **Commit changes**.
2. Перейдите во вкладку **Actions** → дождитесь зелёной галочки у **Build Android APK** → скачайте `M5Core2-Sequencer-Android-APK` в блоке **Artifacts**.
