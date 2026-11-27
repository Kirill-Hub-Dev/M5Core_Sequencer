# Техническое задание на обновление прошивки M5Stack Core2 (v4.26 → v4.30+)
**Интеграция с Android-приложением и облачным каталогом Firebase Cloud Storage**

---

## 1. Выбор протокола связи: почему Wi-Fi (HTTP REST + mDNS), а не Bluetooth

Контроллер **M5Stack Core2 v1.3 (ESP32)** имеет общий радиомодуль 2.4 ГГц (Wi-Fi и Bluetooth делят одну антенну) и ограниченный объём внутренней оперативной памяти DRAM (~520 КБ, из которых значительная часть нужна под TLS/mbedTLS буферы для HTTPS-скачивания с Firebase и аудиодвижок).

| Критерий | Wi-Fi (HTTP REST + mDNS) | Bluetooth / BLE |
|---|---|---|
| **Расход внутренней DRAM** | **0 КБ сверх уже нужного Wi-Fi** (Wi-Fi всё равно обязателен для скачивания файлов из Firebase) | **−50…70 КБ DRAM** под стек NimBLE/Bluedroid — высокий риск `OOM` и падения HTTPS TLS-соединения с Firebase |
| **Сосуществование радио** | Полная пропускная способность Wi-Fi при загрузке WAV | Коллизии 2.4 ГГц во время скачивания файлов из интернета |
| **Передача JSON и статусов** | Нативный HTTP JSON любого размера, мгновенный опрос прогресса | Ограничение MTU (20–512 байт), требуется фрагментация пакетов |
| **Разрешения на Android 12–15** | Не требуются разрешения на геолокацию / поиск устройств поблизости | Требуются `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, часто геолокация |
| **Дальность в СПА / доме** | Вся зона покрытия Wi-Fi роутера | Ограничена 5–10 м через влажные стены |

**Итог:** Основной канал управления — **локальный HTTP REST-сервер по Wi-Fi на порту `80`** + автоматическое обнаружение через **mDNS** (`m5sequencer.local`, сервис `_m5seq._tcp`).

> **Первичная настройка Wi-Fi (если сети ещё нет в памяти):** используйте лёгкий **Wi-Fi SoftAP Captive Portal** (точка доступа `M5Sequencer-Setup` с веб-формой ввода SSID/пароля, сохранение в `Preferences`/NVS) — он не тратит память на Bluetooth-стек и отключается сразу после подключения к домашнему роутеру.

---

## 2. Как устроено хранилище Firebase Cloud Storage

Бакет: **`sequencer-69e14.firebasestorage.app`** (правила безопасности: публичное чтение `allow read: if true;`, авторизация контроллеру **не нужна**).

Структура файлов в бакете:
- `manifest.json` — общий каталог программ (читает смартфон)
- `Programs/<fileName>.json` — JSON-сценарий программы
- `Sounds/<track>.wav` — аудиофайлы (44100 Hz, 16-bit PCM WAV)
- `Images/<cover>.jpg|png` — обложка программы
- `stripEvents/effects.json` — каталог световых эффектов с версией

### Критически важно про URL-кодирование Firebase Storage
В Firebase Storage REST API символ слеша `/` внутри имени объекта **обязательно кодируется как `%2F`**, а пробелы — как `%20` (а не `+`). Параметр `?alt=media` обязателен, иначе Firebase вернёт JSON-метаданные вместо самого файла:

- Программа:
  `https://firebasestorage.googleapis.com/v0/b/sequencer-69e14.firebasestorage.app/o/Programs%2Frelax.json?alt=media`
- Аудиофайл:
  `https://firebasestorage.googleapis.com/v0/b/sequencer-69e14.firebasestorage.app/o/Sounds%2Frain.wav?alt=media`
- Обложка:
  `https://firebasestorage.googleapis.com/v0/b/sequencer-69e14.firebasestorage.app/o/Images%2Fcover.jpg?alt=media`
- Библиотека эффектов:
  `https://firebasestorage.googleapis.com/v0/b/sequencer-69e14.firebasestorage.app/o/stripEvents%2Feffects.json?alt=media`

---

## 3. Протокол HTTP API контроллера (порт 80)

Смартфон **не скачивает файлы на себя** — он лишь читает лёгкий `manifest.json` из Firebase и отправляет команды контроллеру по локальному Wi-Fi.

### 3.1. Обнаружение по mDNS
После подключения к Wi-Fi зарегистрируйте mDNS-имя и сервис (выводить текущий IP-адрес также рекомендуется в меню/статус-баре на экране M5Core2 для ручного ввода):
```cpp
#include <ESPmDNS.h>

if (MDNS.begin("m5sequencer")) {
  MDNS.addService("m5seq", "tcp", 80);
}
```

### 3.2. `GET /api/info` — статус устройства и SD-карты
Ответ `200 OK` (`application/json`):
```json
{
  "device": "M5Core2 Sequencer",
  "firmware": "4.30",
  "stripLibraryVersion": "4.26.0",
  "sdFreeMb": 14200,
  "sdTotalMb": 15100
}
```

