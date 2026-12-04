#!/usr/bin/env python3
"""Read-only Android hardware and platform capability audit via ADB or offline dumps.

Supports:
  1. Live collection over `adb shell` (when ADB & a USB-debugging device are connected).
  2. Offline parsing (`--parse-dir`) of text command outputs captured manually.
  3. Printing the exact read-only shell commands (`--print-commands`).
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any

AUDIT_COMMANDS: dict[str, str] = {
    "getprop.txt": "getprop",
    "uname.txt": "uname -a",
    "cpuinfo.txt": "cat /proc/cpuinfo",
    "meminfo.txt": "cat /proc/meminfo",
    "df.txt": "df -k /data",
    "features.txt": "pm list features",
    "battery.txt": "dumpsys battery",
    "sensorservice.txt": "dumpsys sensorservice",
    "location.txt": "dumpsys location",
    "opencl.txt": "ls -l /vendor/lib64/libOpenCL.so /system/vendor/lib64/libOpenCL.so 2>/dev/null || true",
}


def parse_getprop(text: str) -> dict[str, str]:
    props: dict[str, str] = {}
    for line in text.splitlines():
        m = re.match(r"^\[([^\]]+)\]:\s*\[(.*)\]\s*$", line.strip())
        if m:
            props[m.group(1)] = m.group(2)
    return props


def parse_meminfo(text: str) -> tuple[int | None, int | None]:
    total_kb = None
    avail_kb = None
    for line in text.splitlines():
        if line.startswith("MemTotal:"):
            m = re.search(r"(\d+)", line)
            if m:
                total_kb = int(m.group(1))
        elif line.startswith("MemAvailable:"):
            m = re.search(r"(\d+)", line)
            if m:
                avail_kb = int(m.group(1))
    return total_kb, avail_kb


def parse_cpuinfo(text: str) -> dict[str, Any]:
    processors = len(re.findall(r"^processor\s*:\s*\d+", text, flags=re.MULTILINE))
    hw_match = re.search(r"^Hardware\s*:\s*(.+)$", text, flags=re.MULTILINE)
    feat_match = re.search(r"^Features\s*:\s*(.+)$", text, flags=re.MULTILINE)
    features = feat_match.group(1).strip().split() if feat_match else []
    return {
        "cpu_cores": processors if processors > 0 else None,
        "cpu_hardware": hw_match.group(1).strip() if hw_match else None,
        "cpu_features": features,
    }


def parse_df_data(text: str) -> tuple[int | None, int | None]:
    for line in text.splitlines():
        parts = line.split()
        if len(parts) >= 6 and (parts[-1] == "/data" or parts[-1].startswith("/data")):
            try:
                return int(parts[1]), int(parts[3])
            except ValueError:
                continue
    return None, None


def parse_battery(text: str) -> dict[str, int | None]:
    def _int_field(key: str) -> int | None:
        m = re.search(rf"^\s*{re.escape(key)}:\s*(-?\d+)", text, flags=re.MULTILINE)
        return int(m.group(1)) if m else None

    return {
        "level_pct": _int_field("level"),
        "scale": _int_field("scale"),
        "temperature_deci_c": _int_field("temperature"),
        "voltage_mv": _int_field("voltage"),
        "health_code": _int_field("health"),
        "charge_counter_uah": _int_field("Charge counter"),
    }


def parse_features(text: str) -> set[str]:
    feats: set[str] = set()
    for line in text.splitlines():
        line = line.strip()
        if line.startswith("feature:"):
            feats.add(line.split("feature:", 1)[1].split("=", 1)[0].strip())
    return feats


def parse_sensorservice(text: str) -> list[dict[str, Any]]:
    """Parse Android `dumpsys sensorservice` Sensor List entries (1-line AOSP and 2-line OEM formats)."""
    # Merge indented continuation lines onto the preceding sensor entry line
    merged_lines: list[str] = []
    in_list = False
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("Sensor List:"):
            in_list = True
            continue
        if in_list and (stripped.startswith("Fusion States:") or stripped.startswith("Active sensors:")):
            break
        if not in_list or not stripped:
            continue
        if re.match(r"^0x[0-9a-fA-F]+\)", stripped):
            merged_lines.append(stripped)
        elif merged_lines and "|" in stripped:
            merged_lines[-1] = merged_lines[-1] + " | " + stripped

    sensors: list[dict[str, Any]] = []
    for line in merged_lines:
        if "|" not in line:
            continue
        parts = [p.strip() for p in line.split("|")]
        if len(parts) < 2:
            continue
        first = parts[0]
        handle = None
        name = first
        hm = re.match(r"^(0x[0-9a-fA-F]+)\)\s*(.+)$", first)
        if hm:
            handle = hm.group(1)
            name = hm.group(2).strip()
        vendor = parts[1]
        type_name = None
        type_id = None
        max_rate_hz = None
        min_delay_us = None
        power_ma = None
        fifo_reserved = None
        fifo_max = None
        wake_up = None

        joined = " | ".join(parts[2:])
        tm = re.search(r"type:\s*([^\s(|]+)\((\d+)\)", joined)
        if tm:
            type_name = tm.group(1)
            type_id = int(tm.group(2))
        pm = re.search(r"([0-9]+(?:\.[0-9]+)?)\s*mA", joined)
        if pm:
            power_ma = float(pm.group(1))
        rm = re.search(r"maxRate=([0-9]+(?:\.[0-9]+)?)Hz", joined)
        if rm:
            max_rate_hz = float(rm.group(1))
        dm = re.search(r"minDelay=(\d+)us", joined)
        if dm:
            min_delay_us = int(dm.group(1))
            if max_rate_hz is None and min_delay_us > 0:
                max_rate_hz = round(1_000_000.0 / min_delay_us, 2)
        fm = re.search(r"FifoReserved=(\d+),\s*FifoMax=(\d+)", joined)
        if fm:
            fifo_reserved = int(fm.group(1))
            fifo_max = int(fm.group(2))
        if "non-wakeUp" in joined:
            wake_up = False
        elif "wakeUp" in joined:
            wake_up = True

        sensors.append(
            {
                "handle": handle,
                "name": name,
                "vendor": vendor,
                "type_name": type_name,
                "type_id": type_id,
                "max_rate_hz": max_rate_hz,
                "min_delay_us": min_delay_us,
                "power_ma": power_ma,
                "fifo_reserved": fifo_reserved,
                "fifo_max": fifo_max,
                "wake_up": wake_up,
            }
        )
    return sensors


def parse_gnss_notes(location_text: str) -> dict[str, Any]:
    hw_model = None
    year = None
    m_model = re.search(r"GnssHardwareModelName:\s*(.+)", location_text)
    if m_model:
        hw_model = m_model.group(1).strip()
    m_year = re.search(r"GnssYearOfHardware:\s*(\d+)", location_text)
    if m_year:
        year = int(m_year.group(1))
    return {
        "hardware_model": hw_model,
        "year_of_hardware": year,
        "raw_notes": f"Parsed {len(location_text.splitlines())} lines from dumpsys location",
    }


def build_inventory_from_texts(dumps: dict[str, str], collection_method: str) -> dict[str, Any]:
    props = parse_getprop(dumps.get("getprop.txt", ""))
    mem_total, mem_avail = parse_meminfo(dumps.get("meminfo.txt", ""))
    cpu = parse_cpuinfo(dumps.get("cpuinfo.txt", ""))
    disk_total, disk_avail = parse_df_data(dumps.get("df.txt", ""))
    battery = parse_battery(dumps.get("battery.txt", ""))
    features = parse_features(dumps.get("features.txt", ""))
    sensors = parse_sensorservice(dumps.get("sensorservice.txt", ""))
    gnss_notes = parse_gnss_notes(dumps.get("location.txt", ""))

    abi_raw = props.get("ro.product.cpu.abilist", "")
    abi_list = [a.strip() for a in abi_raw.split(",") if a.strip()]
    sdk_str = props.get("ro.build.version.sdk")
    sdk_int = int(sdk_str) if sdk_str and sdk_str.isdigit() else None
    opencl_txt = dumps.get("opencl.txt", "").strip()

    return {
        "schema_version": "1.0.0",
        "collected_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "collection_method": collection_method,
        "device": {
            "manufacturer": props.get("ro.product.manufacturer"),
            "brand": props.get("ro.product.brand"),
            "model": props.get("ro.product.model"),
            "device_codename": props.get("ro.product.device"),
            "product_name": props.get("ro.product.name"),
            "soc_manufacturer": props.get("ro.soc.manufacturer"),
            "soc_model": props.get("ro.soc.model"),
            "board_platform": props.get("ro.board.platform"),
        },
        "os": {
            "android_release": props.get("ro.build.version.release"),
            "sdk_int": sdk_int,
            "build_display_id": props.get("ro.build.display.id"),
            "security_patch": props.get("ro.build.version.security_patch"),
            "kernel_version": dumps.get("uname.txt", "").strip() or None,
            "oxygenos_version": props.get("ro.build.version.oplusrom") or props.get("ro.rom.version"),
        },
        "compute": {
            "abi_list": abi_list,
            "cpu_cores": cpu["cpu_cores"],
            "cpu_hardware": cpu["cpu_hardware"],
            "cpu_features": cpu["cpu_features"],
            "mem_total_kb": mem_total,
            "mem_available_kb": mem_avail,
            "vulkan_supported": ("android.hardware.vulkan.level" in features or "android.hardware.vulkan.version" in features) if features else None,
            "opencl_library_present": ("libOpenCL.so" in opencl_txt) if "opencl.txt" in dumps else None,
        },
        "storage": {
            "data_partition_total_kb": disk_total,
            "data_partition_avail_kb": disk_avail,
        },
        "battery": battery,
        "sensors": sensors,
        "gnss": {
            "has_gps_feature": ("android.hardware.location.gps" in features) if features else None,
            **gnss_notes,
        },
        "wireless": {
            "has_wifi": ("android.hardware.wifi" in features) if features else None,
            "has_bluetooth_le": ("android.hardware.bluetooth_le" in features) if features else None,
            "has_nfc": ("android.hardware.nfc" in features) if features else None,
            "has_usb_host": ("android.hardware.usb.host" in features) if features else None,
            "has_ir_blaster": ("android.hardware.consumerir" in features) if features else None,
        },
        "virtualization": {
            "has_avf_feature": ("android.software.virtualization_framework" in features) if features else None,
            "hypervisor_vm_supported": props.get("ro.boot.hypervisor.vm.supported"),
            "hypervisor_protected_vm_supported": props.get("ro.boot.hypervisor.protected_vm.supported"),
        },
    }


def collect_via_adb(serial: str | None = None, dump_dir: Path | None = None) -> dict[str, str]:
    adb = shutil.which("adb")
    if not adb:
        raise RuntimeError(
            "adb executable not found on PATH. Install Android Platform-Tools or use --parse-dir with captured dumps."
        )
    base_cmd = [adb] + (["-s", serial] if serial else [])
    dumps: dict[str, str] = {}
    if dump_dir:
        dump_dir.mkdir(parents=True, exist_ok=True)
    for fname, shell_cmd in AUDIT_COMMANDS.items():
        proc = subprocess.run(
            base_cmd + ["shell", shell_cmd],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=30,
        )
        if proc.returncode != 0 and fname in {"getprop.txt", "uname.txt"}:
            raise RuntimeError(f"adb shell '{shell_cmd}' failed: {proc.stderr.strip()}")
        dumps[fname] = proc.stdout
        if dump_dir:
            (dump_dir / fname).write_text(proc.stdout, encoding="utf-8")
    return dumps


def main() -> int:
    parser = argparse.ArgumentParser(description="Read-only Android device audit for PMIS Phase 0.")
    parser.add_argument("--out", type=Path, help="Output JSON inventory path.")
    parser.add_argument("--serial", help="Optional ADB device serial.")
    parser.add_argument("--save-dumps", type=Path, help="Optional directory to save raw text dumps.")
    parser.add_argument("--parse-dir", type=Path, help="Parse existing text dumps instead of calling adb.")
    parser.add_argument("--print-commands", action="store_true", help="Print read-only adb shell commands and exit.")
    args = parser.parse_args()

    if args.print_commands:
        for fname, cmd in AUDIT_COMMANDS.items():
            print(f"adb shell \"{cmd}\" > {fname}")
        return 0

    if args.parse_dir:
        dumps = {}
        for fname in AUDIT_COMMANDS:
            p = args.parse_dir / fname
            if p.exists():
                dumps[fname] = p.read_text(encoding="utf-8", errors="replace")
        inventory = build_inventory_from_texts(dumps, collection_method="adb_offline_dump")
    else:
        try:
            dumps = collect_via_adb(serial=args.serial, dump_dir=args.save_dumps)
        except RuntimeError as exc:
            print(f"ERROR: {exc}", file=sys.stderr)
            return 2
        inventory = build_inventory_from_texts(dumps, collection_method="adb_live")

    rendered = json.dumps(inventory, indent=2)
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(rendered + "\n", encoding="utf-8")
        print(f"Wrote device inventory JSON to {args.out}")
    else:
        print(rendered)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
