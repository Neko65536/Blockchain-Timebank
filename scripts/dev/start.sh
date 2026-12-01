#!/usr/bin/env bash
# 默认后台运行dev后端；--build打包，--tests打包并执行测试。
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "${ROOT:-$here/../..}" && pwd)
profile=${PROFILE:-dev}
module="$root/backend/timecoin-web"
run_dir="$module/target/dev-run"
build=0
tests=0
for option in "$@"; do
  case "$option" in
    --build) build=1 ;;
    --tests) tests=1 ;;
    *) echo "未知参数：$option" >&2; exit 2 ;;
  esac
done

if ROOT="$root" bash "$here/stop.sh" --status; then exit 0; fi
if [[ -z ${JWT_SECRET:-} ]]; then echo '请先设置JWT_SECRET，至少32字节。' >&2; exit 1; fi
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
if (( tests )); then
  mvn -f "$root/backend/pom.xml" package
elif (( build )); then
  mvn -f "$root/backend/pom.xml" package -DskipTests
fi

jar="$module/target/timecoin-web-0.0.1-SNAPSHOT.jar"
if [[ ! -f "$jar" ]]; then echo '未找到后端JAR，请使用--build。' >&2; exit 1; fi
mkdir -p "$run_dir"
record=$(mktemp "$run_dir/backend.pid.XXXXXXXX")
instance=${record##*.}
log="$run_dir/backend-$instance.log"
cd "$module"
export MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED=true
nohup java "-Dtimebank.dev.instance=$instance" -jar "$jar" "--spring.profiles.active=$profile" >"$log" 2>&1 </dev/null &
pid=$!
printf '%s\n' "$pid" >"$record"
echo "后端PID=$pid，日志=$log"
for ((i=0; i<90; i++)); do
  if ! kill -0 "$pid" 2>/dev/null; then
    rm -f -- "$record"
    echo "后端已退出，请查看 $log" >&2
    exit 1
  fi
  if grep -Fq 'Started TimecoinWebApplication' "$log" &&
      curl --max-time 2 -fsS "http://127.0.0.1:${SERVER_PORT:-8080}/actuator/health/readiness" >/dev/null 2>&1; then
    echo "后端已就绪"
    exit 0
  fi
  sleep 1
done
echo "等待就绪超时，可查看 $log 或执行bash scripts/dev/stop.sh。" >&2
exit 1
