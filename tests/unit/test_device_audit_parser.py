"""Unit tests for Phase 0 ADB device audit parser using simulated text dumps."""

from __future__ import annotations

import importlib.util
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
AUDIT_SCRIPT = REPO_ROOT / "tools" / "device_audit" / "adb_device_audit.py"
spec = importlib.util.spec_from_file_location("adb_device_audit", AUDIT_SCRIPT)
assert spec and spec.loader
adb_audit = importlib.util.module_from_spec(spec)
sys.modules["adb_device_audit"] = adb_audit
spec.loader.exec_module(adb_audit)


class DeviceAuditParserTest(unittest.TestCase):
    def test_parse_simulated_nord4_dumps(self) -> None:
        dumps = {
            "getprop.txt": "\n".join(
                [
                    "[ro.product.manufacturer]: [OnePlus]",
                    "[ro.product.model]: [CPH2663]",
                    "[ro.product.device]: [OP5D0BL1]",
                    "[ro.soc.model]: [SM7675]",
                    "[ro.build.version.release]: [14]",
                    "[ro.build.version.sdk]: [34]",
                    "[ro.product.cpu.abilist]: [arm64-v8a,armeabi-v7a]",
                    "[ro.boot.hypervisor.vm.supported]: [1]",
                ]
            ),
            "uname.txt": "Linux localhost 6.1.75-android14-11 #1 SMP PREEMPT aarch64",
            "cpuinfo.txt": "processor : 0\nprocessor : 1\nHardware : Qualcomm Technologies, Inc SM7675\nFeatures : fp asimd evtstrm",
            "meminfo.txt": "MemTotal:       16384000 kB\nMemAvailable:    8123456 kB\n",
            "df.txt": "/dev/block/dm-5 220000000 40000000 180000000 19% /data\n",
            "battery.txt": "  level: 84\n  scale: 100\n  temperature: 312\n  voltage: 4120\n  health: 2\n",
            "features.txt": "feature:android.hardware.location.gps\nfeature:android.hardware.wifi\nfeature:android.hardware.vulkan.version\n",
            "sensorservice.txt": "\n".join(
                [
                    "Sensor List:",
                    "0x00000001) lsm6dso Accelerometer     | STMicroelectronics | ver: 1 | type: android.sensor.accelerometer(1) | 0.25mA | minDelay=2000us | maxRate=500Hz | FifoReserved=300, FifoMax=3000 | non-wakeUp",
                    "0x00000002) ak0991x Magnetometer      | AKM | ver: 1 | type: android.sensor.magnetic_field(2) | 1.10mA | minDelay=10000us | FifoReserved=0, FifoMax=0 | non-wakeUp",
                    "Fusion States:",
                ]
            ),
            "location.txt": "GnssHardwareModelName: Qualcomm_GNSS\nGnssYearOfHardware: 2024\n",
            "opencl.txt": "",
        }
        inv = adb_audit.build_inventory_from_texts(dumps, collection_method="adb_offline_dump")
        self.assertEqual(inv["device"]["manufacturer"], "OnePlus")
        self.assertEqual(inv["os"]["sdk_int"], 34)
        self.assertEqual(inv["compute"]["cpu_cores"], 2)
        self.assertEqual(inv["compute"]["mem_total_kb"], 16384000)
        self.assertTrue(inv["gnss"]["has_gps_feature"])
        self.assertEqual(len(inv["sensors"]), 2)
        self.assertEqual(inv["sensors"][0]["max_rate_hz"], 500.0)
        self.assertEqual(inv["sensors"][1]["max_rate_hz"], 100.0)
        self.assertFalse(inv["compute"]["opencl_library_present"])


if __name__ == "__main__":
    unittest.main()
