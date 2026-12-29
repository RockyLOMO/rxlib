#!/bin/bash
# Optional private WoW endpoint capability environment; no file keeps previous behavior.
WOW_ENDPOINT_ENV_FILE=/home/rss-svr/wow-endpoint.env
if [[ -e "${WOW_ENDPOINT_ENV_FILE}" ]]; then
  if [[ ! -f "${WOW_ENDPOINT_ENV_FILE}" || -L "${WOW_ENDPOINT_ENV_FILE}" || "$(stat -c '%u:%a' "${WOW_ENDPOINT_ENV_FILE}")" != "0:600" ]]; then
    echo "WoW endpoint environment must be a root-owned regular file with mode 600" >&2
    exit 1
  fi
  set -a
  # shellcheck source=/dev/null
  source "${WOW_ENDPOINT_ENV_FILE}" || exit 1
  set +a
fi
if [[ -n "${RSS_WOW_HTTP_CERTIFICATE_PATH:-}" ]]; then
  if [[ ! -f "${RSS_WOW_HTTP_CERTIFICATE_PATH}" || "${RSS_WOW_HTTP_CERTIFICATE_PATH}" == *'"'* || "${RSS_WOW_HTTP_CERTIFICATE_PATH}" == *$'\n'* || "${RSS_WOW_HTTP_CERTIFICATE_PATH}" == *$'\r'* ]]; then
    echo "Configured WoW endpoint TLS certificate path is invalid" >&2
    exit 1
  fi
  # Java 21 launcher parses quoted options directly; no shell command concatenation.
  export JDK_JAVA_OPTIONS="${JDK_JAVA_OPTIONS:+${JDK_JAVA_OPTIONS} }-Dapp.net.http.serverCertificatePath=\"${RSS_WOW_HTTP_CERTIFICATE_PATH}\""
fi

# 颜色输出
if [[ -t 1 ]]; then
  RED='\033[0;31m'
  GREEN='\033[0;32m'
  YELLOW='\033[1;33m'
  NC='\033[0m'
else
  RED=''
  GREEN=''
  YELLOW=''
  NC=''
fi
LOCAL_TIME=$(date +"%Y-%m-%d %H:%M:%S")
# 获取当前脚本所在目录
SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" &>/dev/null && pwd)
cd "$SCRIPT_DIR" || exit 1
if [[ -d transport ]]; then
    export RSS_TCP_AES_KEY="$(<transport/tcp-key)"
    export RSS_UDP_AES_KEY="$(<transport/udp-key)"
    RSS_SHADOW_USER=$(<transport/shadow-user)
fi

# ==============================================================================
# 1. 服务端口与进程标识
# ==============================================================================
PORT=${PORT:-9900}
FIXED_UDP_PORT=${FIXED_UDP_PORT:-9910}
HTTP_SERVER_PORT=${HTTP_SERVER_PORT:-8082}
REQUIRED_TCP_PORTS=("${PORT}" "${HTTP_SERVER_PORT}")
JAVA_PROCESS_KEYWORD="app.jar -port=${PORT}"

# ==============================================================================
# 2. 发布归档与 stdout 日志轮转
# ==============================================================================
BACKUP_PREFIX="app.jar.backup."
MAX_BACKUP_COUNT=5
APP_LOG_FILE="${APP_LOG_FILE:-./app.out}"
# stdout 只收 JVM/Fury 启动噪音；logback 已写 logs/rss-*_*.log。超限就地截断，避免 app.out 无限增长。
APP_LOG_MAX_BYTES=${APP_LOG_MAX_BYTES:-33554432}
APP_LOG_KEEP=${APP_LOG_KEEP:-3}
APP_LOG_DISCARD_BYTES=${APP_LOG_DISCARD_BYTES:-536870912}

