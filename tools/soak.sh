#!/usr/bin/env bash
# Soak test BLE phone<->watch (docs/research/05-baseline-method.md).
# Chỉ dùng điện thoại THẬT qua adb (từ chối emulator). Cần bản debug của MotoNav (run-as + hook demo debug).
#
#   tools/soak.sh [-s SERIAL] [-m MINUTES] [-o OUTDIR] [--bt-toggle] [--doze]
#   tools/soak.sh --report LOGCAT_FILE        # chỉ trích số liệu từ một file logcat đã lưu
#
# --bt-toggle: giữa phiên tắt Bluetooth điện thoại 15 s rồi bật lại (đổi trạng thái hệ thống của máy, chỉ khi được đồng ý).
# --doze:      giữa phiên ép Doze (dumpsys deviceidle force-idle), bỏ ép ở cuối phiên.
set -euo pipefail

PKG=dev.motonavhud.app
SERIAL=""
MINUTES=30
OUT=""
BT_TOGGLE=0
DOZE=0
REPORT=""

while [ $# -gt 0 ]; do
  case "$1" in
    -s) SERIAL="$2"; shift 2 ;;
    -m) MINUTES="$2"; shift 2 ;;
    -o) OUT="$2"; shift 2 ;;
    --bt-toggle) BT_TOGGLE=1; shift ;;
    --doze) DOZE=1; shift ;;
    --report) REPORT="$2"; shift 2 ;;
    -h|--help) sed -n 2,10p "$0"; exit 0 ;;
    *) echo "tham số lạ: $1" >&2; exit 2 ;;
  esac
done

# Trích số liệu từ log MotoNav (logcat -v time). In dạng key=value để so baseline.
report() {
  local f="$1"
  awk '
    function pct(arr, n, p,   i, j, t, r) {
      if (n == 0) return -1
      for (i = 1; i <= n; i++) for (j = i + 1; j <= n; j++) if (arr[j] < arr[i]) { t = arr[i]; arr[i] = arr[j]; arr[j] = t }
      r = int((p * n + 99) / 100); if (r < 1) r = 1; if (r > n) r = n
      return arr[r]
    }
    function kv(key,   i, a) { for (i = 1; i <= NF; i++) if (index($i, key "=") == 1) { split($i, a, "="); return a[2] } return "" }
    /MotoNav/ {
      if (first == "") first = $1 " " $2
      last = $1 " " $2
      if ($0 ~ / peer_connect /) connects++
      if ($0 ~ / peer_disconnect /) { disc++; st[kv("status")]++ }
      if ($0 ~ / link_up /) { ups++; proto[kv("proto")]++; r = kv("reconnect_ms"); if (r != "" && r >= 0) rec[++nrec] = r + 0 }
      if ($0 ~ / link_down /) { downs++; why = kv("reason"); sub(/_[0-9]+$/, "", why); reason[why]++ }
      if ($0 ~ / notify_inflight_timeout /) stalls++
      if ($0 ~ / keepalive_miss /) ka++
      if ($0 ~ / svc_stop /) { stops++; sr[kv("reason")]++ }
      if ($0 ~ / ble_failure /) blef++
      if ($0 ~ / link_stats /) { ls = $0; sub(/.*link_stats /, "", ls) }
    }
    END {
      printf "window=%s..%s\n", first, last
      printf "peer_connects=%d peer_disconnects=%d\n", connects, disc
      printf "disconnect_status="; sep = ""; for (k in st) { printf "%s%s:%d", sep, k, st[k]; sep = "," } print ""
      printf "link_ups=%d link_downs=%d\n", ups, downs
      printf "link_up_proto="; sep = ""; for (k in proto) { printf "%s%s:%d", sep, k, proto[k]; sep = "," } print ""
      printf "link_down_reason="; sep = ""; for (k in reason) { printf "%s%s:%d", sep, k, reason[k]; sep = "," } print ""
      printf "reconnect_n=%d reconnect_p50_ms=%d reconnect_p95_ms=%d\n", nrec, pct(rec, nrec, 50), pct(rec, nrec, 95)
      printf "notify_stalls=%d keepalive_drops=%d ble_failures=%d\n", stalls, ka, blef
      printf "service_stops=%d", stops; sep = " reasons="; for (k in sr) { printf "%s%s:%d", sep, k, sr[k]; sep = "," } print ""
      printf "last_link_stats=%s\n", ls
    }' "$f"
}

