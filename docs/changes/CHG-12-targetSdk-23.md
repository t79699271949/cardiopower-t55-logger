# (CHG-12) — targetSdk 21 → 23

| Поле | Значение |
|---|---|
| Статус | в работе |
| Открыто | 2026-12-12 |
| Код | `AndroidManifest.xml`, `build.sh`, `MainActivity.askPermissions()` |
| Основание | без targetSdk ≥ 23 APK не устанавливается на Android 14+ |

## Что изменилось

| Параметр | Было | Стало |
|---|---|---|
| minSdk | 21 (Android 5) | **21 — не тронут**, планшет остаётся целевым |
| targetSdk | 21 | **23** |
| разрешения | `WRITE_EXTERNAL_STORAGE` | + `ACCESS_COARSE_LOCATION` (нужен для BLE-скана на Android 6+) |
| запрос разрешений | нет | `askPermissions()` — только на Android 6+ |

## Почему minSdk не тронут

`minSdk` — самая старая версия, где приложение ставится. Он остаётся 21, поэтому планшет
ASUS P021 на Android 5.0.2 продолжает работать как раньше.

`targetSdk` — на какую версию рассчитано приложение. Его поднятие **не мешает** старым системам:
Android 5 просто не знает про новые правила, код идёт по ветке `Build.VERSION.SDK_INT < 23`.

## Что даёт

| Без изменений | С изменениями |
|---|---|
| не устанавливается на Android 14+ (система блокирует targetSdk < 23) | ставится на современные устройства |
| RuStore может отклонить | проходит по базовому требованию |
| работает только на старых планшетах | работает и там, и там |

## Что добавлено в код

```java
private void askPermissions() {
    if (Build.VERSION.SDK_INT < 23) return;   // на Android 5 не требуется
    // WRITE_EXTERNAL_STORAGE — запись CSV и журнала
    // ACCESS_COARSE_LOCATION — обязателен для BLE-сканирования с Android 6
    ...
    requestPermissions(..., 1001);
}
```

Ответ на запрос пишется в журнал: `[APP] ответ на разрешения: ...=да/нет`.

## Проверка

| № | Что | Результат |
|---|---|---|
| 1 | APK: `targetSdkVersion` | 23, `sdkVersion` 21 |
| 2 | планшет Android 5 | работает: запись включается, данные идут |
| 3 | на Android 5 запрос разрешений | не появляется (ветка не выполняется) |
| 4 | `askPermissions` в APK | присутствует (`classes.dex`) |
| 5 | смок | **5 / 5 PASS** |
| 6 | полный ФТ | **27 / 27 PASS**, 108 с, 0 провалов |

Прогон 12.12.2026: `Ran 27 tests ... OK`. Отчёт — `tests/report.json`.

## Что НЕ делаем на этом шаге

| Что | Когда |
|---|---|
| targetSdk 34 | перед публикацией в RuStore, вместе с типами foreground-сервиса |
| scoped storage (Android 10+) | тогда же: запись в `/sdcard/ble_rssi` на новых Android потребует отдельного доступа |
| `POST_NOTIFICATIONS` (Android 13+) | тогда же |
| новые разрешения `BLUETOOTH_SCAN`/`CONNECT` (Android 12+) | при targetSdk ≥ 31 |

## Как вернуть

`targetSdkVersion="21"` в манифесте и `--target-sdk-version 21` в `build.sh`.
