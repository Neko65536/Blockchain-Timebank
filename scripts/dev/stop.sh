#!/usr/bin/env bash
# 只处理本工作区start.sh登记的JVM；--status仅查询。
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "${ROOT:-$here/../..}" && pwd)
run_dir="$root/backend/timecoin-web/target/dev-run"
mode=${1:-stop}
case "$mode" in stop|--status) ;; *) echo "未知参数：$mode" >&2; exit 2 ;; esac
shopt -s nullglob
owned() {
  local args
  args=$(ps -ww -p "$1" -o args= 2>/dev/null) || return 1
  [[ " $args " == *" -Dtimebank.dev.instance=$2 "* ]]
}
found=0
failed=0
for record in "$run_dir"/backend.pid.*; do
  read -r pid <"$record" || continue
  instance=${record##*.}
  if [[ ! "$pid" =~ ^[1-9][0-9]*$ ]] || ! owned "$pid" "$instance"; then
    if [[ "$mode" == stop ]]; then rm -f -- "$record"; fi
    continue
  fi
  found=1
  if [[ "$mode" == --status ]]; then echo "本工作区后端正在运行，PID=$pid"; continue; fi
  kill -TERM "$pid" 2>/dev/null || true
  for ((i=0; i<20; i++)); do
    if ! owned "$pid" "$instance"; then break; fi
    sleep 1
  done
  if owned "$pid" "$instance"; then
    echo "后端仍在关闭，PID=$pid" >&2
    failed=1
  else
    rm -f -- "$record"
    echo "已关闭后端，PID=$pid"
  fi
done
if [[ "$mode" == --status ]]; then (( found )); exit; fi
if (( !found )); then echo '本工作区没有由start.sh启动的后端'; fi
exit "$failed"
