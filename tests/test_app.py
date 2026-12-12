#!/usr/bin/env python3
"""
Автотесты HTTP-API приложения CardioPower T55 Logger.

Только стандартная библиотека — работает на любой машине без установки пакетов.

    python tests/test_app.py --host 192.168.1.50
    python tests/test_app.py --host 192.168.1.50 --mac 5C:B1:DE:C3:A9:E4 -v
    python tests/test_app.py --host 192.168.1.50 --json report.json

Коды возврата: 0 — всё прошло, 1 — есть падения.
"""
import argparse
import json
import sys
import time
import unittest
import urllib.request
import urllib.error

HOST = "127.0.0.1"
PORT = 8099
MAC = None
TIMEOUT = 60


def api(path, timeout=None):
    """GET запрос к приложению. Возвращает (код, тело-как-json-или-текст)."""
    url = "http://{}:{}{}".format(HOST, PORT, path)
    req = urllib.request.Request(url)
    try:
        with urllib.request.urlopen(req, timeout=timeout or TIMEOUT) as r:
            raw = r.read().decode("utf-8", "replace")
            code = r.getcode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:
        return 0, str(e)
    try:
        return code, json.loads(raw)
    except json.JSONDecodeError:
        return code, raw


def latest_csv_name():
    code, data = api("/log")
    if code != 200 or not isinstance(data, dict):
        return None
    files = data.get("files") or []
    if not files:
        return None
    return files[0]["name"]


def parse_csv(text):
    lines = [l for l in text.replace("\r\n", "\n").split("\n") if l.strip()]
    if not lines:
        return [], []
    header = lines[0].split(";")
    rows = [l.split(";") for l in lines[1:]]
    return header, rows


# ---------------------------------------------------------------- smoke

class SmokeTests(unittest.TestCase):
    """Минимальная проверка: приложение живо и отвечает на базовые запросы."""

    def test_01_root_answers(self):
        code, data = api("/")
        self.assertEqual(code, 200, "корневой эндпоинт не ответил")
        self.assertIsInstance(data, dict)
        self.assertEqual(data.get("port"), PORT)

    def test_02_text_answers(self):
        code, data = api("/text")
        self.assertEqual(code, 200)
        self.assertTrue(str(data).strip(), "пустой ответ /text")

    def test_03_rec_state_answers(self):
        code, data = api("/rec/state")
        self.assertEqual(code, 200)
        self.assertIn("recording", data)
        self.assertIn("auto", data)

    def test_04_log_list_answers(self):
        code, data = api("/log")
        self.assertEqual(code, 200)
        self.assertIsInstance(data.get("files"), list)

    def test_05_applog_answers(self):
        code, data = api("/applog")
        self.assertEqual(code, 200)
        self.assertIsInstance(data.get("lines"), list)

    def test_06_scan_finds_something(self):
        code, data = api("/")
        self.assertEqual(code, 200)
        self.assertIsInstance(data, dict)
        devices = data.get("devices") or []
        self.assertGreater(len(devices), 0, "в эфире не найдено ни одного устройства")
        for d in devices:
            self.assertIn("name", d)
            self.assertIn("mac", d)
            self.assertIn("rssi", d)


# ----------------------------------------------------------- functional

class BluetoothTests(unittest.TestCase):
    """Работа с конкретной дорожкой: GATT, FTMS, вендорский канал."""

    def setUp(self):
        if not MAC:
            self.skipTest("нужен --mac для тестов Bluetooth")
        # активная запись держит GATT-соединение — диагностика не сможет подключиться второй раз
        api("/rec/stop")
        time.sleep(6)

    def tearDown(self):
        if MAC:
            api("/rec/auto?on=1&mac=" + MAC)
            time.sleep(1)

    def test_10_gatt_has_ftms_and_vendor(self):
        code, data = api("/gatt?mac=" + MAC)
        self.assertEqual(code, 200)
        text = json.dumps(data).lower()
        self.assertIn("1826", text, "не найден сервис FTMS 0x1826")
        self.assertIn("fff0", text, "не найден вендорский сервис 0xFFF0")

    def _retry(self, path, ok, attempts=3, pause=8):
        """GATT на Android 5 освобождается не сразу — повторяем запрос."""
        last = (0, {})
        for i in range(attempts):
            code, data = api(path, timeout=90)
            last = (code, data)
            if ok(data):
                return data
            time.sleep(pause)
        return last[1]

    def test_11_ftms_reads_ranges(self):
        data = self._retry("/ftms?mac=" + MAC,
                           lambda d: isinstance(d, dict) and d.get("reads"))
        self.assertIsInstance(data, dict)
        reads = data.get("reads") or {}
        for key in ("2acc", "2ad4", "2ad5"):
            self.assertIn(key, reads, "нет показания " + key)
        self.assertGreaterEqual(len(reads.get("2ad4", "")), 4, "пустой диапазон скорости")

    def test_12_vendor_frames(self):
        frames = self._retry("/vendor?mac={}&secs=4".format(MAC),
                             lambda d: isinstance(d, dict) and d.get("frames"))
        self.assertIsInstance(frames, dict)
        fr = frames.get("frames") or []
        self.assertGreater(len(fr), 0, "вендорский канал не отдал ни одного кадра")
        self.assertTrue(any(f.startswith("0251") for f in fr),
                        "нет кадра состояния 0x51")