# ==============================================================================
# 3. 协议出口、流控背压与 FakeEndpoint
# ==============================================================================
TCP_EGRESS_CODEC=${TCP_EGRESS_CODEC:-auto}
# 延迟优先：默认关闭 JVM 全局 shaping，避免小文件/尾包进入应用层延迟队列。
# Linux BBR + fq 负责 pacing/fairness；TCP/UDP 背压仍独立开启。
GLOBAL_TRAFFIC_ENABLED=${GLOBAL_TRAFFIC_ENABLED:-false}
GLOBAL_TRAFFIC_UPLOAD_KBPS=${GLOBAL_TRAFFIC_UPLOAD_KBPS:-6592}
GLOBAL_TRAFFIC_DOWNLOAD_KBPS=${GLOBAL_TRAFFIC_DOWNLOAD_KBPS:-0}
GLOBAL_TRAFFIC_CHECK_INTERVAL_MILLIS=${GLOBAL_TRAFFIC_CHECK_INTERVAL_MILLIS:-100}
GLOBAL_UDP_MAX_PENDING_BYTES=${GLOBAL_UDP_MAX_PENDING_BYTES:-131072}
GLOBAL_UDP_MAX_PENDING_PACKETS=${GLOBAL_UDP_MAX_PENDING_PACKETS:-256}
FAKE_ENDPOINT_RECOVER_WAIT_MILLIS=${FAKE_ENDPOINT_RECOVER_WAIT_MILLIS:-1200}
FAKE_ENDPOINT_SERVER_EXPIRE_SECONDS=${FAKE_ENDPOINT_SERVER_EXPIRE_SECONDS:-3600}

# ==============================================================================
# 4. 服务端 DNS 缓存
# ==============================================================================
DNS_CACHE_ENABLED=${DNS_CACHE_ENABLED:-true}
DNS_CACHE_STORAGE=${DNS_CACHE_STORAGE:-MEMORY}
DNS_CACHE_MAXIMUM_SIZE=${DNS_CACHE_MAXIMUM_SIZE:-256}
DNS_CACHE_MAXIMUM_BYTES=${DNS_CACHE_MAXIMUM_BYTES:-65536}
DNS_CACHE_SERVE_EXPIRED=${DNS_CACHE_SERVE_EXPIRED:-true}
DNS_CACHE_SERVE_EXPIRED_TTL_SECONDS=${DNS_CACHE_SERVE_EXPIRED_TTL_SECONDS:-3600}
DNS_CACHE_SERVE_EXPIRED_REPLY_TTL_SECONDS=${DNS_CACHE_SERVE_EXPIRED_REPLY_TTL_SECONDS:-15}
DNS_CACHE_SERVE_EXPIRED_CLIENT_TIMEOUT_MILLIS=${DNS_CACHE_SERVE_EXPIRED_CLIENT_TIMEOUT_MILLIS:-300}
DNS_CACHE_PREFETCH=${DNS_CACHE_PREFETCH:-false}
DNS_CACHE_PREFETCH_THRESHOLD_PERCENT=${DNS_CACHE_PREFETCH_THRESHOLD_PERCENT:-10}

# ==============================================================================
# 5. JVM 资源配额、线程与调试开关（1 vCPU / 896 MiB 基线，可由环境变量覆盖）
# ==============================================================================
JVM_XMS=${JVM_XMS:-128m}
JVM_XMX=${JVM_XMX:-160m}
JVM_MAX_METASPACE=${JVM_MAX_METASPACE:-80m}
JVM_CODE_CACHE=${JVM_CODE_CACHE:-64m}
JVM_MAX_DIRECT=${JVM_MAX_DIRECT:-160m}
REACTOR_THREADS=${REACTOR_THREADS:-1}
NETTY_MAX_ORDER=${NETTY_MAX_ORDER:-8}
FLOW_DEBUG_FLAGS=${FLOW_DEBUG_FLAGS:-0}

