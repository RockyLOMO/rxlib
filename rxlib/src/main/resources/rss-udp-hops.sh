# Invoked by RSS on Linux. The caller validates the dedicated range as pairs.
set -eu
first=$1
last=$2
owner_raw=${3:-}
self_udp_ports=${4:-}
owner_tag=$(printf '%s' "$owner_raw" | tr -cd 'A-Za-z0-9_')
if [ -n "$owner_tag" ]; then
    table="rxrss_hop_${first}_${last}_${owner_tag}"
else
    table="rxrss_hop_${first}_${last}"
fi
# Only redirect traffic addressed to this host. This also works on kernels without nft_fib.
v4=$(ip -o -4 addr show | awk '{split($4,a,"/"); print a[1]}' | paste -sd, -)
v6=$(ip -o -6 addr show | awk '{split($4,a,"/"); print a[1]}' | paste -sd, -)
[ -n "$v4$v6" ] || exit 1
# S04c: Clean ONLY dead-PID stale tables owned by this exact range prefix; never touch live tables or global nftables.
if command -v nft >/dev/null 2>&1; then
    for tbl in $(nft list tables inet 2>/dev/null | awk '{print $3}' | grep "^rxrss_hop_${first}_${last}_pid_" || true); do
        stale_pid=$(printf '%s' "$tbl" | sed -n "s/^rxrss_hop_${first}_${last}_pid_\([0-9][0-9]*\).*/\1/p")
        if [ -n "$stale_pid" ] && [ ! -d "/proc/$stale_pid" ]; then
            nft delete table inet "$tbl" 2>/dev/null || true
        fi
    done
fi
# S04b: Merge dedicated hop range into Linux ip_local_reserved_ports (preserve existing reservations; never alter ip_local_port_range).
if [ -w /proc/sys/net/ipv4/ip_local_reserved_ports ]; then
    cur_res=$(cat /proc/sys/net/ipv4/ip_local_reserved_ports 2>/dev/null || true)
    hop_rng="${first}-${last}"
    case ",${cur_res}," in
        *",${hop_rng},"*) ;;
        *)
            if [ -n "$cur_res" ]; then
                printf '%s,%s' "$cur_res" "$hop_rng" > /proc/sys/net/ipv4/ip_local_reserved_ports 2>/dev/null || true
            else
                printf '%s' "$hop_rng" > /proc/sys/net/ipv4/ip_local_reserved_ports 2>/dev/null || true
            fi
            ;;
    esac
fi
# Pre-activation conflict check across BOTH UDP and TCP sockets before installing nft rules (C3/S04).
is_allowed_self_udp() {
    case ",${self_udp_ports}," in
        *",$1,"*) return 0 ;;
        *) return 1 ;;
    esac
}
for proc in /proc/net/udp /proc/net/udp6 /proc/net/tcp /proc/net/tcp6; do
    [ -r "$proc" ] || continue
    for hex in $(awk 'NR>1 {split($2,a,":"); print a[2]}' "$proc"); do
        port=$((0x$hex))
        if [ "$port" -ge "$first" ] && [ "$port" -le "$last" ]; then
            if [ "$proc" = "/proc/net/udp" ] || [ "$proc" = "/proc/net/udp6" ]; then
                if is_allowed_self_udp "$port"; then
                    continue
                fi
            fi
            echo "RSS UDP hop range overlaps active socket on port $port ($proc)" >&2
            exit 1
        fi
    done
done
# Create atomically. An existing table is never flushed or taken over.
{
    echo "create table inet $table"
    echo "add chain inet $table ingress { type nat hook prerouting priority -100; policy accept; }"
    echo "add chain inet $table localout { type nat hook output priority -100; policy accept; }"
    awk -v t="$table" -v f="$first" -v l="$last" 'BEGIN {
        printf "add map inet %s hops { type inet_service : inet_service; elements = { ", t
        for (p = f; p < l; p += 2) printf "%s%d : %d", p == f ? "" : ", ", p + 1, p
        print " }; }"
    }'
    if [ -n "$v4" ]; then echo "add rule inet $table ingress ip daddr { $v4 } meta l4proto udp redirect to :udp dport map @hops"; fi
    if [ -n "$v6" ]; then echo "add rule inet $table ingress ip6 daddr { $v6 } meta l4proto udp redirect to :udp dport map @hops"; fi
    echo "add rule inet $table localout oifname lo meta l4proto udp redirect to :udp dport map @hops"
} | nft -f -
trap 'nft delete table inet "$table" 2>/dev/null || true' EXIT
trap 'exit 0' HUP TERM INT
echo ready
read -r unused || :
