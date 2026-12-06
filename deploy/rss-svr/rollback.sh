#!/bin/bash
# Optional private WoW endpoint capability environment; mirrors start.sh (S10).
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
    [[ ! -f transport/cert.pem ]] || export RSS_TCP_TLS_CERT="$PWD/transport/cert.pem" RSS_TCP_TLS_KEY="$PWD/transport/key.pem"
    export RSS_TCP_AES_KEY="$(<transport/tcp-key)"
    export RSS_UDP_AES_KEY="$(<transport/udp-key)"
    RSS_SHADOW_USER=$(<transport/shadow-user)
fi

PORT=${PORT:-9900}
FIXED_UDP_PORT=${FIXED_UDP_PORT:-${UDP2RAW_PORT:-9910}}
TCP_EGRESS_CODEC=${TCP_EGRESS_CODEC:-auto}
HTTP_SERVER_PORT=${HTTP_SERVER_PORT:-8082}
REQUIRED_TCP_PORTS=("${PORT}" "${HTTP_SERVER_PORT}")
# 与 start.sh 保持一致：默认不在 JVM 内排队整形，只保留 TCP/UDP 背压。
GLOBAL_TRAFFIC_ENABLED=${GLOBAL_TRAFFIC_ENABLED:-false}
GLOBAL_TRAFFIC_UPLOAD_KBPS=${GLOBAL_TRAFFIC_UPLOAD_KBPS:-6592}
GLOBAL_TRAFFIC_DOWNLOAD_KBPS=${GLOBAL_TRAFFIC_DOWNLOAD_KBPS:-0}
GLOBAL_TRAFFIC_CHECK_INTERVAL_MILLIS=${GLOBAL_TRAFFIC_CHECK_INTERVAL_MILLIS:-100}
FAKE_ENDPOINT_RECOVER_WAIT_MILLIS=${FAKE_ENDPOINT_RECOVER_WAIT_MILLIS:-1200}
FAKE_ENDPOINT_SERVER_EXPIRE_SECONDS=${FAKE_ENDPOINT_SERVER_EXPIRE_SECONDS:-3600}
GLOBAL_UDP_MAX_PENDING_BYTES=${GLOBAL_UDP_MAX_PENDING_BYTES:-131072}
GLOBAL_UDP_MAX_PENDING_PACKETS=${GLOBAL_UDP_MAX_PENDING_PACKETS:-256}
FLOW_DEBUG_FLAGS=${FLOW_DEBUG_FLAGS:-0}
DNS_CACHE_PREFETCH=${DNS_CACHE_PREFETCH:-false}
DNS_CACHE_ENABLED=${DNS_CACHE_ENABLED:-true}
DNS_CACHE_SERVE_EXPIRED=${DNS_CACHE_SERVE_EXPIRED:-true}
DNS_CACHE_STORAGE=${DNS_CACHE_STORAGE:-MEMORY}
DNS_CACHE_MAXIMUM_SIZE=${DNS_CACHE_MAXIMUM_SIZE:-256}
DNS_CACHE_MAXIMUM_BYTES=${DNS_CACHE_MAXIMUM_BYTES:-65536}
DNS_CACHE_SERVE_EXPIRED_TTL_SECONDS=${DNS_CACHE_SERVE_EXPIRED_TTL_SECONDS:-3600}
DNS_CACHE_SERVE_EXPIRED_REPLY_TTL_SECONDS=${DNS_CACHE_SERVE_EXPIRED_REPLY_TTL_SECONDS:-15}
DNS_CACHE_SERVE_EXPIRED_CLIENT_TIMEOUT_MILLIS=${DNS_CACHE_SERVE_EXPIRED_CLIENT_TIMEOUT_MILLIS:-300}
DNS_CACHE_PREFETCH_THRESHOLD_PERCENT=${DNS_CACHE_PREFETCH_THRESHOLD_PERCENT:-10}
JVM_XMS=${JVM_XMS:-128m}
JVM_XMX=${JVM_XMX:-160m}
JVM_MAX_METASPACE=${JVM_MAX_METASPACE:-80m}
JVM_CODE_CACHE=${JVM_CODE_CACHE:-64m}
JVM_MAX_DIRECT=${JVM_MAX_DIRECT:-160m}
REACTOR_THREADS=${REACTOR_THREADS:-1}
NETTY_MAX_ORDER=${NETTY_MAX_ORDER:-8}
MEM_OPTIONS="-Xms${JVM_XMS} -Xmx${JVM_XMX} -Xss256k -XX:MaxMetaspaceSize=${JVM_MAX_METASPACE} -XX:ReservedCodeCacheSize=${JVM_CODE_CACHE} -XX:MaxDirectMemorySize=${JVM_MAX_DIRECT} -XX:+UseCompressedClassPointers"
GC_OPTIONS="-XX:+UseG1GC -XX:MaxGCPauseMillis=30 -XX:ParallelGCThreads=1 -XX:ConcGCThreads=1 -XX:G1ReservePercent=15 -XX:InitiatingHeapOccupancyPercent=35 -XX:+ParallelRefProcEnabled -XX:+ExplicitGCInvokesConcurrent -XX:-OmitStackTraceInFastThrow"
DIAGNOSTIC_OPTIONS="-Dapp.diagnostic.enabled=false -Dapp.diagnostic.h2.enabled=false -Dapp.diagnostic.disk.scan.enabled=false -Dapp.diagnostic.nmt.enabled=false -Dapp.trace.keepDays=0"
FLOW_DEBUG_OPTIONS="-Dapp.net.flowDebug.flags=${FLOW_DEBUG_FLAGS}"
DNS_CACHE_OPTIONS="-Dapp.net.dns.cacheEnabled=${DNS_CACHE_ENABLED} -Dapp.net.dns.prefetch=${DNS_CACHE_PREFETCH} -Dapp.net.dns.serveExpired=${DNS_CACHE_SERVE_EXPIRED} -Dapp.net.dns.cacheStorage=${DNS_CACHE_STORAGE} -Dapp.net.dns.cacheMaximumSize=${DNS_CACHE_MAXIMUM_SIZE} -Dapp.net.dns.cacheMaximumBytes=${DNS_CACHE_MAXIMUM_BYTES} -Dapp.net.dns.serveExpiredTtlSeconds=${DNS_CACHE_SERVE_EXPIRED_TTL_SECONDS} -Dapp.net.dns.serveExpiredReplyTtlSeconds=${DNS_CACHE_SERVE_EXPIRED_REPLY_TTL_SECONDS} -Dapp.net.dns.serveExpiredClientTimeoutMillis=${DNS_CACHE_SERVE_EXPIRED_CLIENT_TIMEOUT_MILLIS} -Dapp.net.dns.prefetchThresholdPercent=${DNS_CACHE_PREFETCH_THRESHOLD_PERCENT}"
APP_OPTIONS="-Dapp.net.reactorThreadAmount=${REACTOR_THREADS} -Dapp.net.connectTimeoutMillis=8000 -Dapp.net.http.serverPort=${HTTP_SERVER_PORT} -Dapp.net.http.serverTls=true -Dapp.net.socks.fakeEndpointRecoverWaitMillis=${FAKE_ENDPOINT_RECOVER_WAIT_MILLIS} -Dapp.net.socks.fakeEndpointServerExpireSeconds=${FAKE_ENDPOINT_SERVER_EXPIRE_SECONDS} -Dapp.net.globalTraffic.enabled=${GLOBAL_TRAFFIC_ENABLED} -Dapp.net.globalTraffic.uploadKilobytesPerSecond=${GLOBAL_TRAFFIC_UPLOAD_KBPS} -Dapp.net.globalTraffic.downloadKilobytesPerSecond=${GLOBAL_TRAFFIC_DOWNLOAD_KBPS} -Dapp.net.globalTraffic.checkIntervalMillis=${GLOBAL_TRAFFIC_CHECK_INTERVAL_MILLIS} -Dapp.net.globalTraffic.tcpBackpressureEnabled=true -Dapp.net.globalTraffic.udpBackpressureEnabled=true -Dapp.net.globalTraffic.udpMaxPendingBytes=${GLOBAL_UDP_MAX_PENDING_BYTES} -Dapp.net.globalTraffic.udpMaxPendingPackets=${GLOBAL_UDP_MAX_PENDING_PACKETS} ${FLOW_DEBUG_OPTIONS} ${DNS_CACHE_OPTIONS} ${DIAGNOSTIC_OPTIONS} -Dio.netty.allocator.type=pooled -Dio.netty.allocator.maxOrder=${NETTY_MAX_ORDER} -Dio.netty.tryReflectionSetAccessible=true"
JDK21_MODULE_OPTS="--add-opens java.base/java.io=ALL-UNNAMED --add-opens java.base/java.net=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.util.concurrent=ALL-UNNAMED --add-opens java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/jdk.internal.misc=ALL-UNNAMED"
DUMP_OPTS="-Xlog:gc*,gc+age=trace,safepoint:file=./gc.log:time,uptime:filecount=10,filesize=10M -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=./heapdump-$(date +%Y%m%d_%H%M%S).hprof -XX:ErrorFile=./hs_err_pid%p.log -XX:+CreateCoredumpOnCrash -XX:+ExitOnOutOfMemoryError --add-exports java.base/jdk.internal.ref=ALL-UNNAMED ${JDK21_MODULE_OPTS}"
BACKUP_PREFIX="app.jar.backup."
MAX_BACKUP_COUNT=5
JAVA_PROCESS_KEYWORD="app.jar -port=${PORT}"
APP_LOG_FILE="${APP_LOG_FILE:-./app.out}"
APP_LOG_MAX_BYTES=${APP_LOG_MAX_BYTES:-33554432}
APP_LOG_DISCARD_BYTES=${APP_LOG_DISCARD_BYTES:-536870912}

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