# ==============================================================================
# 6. 派生 JVM 与应用启动参数（依赖上方全部配置项）
# ==============================================================================
MEM_OPTIONS="-Xms${JVM_XMS} -Xmx${JVM_XMX} -Xss256k -XX:MaxMetaspaceSize=${JVM_MAX_METASPACE} -XX:ReservedCodeCacheSize=${JVM_CODE_CACHE} -XX:MaxDirectMemorySize=${JVM_MAX_DIRECT} -XX:+UseCompressedClassPointers"
# S11: SerialGC cuts 1-vCPU 896M GC CPU by ~96% and avoids G1 1MiB Humongous/RSet overhead; override via GC_OPTIONS.
GC_OPTIONS="${GC_OPTIONS:--XX:+UseSerialGC -XX:-OmitStackTraceInFastThrow}"
DIAGNOSTIC_OPTIONS="-Dapp.diagnostic.enabled=false -Dapp.diagnostic.h2.enabled=false -Dapp.diagnostic.disk.scan.enabled=false -Dapp.diagnostic.nmt.enabled=false -Dapp.trace.keepDays=0"
FLOW_DEBUG_OPTIONS="-Dapp.net.flowDebug.flags=${FLOW_DEBUG_FLAGS}"
DNS_CACHE_OPTIONS="-Dapp.net.dns.cacheEnabled=${DNS_CACHE_ENABLED} -Dapp.net.dns.prefetch=${DNS_CACHE_PREFETCH} -Dapp.net.dns.serveExpired=${DNS_CACHE_SERVE_EXPIRED} -Dapp.net.dns.cacheStorage=${DNS_CACHE_STORAGE} -Dapp.net.dns.cacheMaximumSize=${DNS_CACHE_MAXIMUM_SIZE} -Dapp.net.dns.cacheMaximumBytes=${DNS_CACHE_MAXIMUM_BYTES} -Dapp.net.dns.serveExpiredTtlSeconds=${DNS_CACHE_SERVE_EXPIRED_TTL_SECONDS} -Dapp.net.dns.serveExpiredReplyTtlSeconds=${DNS_CACHE_SERVE_EXPIRED_REPLY_TTL_SECONDS} -Dapp.net.dns.serveExpiredClientTimeoutMillis=${DNS_CACHE_SERVE_EXPIRED_CLIENT_TIMEOUT_MILLIS} -Dapp.net.dns.prefetchThresholdPercent=${DNS_CACHE_PREFETCH_THRESHOLD_PERCENT}"
APP_OPTIONS="-Dapp.net.reactorThreadAmount=${REACTOR_THREADS} -Dapp.net.connectTimeoutMillis=8000 -Dapp.net.http.serverPort=${HTTP_SERVER_PORT} -Dapp.net.http.serverTls=true -Dapp.net.socks.fakeEndpointRecoverWaitMillis=${FAKE_ENDPOINT_RECOVER_WAIT_MILLIS} -Dapp.net.socks.fakeEndpointServerExpireSeconds=${FAKE_ENDPOINT_SERVER_EXPIRE_SECONDS} -Dapp.net.globalTraffic.enabled=${GLOBAL_TRAFFIC_ENABLED} -Dapp.net.globalTraffic.uploadKilobytesPerSecond=${GLOBAL_TRAFFIC_UPLOAD_KBPS} -Dapp.net.globalTraffic.downloadKilobytesPerSecond=${GLOBAL_TRAFFIC_DOWNLOAD_KBPS} -Dapp.net.globalTraffic.checkIntervalMillis=${GLOBAL_TRAFFIC_CHECK_INTERVAL_MILLIS} -Dapp.net.globalTraffic.tcpBackpressureEnabled=true -Dapp.net.globalTraffic.udpBackpressureEnabled=true -Dapp.net.globalTraffic.udpMaxPendingBytes=${GLOBAL_UDP_MAX_PENDING_BYTES} -Dapp.net.globalTraffic.udpMaxPendingPackets=${GLOBAL_UDP_MAX_PENDING_PACKETS} ${FLOW_DEBUG_OPTIONS} ${DNS_CACHE_OPTIONS} ${DIAGNOSTIC_OPTIONS} -Dio.netty.allocator.type=pooled -Dio.netty.allocator.maxOrder=${NETTY_MAX_ORDER} -Dio.netty.tryReflectionSetAccessible=true"
JDK21_MODULE_OPTS="--add-opens java.base/java.io=ALL-UNNAMED --add-opens java.base/java.net=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.util.concurrent=ALL-UNNAMED --add-opens java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/jdk.internal.misc=ALL-UNNAMED"
DUMP_OPTS="-Xlog:gc*,gc+age=trace,safepoint:file=./gc.log:time,uptime:filecount=10,filesize=10M -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=./heapdump-$(date +%Y%m%d_%H%M%S).hprof -XX:ErrorFile=./hs_err_pid%p.log -XX:+CreateCoredumpOnCrash -XX:+ExitOnOutOfMemoryError --add-exports java.base/jdk.internal.ref=ALL-UNNAMED ${JDK21_MODULE_OPTS}"

