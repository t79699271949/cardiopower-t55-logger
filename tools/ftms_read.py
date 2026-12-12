"""Чтение FTMS-данных с беговой дорожки (CP APP) по BLE с ПК.

Использование:
    python ftms_read.py [MAC] [секунды]

Читает Fitness Machine Feature / диапазоны скорости и наклона,
затем слушает Treadmill Data (0x2ACD) и декодирует стандартные поля.
"""
import asyncio
import struct
import sys

from bleak import BleakClient, BleakScanner

FTMS = "00001826-0000-1000-8000-00805f9b34fb"
C_FEATURE = "00002acc-0000-1000-8000-00805f9b34fb"
C_TREADMILL = "00002acd-0000-1000-8000-00805f9b34fb"
C_SPEED_RANGE = "00002ad4-0000-1000-8000-00805f9b34fb"
C_INCLINE_RANGE = "00002ad5-0000-1000-8000-00805f9b34fb"


def decode_treadmill(data: bytes) -> dict:
    """Декодирует Treadmill Data (0x2ACD) по спецификации FTMS."""
    flags = struct.unpack_from("<H", data, 0)[0]
    i = 2
    out = {"flags": f"0x{flags:04x}"}

    # Instantaneous Speed — всегда присутствует, uint16, 0.01 км/ч
    if len(data) >= i + 2:
        out["speed_kmh"] = round(struct.unpack_from("<H", data, i)[0] / 100.0, 2)
        i += 2
    if flags & 0x0002 and len(data) >= i + 2:      # Average Speed
        out["avg_speed_kmh"] = round(struct.unpack_from("<H", data, i)[0] / 100.0, 2)
        i += 2
    if flags & 0x0004 and len(data) >= i + 3:      # Total Distance, uint24, м
        d = struct.unpack_from("<I", data + b"\x00", i)[0]
        out["distance_m"] = d
        i += 3
    if flags & 0x0008 and len(data) >= i + 4:      # Inclination + Ramp Angle
        out["incline_pct"] = round(struct.unpack_from("<h", data, i)[0] / 10.0, 1)
        out["ramp_deg"] = round(struct.unpack_from("<h", data, i + 2)[0] / 10.0, 1)
        i += 4
    if flags & 0x0010 and len(data) >= i + 4:      # Elevation Gain
        pos = struct.unpack_from("<H", data, i)[0]
        neg = struct.unpack_from("<H", data, i + 2)[0]
        out["elev_gain_m"] = round(pos / 10.0, 1)
        out["elev_loss_m"] = round(neg / 10.0, 1)
        i += 4
    if flags & 0x0020 and len(data) >= i + 1:      # Instantaneous Pace
        p = data[i]
        out["pace_km_min"] = round(p / 10.0, 1) if p else None
        i += 1
    if flags & 0x0040 and len(data) >= i + 1:      # Average Pace
        p = data[i]
        out["avg_pace_km_min"] = round(p / 10.0, 1) if p else None
        i += 1
    if flags & 0x0080 and len(data) >= i + 5:      # Expended Energy
        out["kcal_total"] = struct.unpack_from("<H", data, i)[0]
        out["kcal_per_hour"] = struct.unpack_from("<H", data, i + 2)[0]
        out["kcal_per_min"] = data[i + 4]
        i += 5
    if flags & 0x0100 and len(data) >= i + 1:      # Heart Rate
        hr = data[i]
        out["heart_rate"] = hr if hr else None
        i += 1
    if flags & 0x0200 and len(data) >= i + 1:      # Metabolic Equivalent
        out["met"] = round(data[i] / 10.0, 1)
        i += 1
    if flags & 0x0400 and len(data) >= i + 2:      # Elapsed Time
        out["elapsed_s"] = struct.unpack_from("<H", data, i)[0]
        i += 2
    if flags & 0x0800 and len(data) >= i + 2:      # Remaining Time
        out["remaining_s"] = struct.unpack_from("<H", data, i)[0]
        i += 2
    if flags & 0x1000 and len(data) >= i + 2:      # Power
        out["power_w"] = struct.unpack_from("<h", data, i)[0]
        i += 2
    return out