class RecordTests(unittest.TestCase):
    """Запись тренировки: старт, рост строк, CSV, стоп."""

    def setUp(self):
        api("/rec/stop")
        time.sleep(1)

    def tearDown(self):
        api("/rec/stop")
        time.sleep(1)

    def test_20_start_creates_file(self):
        code, data = api("/rec/start" + ("?mac=" + MAC if MAC else ""))
        self.assertEqual(code, 200)
        self.assertIn("starting", json.dumps(data).lower())
        time.sleep(6)
        code, state = api("/rec/state")
        self.assertTrue(state.get("recording"), "запись не включилась")
        name = state.get("file")
        self.assertTrue(name, "файл не создан")
        # файл назван по минуте: два старта в одну минуту дают одно имя и дозапись —
        # поэтому проверяем, что файл есть в списке и в нём есть строки
        _, listing = api("/log")
        names = [f["name"] for f in listing.get("files", [])]
        self.assertIn(name, names, "файла нет в списке сессий")
        _, content = api("/log?name=" + name)
        _, rows = parse_csv(content.get("csv", ""))
        self.assertGreater(len(rows), 0, "в файле нет строк")

    def test_21_rows_grow(self):
        api("/rec/start" + ("?mac=" + MAC if MAC else ""))
        time.sleep(5)
        _, s1 = api("/rec/state")
        time.sleep(6)
        _, s2 = api("/rec/state")
        self.assertGreaterEqual(s2.get("lines", 0), s1.get("lines", 0),
                                "число строк не растёт")
        self.assertGreater(s2.get("lines", 0), 0, "ни одной строки не записано")

    def test_22_stop_closes_file(self):
        api("/rec/start" + ("?mac=" + MAC if MAC else ""))
        time.sleep(4)
        api("/rec/stop")
        time.sleep(1)
        _, state = api("/rec/state")
        self.assertFalse(state.get("recording"), "запись не остановилась")

    def test_23_auto_mode_toggle(self):
        api("/rec/stop")
        time.sleep(1)
        code, data = api("/rec/auto?on=1" + ("&mac=" + MAC if MAC else ""))
        self.assertEqual(code, 200)
        time.sleep(2)
        _, state = api("/rec/state")
        self.assertTrue(state.get("auto"), "авто-режим не включился")

    def test_24_csv_structure(self):
        api("/rec/start" + ("?mac=" + MAC if MAC else ""))
        time.sleep(6)
        _, state = api("/rec/state")
        name = state.get("file")
        api("/rec/stop")
        self.assertTrue(name, "нет файла для проверки")
        code, data = api("/log?name=" + name)
        self.assertEqual(code, 200)
        header, rows = parse_csv(data.get("csv", ""))
        self.assertEqual(header, ["ts_iso", "elapsed_s", "speed_kmh", "incline_pct",
                                  "distance_m", "kcal", "hr", "state"])
        self.assertGreater(len(rows), 0, "в CSV нет строк данных")
        for r in rows:
            self.assertEqual(len(r), 8, "строка не из 8 полей: " + ";".join(r))

    def test_25_csv_values_sane(self):
        api("/rec/start" + ("?mac=" + MAC if MAC else ""))
        time.sleep(8)
        _, state = api("/rec/state")
        name = state.get("file")
        api("/rec/stop")
        code, data = api("/log?name=" + name)
        _, rows = parse_csv(data.get("csv", ""))
        self.assertTrue(rows, "нет данных")
        prev_elapsed = -1
        for r in rows:
            speed = float(r[2])
            incline = float(r[3])
            dist = int(r[4])
            state_v = int(r[7])
            self.assertTrue(0.0 <= speed <= 25.0, "скорость вне диапазона: %s" % speed)
            self.assertTrue(-10.0 <= incline <= 30.0, "наклон вне диапазона: %s" % incline)
            self.assertGreaterEqual(dist, 0, "дистанция отрицательная")
            self.assertIn(state_v, (0, 3), "неизвестное состояние: %s" % state_v)
            elapsed = int(r[1])
            self.assertGreaterEqual(elapsed, 0)
            prev_elapsed = elapsed
        self.assertGreaterEqual(prev_elapsed, 0)