if [ -n "$REPORT" ]; then report "$REPORT"; exit 0; fi

command -v adb >/dev/null || { echo "thiếu adb" >&2; exit 1; }

is_emulator() {
  local s="$1"
  case "$s" in emulator-*) return 0 ;; esac
  [ "$(adb -s "$s" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r')" = "1" ] && return 0
  case "$(adb -s "$s" shell getprop ro.hardware 2>/dev/null | tr -d '\r')" in goldfish|ranchu) return 0 ;; esac
  return 1
}

if [ -z "$SERIAL" ]; then
  phys=()
  for s in $(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }'); do
    is_emulator "$s" || phys+=("$s")
  done
  if [ "${#phys[@]}" -ne 1 ]; then
    echo "cần đúng 1 điện thoại thật (thấy ${#phys[@]}); dùng -s SERIAL" >&2; exit 1
  fi
  SERIAL="${phys[0]}"
fi
if is_emulator "$SERIAL"; then echo "từ chối: $SERIAL là emulator" >&2; exit 1; fi
A=(adb -s "$SERIAL")

"${A[@]}" shell pm path "$PKG" >/dev/null || { echo "$PKG chưa cài trên $SERIAL" >&2; exit 1; }
"${A[@]}" shell run-as "$PKG" true 2>/dev/null || { echo "$PKG không phải bản debug (cần run-as và hook soak)" >&2; exit 1; }

OUT="${OUT:-$(cd "$(dirname "$0")/.." && pwd)/out/soak-$(date +%Y%m%d-%H%M%S)}"  # out/ đã git-ignore
mkdir -p "$OUT"
START="$("${A[@]}" shell date '+%m-%d %H:%M:%S.000' | tr -d '\r')"
echo "thiết bị=$SERIAL phút=$MINUTES out=$OUT bắt đầu=$START"

"${A[@]}" logcat -v time -T "$START" -s MotoNav > "$OUT/logcat.txt" 2>/dev/null &
LOGCAT_PID=$!
cleanup() {
  "${A[@]}" shell am start -n "$PKG/.MainActivity" --es soak demo_off >/dev/null 2>&1 || true
  [ "$DOZE" = 1 ] && "${A[@]}" shell dumpsys deviceidle unforce >/dev/null 2>&1 || true
  kill "$LOGCAT_PID" 2>/dev/null || true
}
trap cleanup EXIT

"${A[@]}" shell am start -n "$PKG/.MainActivity" --es soak demo_on >/dev/null
echo "demo đang chạy. Mở MotoNav trên đồng hồ. Các thao tác tay trên đồng hồ (ghi giờ vào $OUT/notes.txt):"
echo "  tắt màn hình đồng hồ / hạ tay / chuyển sang app khác rồi quay lại / để xa điện thoại 10 m"
date '+%H:%M:%S soak start' >> "$OUT/notes.txt"

TOTAL=$((MINUTES * 60))
HALF=$((TOTAL / 2))
elapsed=0
while [ "$elapsed" -lt "$TOTAL" ]; do
  sleep 30
  elapsed=$((elapsed + 30))
  if [ "$elapsed" -eq "$HALF" ] && [ "$BT_TOGGLE" = 1 ]; then
    date '+%H:%M:%S bt off (15 s)' | tee -a "$OUT/notes.txt"
    "${A[@]}" shell cmd bluetooth_manager disable >/dev/null
    sleep 15
    "${A[@]}" shell cmd bluetooth_manager enable >/dev/null
    date '+%H:%M:%S bt on' | tee -a "$OUT/notes.txt"
  fi
  if [ "$elapsed" -eq "$HALF" ] && [ "$DOZE" = 1 ]; then
    date '+%H:%M:%S doze force-idle' | tee -a "$OUT/notes.txt"
    "${A[@]}" shell dumpsys deviceidle force-idle >/dev/null
  fi
  printf '\r%d/%d s, link_up=%s link_down=%s ' "$elapsed" "$TOTAL" \
    "$(grep -c ' link_up ' "$OUT/logcat.txt" || true)" "$(grep -c ' link_down ' "$OUT/logcat.txt" || true)"
done
echo
date '+%H:%M:%S soak end' >> "$OUT/notes.txt"
cleanup
trap - EXIT
sleep 1
"${A[@]}" shell run-as "$PKG" cat files/events.log.1 files/events.log > "$OUT/events.log" 2>/dev/null || true
report "$OUT/logcat.txt" | tee "$OUT/report.txt"