# 生成不会冲突的历史 jar 名称。
next_backup_file() {
    local ts index backup_file
    ts=$(date +%Y%m%d_%H%M%S)
    index=0
    while true; do
        backup_file="${BACKUP_PREFIX}${ts}"
        if [ ${index} -gt 0 ]; then
            backup_file="${backup_file}_${index}"
        fi
        backup_file="${backup_file}.jar"
        if [ ! -e "${backup_file}" ]; then
            echo "${backup_file}"
            return 0
        fi
        index=$((index + 1))
    done
}

# 只保留最近 5 个历史 jar，避免归档无限增长。
cleanup_backup_jars() {
    local backup_files remove_count
    shopt -s nullglob
    backup_files=( ${BACKUP_PREFIX}*.jar )
    shopt -u nullglob
    if [ ${#backup_files[@]} -le ${MAX_BACKUP_COUNT} ]; then
        return 0
    fi

    remove_count=$((${#backup_files[@]} - MAX_BACKUP_COUNT))
    printf '%s\n' "${backup_files[@]}" | sort | head -n "${remove_count}" | while IFS= read -r old_file; do
        rm -f "${old_file}"
    done
}

next_app_log_archive() {
    local ts index dest
    ts=$(date +%Y%m%d_%H%M%S)
    index=0
    while true; do
        dest="${APP_LOG_FILE}.${ts}"
        if [ ${index} -gt 0 ]; then
            dest="${dest}_${index}"
        fi
        dest="${dest}.gz"
        if [ ! -e "${dest}" ]; then
            echo "${dest}"
            return 0
        fi
        index=$((index + 1))
    done
}

cleanup_app_log_archives() {
    local files remove_count
    shopt -s nullglob
    files=( ${APP_LOG_FILE}.*.gz )
    shopt -u nullglob
    if [ ${#files[@]} -le ${APP_LOG_KEEP} ]; then
        return 0
    fi
    remove_count=$((${#files[@]} - APP_LOG_KEEP))
    printf '%s\n' "${files[@]}" | sort | head -n "${remove_count}" | while IFS= read -r old_file; do
        rm -f "${old_file}"
    done
}

# copytruncate：截断同一 inode，正在 append 的 JVM 不会丢 fd。
# 超过 APP_LOG_DISCARD_BYTES 的 stdout 当垃圾丢弃，不归档。
rotate_app_out() {
    local size dest force="${1:-}"
    [ -f "${APP_LOG_FILE}" ] || return 0
    size=$(stat -c%s "${APP_LOG_FILE}" 2>/dev/null || echo 0)
    if ! [[ "${size}" =~ ^[0-9]+$ ]]; then
        size=0
    fi
    if [ "${size}" -eq 0 ]; then
        return 0
    fi
    if [ "${force}" != "force" ] && [ "${size}" -lt "${APP_LOG_MAX_BYTES}" ]; then
        return 0
    fi
    if [ "${size}" -ge "${APP_LOG_DISCARD_BYTES}" ]; then
        echo "${YELLOW}[${LOCAL_TIME}] ${APP_LOG_FILE} 已 ${size} bytes，超过丢弃阈值，直接截断不归档"
        : > "${APP_LOG_FILE}"
        return 0
    fi
    dest=$(next_app_log_archive)
    echo "${YELLOW}[${LOCAL_TIME}] 轮转 ${APP_LOG_FILE} (${size} bytes) -> ${dest}"
    if command -v gzip >/dev/null 2>&1; then
        gzip -c "${APP_LOG_FILE}" > "${dest}" || return 1
    else
        dest="${dest%.gz}"
        cp -f "${APP_LOG_FILE}" "${dest}" || return 1
    fi
    : > "${APP_LOG_FILE}"
    cleanup_app_log_archives
}

install_app_log_cron() {
    local cron_file="/etc/cron.d/rss-svr-app-out"
    local cron_body
    cron_body="0 3 * * * root cd ${SCRIPT_DIR} && /bin/bash ${SCRIPT_DIR}/start.sh rotate-logs >/dev/null 2>&1"
    if [ "$(id -u)" -ne 0 ]; then
        return 0
    fi
    if [ -f "${cron_file}" ] && grep -Fq "start.sh rotate-logs" "${cron_file}"; then
        return 0
    fi
    printf '%s\n' "${cron_body}" > "${cron_file}"
    chmod 644 "${cron_file}" 2>/dev/null || true
    echo "${YELLOW}[${LOCAL_TIME}] 已安装 ${cron_file}，每天 03:00 轮转 ${APP_LOG_FILE}"
}

# 发布前先把旧的 latest 归档，再保留当前包为 latest。
rotate_latest_jar() {
    local backup_file
    if [ ! -f "app.jar.latest" ]; then
        return 0
    fi

    backup_file=$(next_backup_file)
    mv "app.jar.latest" "${backup_file}"
    echo "${YELLOW}[${LOCAL_TIME}] 已归档历史 latest -> ${backup_file}"
    cleanup_backup_jars
}

port_in_use() {
    local port="${1:-$PORT}"
    if command -v ss >/dev/null 2>&1; then
        ss -ltn 2>/dev/null | awk '{print $4}' | grep -Eq "(^|:)${port}$" && return 0
    fi
    if command -v netstat >/dev/null 2>&1; then
        netstat -ltn 2>/dev/null | awk '{print $4}' | grep -Eq "(^|:)${port}$" && return 0
    fi
    return 1
}

any_required_port_in_use() {
    local port
    for port in "${REQUIRED_TCP_PORTS[@]}"; do
        if port_in_use "${port}"; then
            return 0
        fi
    done
    return 1
}

print_required_port_status() {
    local port state
    for port in "${REQUIRED_TCP_PORTS[@]}"; do
        state="free"
        if port_in_use "${port}"; then
            state="in-use"
        fi
        echo "${YELLOW}[${LOCAL_TIME}] port ${port}/tcp ${state}"
    done
}

kill_by_pattern() {
    local signal="$1"
    local pid_list pid

    pid_list=$(pgrep -f "${JAVA_PROCESS_KEYWORD}" 2>/dev/null)
    [ -z "${pid_list}" ] && return 0

    while IFS= read -r pid; do
        if [ -n "${pid}" ]; then
            kill "${signal}" "${pid}" >/dev/null 2>&1 || true
        fi
    done <<EOF
${pid_list}
EOF
}

process_exists() {
    pgrep -f "${JAVA_PROCESS_KEYWORD}" >/dev/null 2>&1
}

get_process_pid() {
    pgrep -f "${JAVA_PROCESS_KEYWORD}" | head -1
}

pid_alive() {
    local pid="$1"
    [ -n "${pid}" ] && kill -0 "${pid}" >/dev/null 2>&1
}

# 优先按端口杀进程，端口未绑定时再按命令行兜底，确保发布前旧进程已退出。
stop_old_process() {
    local wait_count

    if process_exists; then
        echo "${YELLOW}[${LOCAL_TIME}] 检测到残留进程，按命令行补充终止..."
        kill_by_pattern "-15"
    fi

    wait_count=0
    while [ ${wait_count} -lt 15 ]; do
        if ! any_required_port_in_use && ! process_exists; then
            echo "${GREEN}[${LOCAL_TIME}] 旧进程已完全退出"
            return 0
        fi
        sleep 1
        wait_count=$((wait_count + 1))
    done

    if process_exists || any_required_port_in_use; then
        echo "${YELLOW}[${LOCAL_TIME}] 旧进程未在超时内退出，执行强制终止..."
        kill_by_pattern "-9"
        sleep 1
    fi

    if process_exists || any_required_port_in_use; then
        echo "${RED}[${LOCAL_TIME}] 旧进程仍未退出，请检查权限或手动处理"
        print_required_port_status
        return 1
    fi
    echo "${GREEN}[${LOCAL_TIME}] 旧进程已强制终止"
    return 0
}

# 启动后等待端口真正绑定，避免 JVM 已启动但服务尚未完成初始化时误判失败。
wait_for_startup() {
    local wait_count pid

    pid="${1:-}"
    wait_count=0
    # A 1-core host can spend more than 30s in class loading and heap pretouch before bind.
    while [ ${wait_count} -lt 120 ]; do
        if [ -n "${pid}" ]; then
            if ! pid_alive "${pid}"; then
                echo "${RED}[${LOCAL_TIME}] 启动失败！进程已退出，请手动查看 ${APP_LOG_FILE}"
                return 1
            fi
        elif ! process_exists; then
            echo "${RED}[${LOCAL_TIME}] 启动失败！进程已退出，请手动执行查看错误"
            return 1
        fi

        if port_in_use "${PORT}" && port_in_use "${HTTP_SERVER_PORT}"; then
            PID="${pid:-$(get_process_pid)}"
            echo "${GREEN}[${LOCAL_TIME}] 启动成功！PID: ${PID}，端口 ${PORT}/tcp 与 ${HTTP_SERVER_PORT}/tcp 均已绑定"
            return 0
        fi

        if [ ${wait_count} -eq 0 ]; then
            echo "${YELLOW}[${LOCAL_TIME}] 进程已启动，等待端口 ${PORT}/tcp 与 ${HTTP_SERVER_PORT}/tcp 完成绑定... PID: ${pid}"
        fi
        sleep 1
        wait_count=$((wait_count + 1))
    done

    pid="${pid:-$(get_process_pid)}"
    echo "${RED}[${LOCAL_TIME}] 启动超时！进程仍在运行但必需端口未全部绑定，PID: ${pid}"
    print_required_port_status
    return 1
}

# 用法提示
UNIT_NAME="rss-svr.service"

install_supervisor() {
    local unit="/etc/systemd/system/${UNIT_NAME}"
    local source="${SCRIPT_DIR}/rss-svr.service"
    if [ "$(id -u)" -ne 0 ] || ! command -v systemctl >/dev/null 2>&1; then
        echo "RSS 保活需要 root 和 systemd" >&2
        return 1
    fi
    if [ ! -f "${source}" ]; then
        echo "缺少 ${source}" >&2
        return 1
    fi
    if [ ! -f "${unit}" ] || ! cmp -s "${source}" "${unit}"; then
        cp -f "${source}" "${unit}"
        chmod 644 "${unit}"
        systemctl daemon-reload
    fi
    systemctl enable "${UNIT_NAME}" >/dev/null
}

retire_watchdog() {
    local current filtered
    current="$(crontab -l 2>/dev/null || true)"
    if printf '%s\n' "${current}" | grep -q 'rss-svr-watchdog'; then
        filtered="$(printf '%s\n' "${current}" | grep -v 'rss-svr-watchdog' | sed '/^$/d')"
        printf '%s\n' "${filtered}" | crontab -
        echo "${YELLOW}[${LOCAL_TIME}] 已去掉每分钟 rss-svr-watchdog，改由 systemd 保活"
    fi
}

launch_foreground() {
    local fixed_udp_arg=""
    rotate_app_out
    install_app_log_cron
    if [ -n "${FIXED_UDP_PORT}" ]; then
        fixed_udp_arg="-fixedUdpPort=${FIXED_UDP_PORT}"
    fi
    # UDP2RAW_LISTEN_HOST is optional. [::] makes the one managed udp2raw process accept IPv6.
    # Leave it unset on IPv4-only listeners; 0.0.0.0 stays the JVM default.
    local udp2raw_listen_arg=""
    if [ -n "${UDP2RAW_LISTEN_HOST:-}" ]; then
        udp2raw_listen_arg="-udp2rawListenHost=${UDP2RAW_LISTEN_HOST}"
    fi
    export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-4}"
    exec java ${MEM_OPTIONS} ${GC_OPTIONS} ${APP_OPTIONS} ${DUMP_OPTS} -Dfile.encoding=UTF-8 -jar app.jar -port=${PORT} -shadowMode=1 ${fixed_udp_arg} -managedUdp2raw=1 -udp2rawBin=/home/udp2raw/udp2raw -udp2rawRawMode=faketcp -udp2rawAuthMode=hmac_sha1 ${udp2raw_listen_arg:+"$udp2raw_listen_arg"} "-tcpEgressCodec=${TCP_EGRESS_CODEC}" -debug=0 "-shadowUser=${RSS_SHADOW_USER:?missing RSS transport credentials}" "-udpHopPorts=20000-20511" >>"${APP_LOG_FILE}" 2>&1
    echo "无法前台启动 java" >&2
    exit 1
}

wait_until_listening() {
    local waited=0
    while [ "${waited}" -lt 120 ]; do
        if port_in_use "${PORT}" && port_in_use "${HTTP_SERVER_PORT}" && process_exists; then
            echo "${GREEN}[${LOCAL_TIME}] 启动成功！PID: $(get_process_pid)，端口 ${PORT}/tcp 与 ${HTTP_SERVER_PORT}/tcp 均已绑定"
            return 0
        fi
        sleep 1
        waited=$((waited + 1))
    done
    echo "${RED}[${LOCAL_TIME}] 启动超时！进程未在 120 秒内绑定必需端口"
    print_required_port_status
    return 1
}

start_service() {
    systemctl reset-failed "${UNIT_NAME}" >/dev/null 2>&1 || true
    systemctl start "${UNIT_NAME}"
    if ! wait_until_listening; then
        systemctl stop "${UNIT_NAME}" >/dev/null 2>&1 || true
        return 1
    fi
    retire_watchdog
}

usage() {
    echo "用法: $0 [publish|start|supervise|run|rotate-logs]"
    echo "  publish   : 发布模式（会先终止端口 ${PORT} 的旧进程，然后由 systemd 启动）"
    echo "  start     : 未运行时由 systemd 启动；已运行则不动进程"
    echo "  supervise : 安装 systemd 开机与崩溃拉起，并把当前进程交给 systemd"
    echo "  run       : 前台运行，仅供 systemd 调用"
    echo "  rotate-logs : 按大小轮转/截断 ${APP_LOG_FILE}，不重启进程"
    exit 1
}
# 检查是否提供参数
if [ $# -ne 1 ]; then
    usage
fi
ACTION="$1"

if [ "$ACTION" = "rotate-logs" ]; then
    rotate_app_out force
    install_app_log_cron
    exit 0
fi

if [ "$ACTION" = "run" ]; then
    launch_foreground
fi

install_supervisor || exit 1

if [ "$ACTION" = "publish" ]; then
    echo "${RED}[${LOCAL_TIME}] 发布模式：正在终止端口 ${PORT}/tcp 与 ${HTTP_SERVER_PORT}/tcp 的旧进程..."
    systemctl stop "${UNIT_NAME}" >/dev/null 2>&1 || true
    stop_old_process || exit 1
    if [ -f "app.jar.publish" ]; then
        rotate_latest_jar
        if [ -f "app.jar" ]; then
            mv "app.jar" "app.jar.latest"
        fi
        mv "app.jar.publish" "app.jar"
    fi
    echo "${YELLOW}[${LOCAL_TIME}] 正在由 systemd 启动 ${PORT}/tcp，HttpServer 端口 ${HTTP_SERVER_PORT}/tcp..."
    start_service || exit 1
elif [ "$ACTION" = "supervise" ]; then
    if systemctl is-active --quiet "${UNIT_NAME}" && process_exists && port_in_use "${PORT}" && port_in_use "${HTTP_SERVER_PORT}"; then
        echo "${GREEN}[${LOCAL_TIME}] systemd 已在保活，PID: $(get_process_pid)"
        exit 0
    fi
    echo "${YELLOW}[${LOCAL_TIME}] 把现有进程交给 systemd..."
    systemctl stop "${UNIT_NAME}" >/dev/null 2>&1 || true
    stop_old_process || exit 1
    start_service || exit 1
elif [ "$ACTION" = "start" ]; then
    echo "${RED}[${LOCAL_TIME}] 启动模式：正在检测端口 ${PORT}/tcp 与 ${HTTP_SERVER_PORT}/tcp 的进程..."
    if systemctl is-active --quiet "${UNIT_NAME}" || process_exists; then
        PID=$(get_process_pid)
        print_required_port_status
        if [ -n "${PID}" ]; then
            echo "${GREEN}[${LOCAL_TIME}] ${PORT}/tcp 已运行，PID: ${PID}"
            exit 0
        fi
    fi
    if any_required_port_in_use && ! process_exists; then
        echo "${RED}[${LOCAL_TIME}] 必需端口被占用，但未找到匹配进程，请手动检查 ${HTTP_SERVER_PORT}/${PORT} 占用者"
        exit 1
    fi
    echo "${YELLOW}[${LOCAL_TIME}] 正在由 systemd 启动 ${PORT}/tcp，HttpServer 端口 ${HTTP_SERVER_PORT}/tcp..."
    start_service || exit 1
else
    echo "错误：无效参数 '$ACTION'"
    usage
fi
