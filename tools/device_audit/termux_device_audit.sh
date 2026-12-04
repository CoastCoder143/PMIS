#!/usr/bin/env bash
# Read-only Phase 0 device audit script for Termux (unrooted Android).
# Optional Termux:API commands are used only if installed.

set -euo pipefail

OUT_FILE="${1:-pmis_termux_audit.json}"
TIMESTAMP="$(date -u +"%Y-%m-%dT%H:%M:%SZ")"

prop() {
  getprop "$1" 2>/dev/null || true
}

MODEL="$(prop ro.product.model)"
BRAND="$(prop ro.product.brand)"
MANUFACTURER="$(prop ro.product.manufacturer)"
DEVICE="$(prop ro.product.device)"
SOC_MODEL="$(prop ro.soc.model)"
BOARD="$(prop ro.board.platform)"
ANDROID_REL="$(prop ro.build.version.release)"
SDK_INT="$(prop ro.build.version.sdk)"
PATCH="$(prop ro.build.version.security_patch)"
OPLUS_ROM="$(prop ro.build.version.oplusrom)"
ABI_LIST="$(prop ro.product.cpu.abilist)"
AVF_VM="$(prop ro.boot.hypervisor.vm.supported)"
AVF_PVM="$(prop ro.boot.hypervisor.protected_vm.supported)"
KERNEL="$(uname -a 2>/dev/null || true)"
CPU_CORES="$(grep -c '^processor' /proc/cpuinfo 2>/dev/null || echo 0)"
MEM_TOTAL_KB="$(awk '/^MemTotal:/ {print $2}' /proc/meminfo 2>/dev/null || echo 0)"
MEM_AVAIL_KB="$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo 2>/dev/null || echo 0)"
DATA_LINE="$(df -k /data 2>/dev/null | tail -n 1 || true)"
DATA_TOTAL_KB="$(echo "$DATA_LINE" | awk '{print $2}' || echo 0)"
DATA_AVAIL_KB="$(echo "$DATA_LINE" | awk '{print $4}' || echo 0)"

if command -v termux-sensor >/dev/null 2>&1; then
  SENSORS_JSON="$(termux-sensor -l 2>/dev/null || echo '{"sensors": []}')"
else
  SENSORS_JSON='{"note": "termux-sensor not installed"}'
fi

if command -v termux-battery-status >/dev/null 2>&1; then
  BATTERY_JSON="$(termux-battery-status 2>/dev/null || echo '{}')"
else
  BATTERY_JSON='{"note": "termux-battery-status not installed"}'
fi

cat > "$OUT_FILE" <<EOF
{
  "schema_version": "1.0.0",
  "collected_at_utc": "$TIMESTAMP",
  "collection_method": "termux",
  "device": {
    "manufacturer": "$MANUFACTURER",
    "brand": "$BRAND",
    "model": "$MODEL",
    "device_codename": "$DEVICE",
    "soc_model": "$SOC_MODEL",
    "board_platform": "$BOARD"
  },
  "os": {
    "android_release": "$ANDROID_REL",
    "sdk_int": ${SDK_INT:-null},
    "security_patch": "$PATCH",
    "kernel_version": "$KERNEL",
    "oxygenos_version": "$OPLUS_ROM"
  },
  "compute": {
    "abi_list_raw": "$ABI_LIST",
    "cpu_cores": ${CPU_CORES:-null},
    "mem_total_kb": ${MEM_TOTAL_KB:-null},
    "mem_available_kb": ${MEM_AVAIL_KB:-null}
  },
  "storage": {
    "data_partition_total_kb": ${DATA_TOTAL_KB:-null},
    "data_partition_avail_kb": ${DATA_AVAIL_KB:-null}
  },
  "termux_battery_raw": $BATTERY_JSON,
  "termux_sensors_raw": $SENSORS_JSON,
  "virtualization": {
    "hypervisor_vm_supported": "$AVF_VM",
    "hypervisor_protected_vm_supported": "$AVF_PVM"
  }
}
EOF

echo "Wrote Termux device audit to $OUT_FILE"