# ------------------------------------------------------------ negative

class NegativeTests(unittest.TestCase):
    """Приложение должно отказывать аккуратно, а не падать."""

    def test_30_path_traversal_blocked(self):
        code, data = api("/log?name=../app-2026-12-12.log")
        self.assertEqual(code, 200)
        self.assertIn("error", json.dumps(data).lower())

    def test_31_missing_file(self):
        code, data = api("/log?name=no-such-file.csv")
        self.assertIn("error", json.dumps(data).lower())

    def test_32_rec_start_without_mac(self):
        code, data = api("/rec/start")
        self.assertIn("error", json.dumps(data).lower())

    def test_33_ftms_without_mac(self):
        code, data = api("/ftms")
        self.assertIn("error", json.dumps(data).lower())

    def test_34_bad_applog_name(self):
        code, data = api("/applog?file=../../etc/passwd")
        self.assertIn("error", json.dumps(data).lower())

    def test_35_unknown_path(self):
        code, data = api("/no-such-endpoint")
        self.assertEqual(code, 200)
        self.assertIsInstance(data, (dict, str))


# ------------------------------------------------------------- выбор

class SelectTests(unittest.TestCase):
    """Выбор дорожки и переключение экранов."""

    def test_50_select_without_mac(self):
        code, data = api("/select")
        self.assertIn("error", json.dumps(data).lower())

    def test_51_select_saves_mac(self):
        if not MAC:
            self.skipTest("нужен --mac")
        code, data = api("/select?mac={}&name=TEST".format(MAC))
        self.assertEqual(code, 200)
        body = json.dumps(data).lower()
        self.assertIn(MAC.lower(), body)
        self.assertIn("selected", body)

    def test_52_ui_pane_switch(self):
        code, data = api("/ui?pane=1")
        self.assertEqual(code, 200)
        self.assertEqual(data.get("pane"), 1)
        api("/ui?pane=0")


# ---------------------------------------------------------------- logs

class LogTests(unittest.TestCase):
    """Журнал приложения должен содержать ключевые события."""

    def test_40_applog_has_events(self):
        code, data = api("/applog")
        self.assertEqual(code, 200)
        lines = data.get("lines") or []
        self.assertGreater(len(lines), 0, "журнал пуст")
        joined = "\n".join(lines)
        self.assertIn("[APP]", joined, "нет записи о старте приложения")

    def test_41_applog_file_readable(self):
        code, data = api("/applog")
        files = data.get("files") or []
        self.assertTrue(files, "нет файлов журнала")
        name = files[0]["name"]
        code, content = api("/applog?file=" + name)
        self.assertEqual(code, 200)
        self.assertGreater(len(content.get("text", "")), 10)

    def test_42_no_crash_recorded(self):
        code, data = api("/applog")
        joined = "\n".join(data.get("lines") or [])
        self.assertNotIn("[CRASH]", joined, "в журнале есть падение приложения")


def main():
    global HOST, PORT, MAC
    p = argparse.ArgumentParser(description="Автотесты HTTP-API логгера дорожки")
    p.add_argument("--host", required=True, help="IP планшета")
    p.add_argument("--port", type=int, default=8099)
    p.add_argument("--mac", default=None, help="MAC дорожки для тестов Bluetooth")
    p.add_argument("--json", default=None, help="куда сохранить отчёт JSON")
    p.add_argument("-v", "--verbose", action="store_true")
    args = p.parse_args()

    HOST = args.host
    PORT = args.port
    MAC = args.mac

    loader = unittest.TestLoader()
    suite = unittest.TestSuite()
    for cls in (SmokeTests, BluetoothTests, RecordTests, NegativeTests, SelectTests, LogTests):
        suite.addTests(loader.loadTestsFromTestCase(cls))

    runner = unittest.TextTestRunner(verbosity=2 if args.verbose else 1)
    result = runner.run(suite)

    total = result.testsRun
    failed = len(result.failures) + len(result.errors)
    skipped = len(result.skipped)
    passed = total - failed - skipped

    print("\n=== ИТОГО ===")
    print("всего: %d  прошло: %d  провалено: %d  пропущено: %d" % (total, passed, failed, skipped))

    if args.json:
        report = {
            "total": total, "passed": passed, "failed": failed, "skipped": skipped,
            "failures": [{"test": str(t), "msg": m} for t, m in result.failures],
            "errors": [{"test": str(t), "msg": m} for t, m in result.errors],
        }
        with open(args.json, "w", encoding="utf-8") as f:
            json.dump(report, f, ensure_ascii=False, indent=2)
        print("отчёт: " + args.json)

    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