# 回滚前先把当前 app.jar 归档，避免直接覆盖。
archive_current_jar() {
    local backup_file
    if [ ! -f "app.jar" ]; then
        return 0
    fi

    backup_file=$(next_backup_file)
    mv "app.jar" "${backup_file}"
    echo "${YELLOW}[${LOCAL_TIME}] 已归档当前 jar -> ${backup_file}"
    cleanup_backup_jars
}

restore_latest_jar() {
    if [ ! -f "app.jar.latest" ]; then
        echo "${RED}[${LOCAL_TIME}] 未找到 app.jar.latest，无法回滚"
        return 1
    fi

    archive_current_jar
    mv "app.jar.latest" "app.jar"
    echo "${GREEN}[${LOCAL_TIME}] 已恢复 app.jar.latest -> app.jar"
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

# 优先按命令行杀进程，再检查必需端口，确保回滚前旧进程已退出。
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
    while [ ${wait_count} -lt 30 ]; do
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

echo "${RED}[${LOCAL_TIME}] 回滚模式：正在终止端口 ${PORT}/tcp 与 ${HTTP_SERVER_PORT}/tcp 的旧进程..."
if [ -f /etc/systemd/system/rss-svr.service ]; then
    systemctl stop rss-svr.service >/dev/null 2>&1 || true
fi
stop_old_process || exit 1
restore_latest_jar || exit 1

echo "${YELLOW}[${LOCAL_TIME}] 正在启动 ${PORT}/tcp 的进程，HttpServer 端口 ${HTTP_SERVER_PORT}/tcp..."
if [ -f "${APP_LOG_FILE}" ]; then
    size=$(stat -c%s "${APP_LOG_FILE}" 2>/dev/null || echo 0)
    if [[ "${size}" =~ ^[0-9]+$ ]] && [ "${size}" -ge "${APP_LOG_MAX_BYTES}" ]; then
        echo "${YELLOW}[${LOCAL_TIME}] 截断 ${APP_LOG_FILE} (${size} bytes)"
        : > "${APP_LOG_FILE}"
    fi
fi
jar_has_class() {
    local class_entry="$1"
    if command -v unzip >/dev/null 2>&1; then
        unzip -Z1 app.jar "${class_entry}" >/dev/null 2>&1
        return $?
    fi
    if command -v jar >/dev/null 2>&1; then
        jar tf app.jar | grep -Fqx "${class_entry}"
        return $?
    fi
    return 0
}

if [ -f /etc/systemd/system/rss-svr.service ] && command -v systemctl >/dev/null 2>&1 \
        && jar_has_class "org/rx/net/transport/core/carrier/TransportCarrierManager.class" \
        && jar_has_class "org/rx/net/EgressCodec.class"; then
    echo "${YELLOW}[${LOCAL_TIME}] 检测到 systemd 托管且回滚 JAR 兼容，通过 rss-svr.service 重新拉起..."
    systemctl reset-failed rss-svr.service >/dev/null 2>&1 || true
    systemctl start rss-svr.service
    wait_for_startup "" || { systemctl stop rss-svr.service >/dev/null 2>&1 || true; exit 1; }
    exit 0
fi

EXTRA_ARGS=()
if [ -n "${FIXED_UDP_PORT}" ]; then
    EXTRA_ARGS+=("-fixedUdpPort=${FIXED_UDP_PORT}")
fi
if jar_has_class "org/rx/net/transport/core/carrier/TransportCarrierManager.class"; then
    EXTRA_ARGS+=("-managedUdp2raw=1" "-udp2rawBin=/home/udp2raw/udp2raw" "-udp2rawRawMode=faketcp" "-udp2rawAuthMode=hmac_sha1")
    if [ -n "${UDP2RAW_LISTEN_HOST:-}" ]; then
        EXTRA_ARGS+=("-udp2rawListenHost=${UDP2RAW_LISTEN_HOST}")
    fi
fi
if jar_has_class "org/rx/net/EgressCodec.class"; then
    EXTRA_ARGS+=("-tcpEgressCodec=${TCP_EGRESS_CODEC}")
fi
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-4}"
nohup java ${MEM_OPTIONS} ${GC_OPTIONS} ${APP_OPTIONS} ${DUMP_OPTS} -Dfile.encoding=UTF-8 -jar app.jar -port=${PORT} -shadowMode=1 "${EXTRA_ARGS[@]}" -debug=0 "-shadowUser=${RSS_SHADOW_USER:?missing RSS transport credentials}" "-udpHopPorts=20000-20511" >>"${APP_LOG_FILE}" 2>&1 &
APP_PID=$!
wait_for_startup "${APP_PID}" || exit 1