def decode_range(data: bytes) -> str:
    if len(data) >= 6:
        lo, hi = struct.unpack_from("<HH", data, 0)
        step = struct.unpack_from("<H", data, 4)[0]
        return f"min={lo/100.0} max={hi/100.0} step={step/100.0}"
    return data.hex()


def decode_features(data: bytes) -> dict:
    if len(data) < 8:
        return {"raw": data.hex()}
    mach = struct.unpack_from("<I", data, 0)[0]
    tgt = struct.unpack_from("<I", data, 4)[0]
    names = []
    if mach & 0x02: names.append("Cadence")
    if mach & 0x04: names.append("Total Distance")
    if mach & 0x08: names.append("Inclination")
    if mach & 0x10: names.append("Elevation Gain")
    if mach & 0x20: names.append("Pace")
    if mach & 0x40: names.append("Step Count")
    if mach & 0x100: names.append("Heart Rate")
    if mach & 0x200: names.append("Metabolic Equivalent")
    if mach & 0x400: names.append("Elapsed Time")
    if mach & 0x800: names.append("Remaining Time")
    if mach & 0x4000: names.append("Power Measurement")
    tnames = []
    if tgt & 0x01: tnames.append("Speed Target")
    if tgt & 0x02: tnames.append("Inclination Target")
    if tgt & 0x04: tnames.append("Resistance Target")
    if tgt & 0x08: tnames.append("Power Target")
    if tgt & 0x10: tnames.append("Heart Rate Target")
    return {"machine": f"0x{mach:08x}", "machines": names,
            "targets": f"0x{tgt:08x}", "target_names": tnames}


async def main():
    mac = sys.argv[1] if len(sys.argv) > 1 else None
    secs = int(sys.argv[2]) if len(sys.argv) > 2 else 12

    if not mac:
        print("сканирую 15 с — ищу CP APP / FTMS...")
        devs = await BleakScanner.discover(timeout=15.0, return_adv=True)
        for addr, (d, adv) in devs.items():
            name = d.name or (adv.local_name if adv else "") or ""
            uu = [str(u) for u in (adv.service_uuids if adv else [])]
            if "CP" in name.upper() or any("1826" in u for u in uu):
                print(f"  {adv.rssi:>5} dBm  {addr}  {name}  сервисы: {uu}")
                mac = mac or addr
        if not mac:
            print("не найдено. Устройства в эфире:")
            for addr, (d, adv) in devs.items():
                print(f"  {adv.rssi if adv else '?':>5}  {addr}  {d.name or ''}")
            return

    print(f"\nподключаюсь к {mac} ...")
    samples = []
    features = {}

    def on_data(_ch, data: bytearray):
        dec = decode_treadmill(bytes(data))
        samples.append(dec)
        print("  ", dec)

    async with BleakClient(mac, timeout=25.0) as client:
        print("подключено:", client.is_connected)
        svcs = client.services
        has_ftms = any(s.uuid.lower().startswith(FTMS[:8]) for s in svcs)
        print("FTMS-сервис:", has_ftms)
        for s in svcs:
            print("  сервис", s.uuid)
        try:
            raw = await client.read_gatt_char(C_FEATURE)
            features = decode_features(raw)
            print("функции машины:", features)
        except Exception as e:
            print("2ACC не читается:", e)
        try:
            print("диапазон скорости:", decode_range(await client.read_gatt_char(C_SPEED_RANGE)))
        except Exception as e:
            print("2AD4 не читается:", e)
        try:
            print("диапазон наклона:", decode_range(await client.read_gatt_char(C_INCLINE_RANGE)))
        except Exception as e:
            print("2AD5 не читается:", e)

        print(f"\нслушаю Treadmill Data {secs} с (включи дорожку, если стоит)...")
        await client.start_notify(C_TREADMILL, on_data)
        await asyncio.sleep(secs)
        try:
            await client.stop_notify(C_TREADMILL)
        except Exception:
            pass

    print(f"\nитого пакетов: {len(samples)}")
    if samples:
        last = samples[-1]
        print("последнее состояние:", last)


if __name__ == "__main__":
    asyncio.run(main())