### 3.3. `GET /api/installed` — список установленных на SD программ
Контроллер сканирует `/Programs/*.json` (игнорируя `active.json`), читает базовые поля каждого файла (`name`, `category`, `description`, `totalDurationSec`, `image`) и возвращает `200 OK`:
```json
{
  "programs": [
    {
      "fileName": "relax.json",
      "name": "Tropical Rain",
      "category": "Relaxation",
      "description": "Soft warm rain with teal lighting",
      "totalDurationSec": 120,
      "image": "tropical.jpg"
    }
  ]
}
```
*(Если в старом JSON нет `category` / `description` / `image`, отдавайте пустые строки `""`.)*

### 3.4. `GET /api/status` — прогресс текущей фоновой операции
Android опрашивает этот endpoint каждые ~1.2 секунды, пока идёт установка или удаление.
Ответ `200 OK`:
```json
{
  "state": "installing",
  "action": "install",
  "fileName": "relax.json",
  "progress": 42,
  "step": "Скачивание Sounds/rain.wav (12.4 / 28.0 МБ)",
  "error": ""
}
```
Допустимые значения `state`:
- `"idle"` — ничего не выполняется
- `"installing"` — идёт загрузка файлов из Firebase на SD
- `"uninstalling"` — идёт удаление файлов с SD
- `"done"` — последняя операция успешно завершена
- `"error"` — произошла ошибка (текст в поле `"error"`)

### 3.5. `POST /api/install` — команда установки программы
Android отправляет JSON:
```json
{
  "fileName": "relax.json",
  "bucket": "sequencer-69e14.firebasestorage.app",
  "baseDownloadUrl": "https://firebasestorage.googleapis.com/v0/b/sequencer-69e14.firebasestorage.app/o/",
  "image": "tropical.jpg",
  "stripLibraryVersion": "4.26.0",
  "audioFiles": [
    {
      "fileName": "rain.wav",
      "sha256": "a3f91c2b...",
      "size": 21168044
    }
  ]
}
```
**Поведение контроллера:**
1. Если уже идёт другая задача (`state == "installing" || state == "uninstalling"`), вернуть `409 Conflict` с `{"error":"Busy"}`.
2. Сохранить параметры задачи, выставить `state = "installing"`, `progress = 1` и **мгновенно вернуть `202 Accepted`** `{"ok":true}` — **не блокировать HTTP-запрос на время скачивания!**
3. Запустить фоновую задачу FreeRTOS (например, стек `12288` байт), которая:
   - **Останавливает текущее воспроизведение секвенсора** и освобождает I2S/SPI от чтения SD, чтобы не было коллизий шины SPI и нехватки RAM для TLS.
   - Убеждается, что на SD существуют папки `/Programs`, `/Sounds`, `/Images`, `/stripEvents`.
   - Скачивает `Programs/<fileName>` во временный файл `/Programs/<fileName>.tmp` и переименовывает в `/Programs/<fileName>`.
   - Для каждого файла из `audioFiles` (а если массив пуст — берёт уникальные `track` из скачанного JSON):
     - Проверяет, есть ли уже `/Sounds/<fileName>` на SD **и совпадает ли его размер `file.size() == expectedSize`** (если совпадает — пропускает скачивание, экономит трафик и время!).
     - Если файла нет или размер отличается — скачивает потоково в `/Sounds/<fileName>.tmp` чанками по 4–8 КБ, обновляя `progress` и `step`, после успешного окончания удаляет старый и делает `SD.rename(tmp, final)`.
   - Если указано поле `image` и файла `/Images/<image>` нет на SD — скачивает обложку.
   - При желании синхронизирует `/stripEvents/effects.json`.
   - Запускает пересканирование списка программ в интерфейсе контроллера (`scanPrograms()`).
   - Выставляет `state = "done"`, `progress = 100`. При любой сетевой ошибке удаляет недокачанный `.tmp`, выставляет `state = "error"` и записывает причину в `error`.

### 3.6. `POST /api/uninstall` — команда удаления программы
Android отправляет JSON:
```json
{
  "fileName": "relax.json",
  "cleanupAssets": true
}
```
**Поведение контроллера:**
1. Если удаляемая программа сейчас играет — остановить воспроизведение.
2. Защита пути: проверить, что `fileName` не содержит `..`, `/` или `\`, и заканчивается на `.json`.
3. Перед удалением прочитать из `/Programs/<fileName>` список его `audioEvents[].track` и `image`.
4. Удалить `/Programs/<fileName>`.
5. Если `cleanupAssets == true`:
   - Просканировать все **оставшиеся** `.json` в `/Programs/` и собрать множество всех используемых `track` и `image`.
   - Удалить из `/Sounds/` и `/Images/` только те файлы удалённой программы, которых **нет** в оставшихся программах.
6. Вызвать `scanPrograms()` для обновления UI контроллера и выставить `state = "done"`, `progress = 100`.
7. Вернуть `200 OK` `{"ok":true}`.

---

## 4. Критически важные технические детали реализации на ESP32 (M5Core2)

1. **Изоляция шины SPI и пауза аудио на время записи SD:**
   На M5Core2 дисплей и SD-карта сидят на одной шине SPI. Пока идёт потоковая запись WAV из Wi-Fi на SD-карту, поставьте аудиодвижок на стоп, а на экране M5Core2 рисуйте статус загрузки не чаще 2–3 раз в секунду (с защитой доступа к SPI, если UI и задача скачивания на разных ядрах).
2. **Потоковая запись чанками (без загрузки файла в RAM):**
   Никогда не вызывайте `http.getString()` для WAV-файлов! Читайте поток через `WiFiClient* stream = http.getStreamPtr()` в статический буфер `uint8_t buf[4096]` и сразу пишите в `File f = SD.open(tmpPath, FILE_WRITE)`.
3. **Атомарность через `.tmp`:**
   Всегда скачивайте в `*.tmp`. Только после того, как получены все байты (`written == contentLength` или `contentLength < 0 && !connected`), закрывайте файл, удаляйте старый (если был) и выполняйте `SD.rename(tmpPath, finalPath)`. Это гарантирует, что обрыв Wi-Fi не оставит битый WAV на SD-карте.
4. **TLS и сертификаты для Firebase:**
   Используйте `WiFiClientSecure`. Для быстрого старта допустимо `client.setInsecure()`, но в продакшне лучше вшить корневой сертификат **GTS Root R1** (Google Trust Services) через `client.setCACert(...)`.
5. **Память под HTTPS + ArduinoJson:**
   - TLS-соединение на ESP32 требует ~35–45 КБ свободного непрерывного блока internal DRAM. Если в прошивке включён Bluetooth, **отключите BT полностью** (`btStop()` / не подключайте Bluetooth-библиотеки), иначе `WiFiClientSecure` будет падать с ошибкой выделения памяти.
   - Для `GET /api/installed` используйте `ArduinoJson` фильтрацию (`DeserializationOption::Filter`), чтобы при сканировании папки `/Programs` читать из каждого JSON только 5 полей (`name`, `category`, `description`, `totalDurationSec`, `image`), а не парсить весь массив событий.
6. **Хранение Wi-Fi настроек:**
   Используйте библиотеку `Preferences` (NVS) для хранения `wifi_ssid` и `wifi_pass`. Если подключение не удалось за 10–15 секунд, переводите контроллер в режим SoftAP (`M5Sequencer-Setup`) для ввода настроек сети либо продолжайте работу офлайн с уже установленными на SD программами.

---

## 5. Пример потокового скачивания файла из Firebase (C++ / Arduino)

```cpp
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <SD.h>

String urlEncodePath(const String& path) {
  String out;
  const char* hex = "0123456789ABCDEF";
  for (size_t i = 0; i < path.length(); i++) {
    uint8_t c = (uint8_t)path[i];
    if (isalnum(c) || c == '-' || c == '_' || c == '.' || c == '~') {
      out += (char)c;
    } else {
      out += '%';
      out += hex[(c >> 4) & 0x0F];
      out += hex[c & 0x0F];
    }
  }
  return out;
}

bool downloadFirebaseFileToSD(
  const String& baseDownloadUrl,
  const String& remoteObjectPath,   // напр. "Sounds/rain.wav"
  const String& localFinalPath,     // напр. "/Sounds/rain.wav"
  std::function<void(size_t written, int total)> onProgress
) {
  String url = baseDownloadUrl + urlEncodePath(remoteObjectPath) + "?alt=media";
  String tmpPath = localFinalPath + ".tmp";

  WiFiClientSecure client;
  client.setInsecure(); // В продакшне заменить на GTS Root R1 CA

  HTTPClient http;
  http.setFollowRedirects(HTTPC_STRICT_FOLLOW_REDIRECTS);
  http.setTimeout(15000);
  if (!http.begin(client, url)) return false;

  int code = http.GET();
  if (code != HTTP_CODE_OK) {
    http.end();
    return false;
  }

  int totalLen = http.getSize(); // -1 если chunked
  File f = SD.open(tmpPath, FILE_WRITE);
  if (!f) {
    http.end();
    return false;
  }

  WiFiClient* stream = http.getStreamPtr();
  static uint8_t buf[4096];
  size_t written = 0;
  uint32_t lastReport = 0;

  while (http.connected() && (totalLen < 0 || (int)written < totalLen)) {
    size_t avail = stream->available();
    if (avail > 0) {
      int toRead = avail > sizeof(buf) ? sizeof(buf) : avail;
      int rd = stream->readBytes(buf, toRead);
      if (rd > 0) {
        if (f.write(buf, rd) != (size_t)rd) {
          f.close();
          SD.remove(tmpPath);
          http.end();
          return false;
        }
        written += rd;
        if (onProgress && (millis() - lastReport > 300)) {
          lastReport = millis();
          onProgress(written, totalLen);
        }
      }
    } else {
      vTaskDelay(1);
    }
  }

  f.close();
  http.end();

  if (totalLen > 0 && (int)written != totalLen) {
    SD.remove(tmpPath);
    return false;
  }

  if (SD.exists(localFinalPath)) SD.remove(localFinalPath);
  return SD.rename(tmpPath, localFinalPath);
}
```
