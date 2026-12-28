#!/bin/sh
# The launcher supplies the socket request in bytes.
limit=/proc/sys/net/core/rmem_max
target=$1
case "$target" in ''|*[!0-9]*) exit 2 ;; esac

# dash reads one byte at a time; a sysctl can return EOF after that first byte.
read_limit() {
    current=$(/bin/cat "$limit") || return 1
    case "$current" in ''|*[!0-9]*) return 1 ;; esac
}

read_limit || exit 3
[ "$current" -ge "$target" ] && exit 0
[ "$current" -lt "$target" ] || exit 3
printf '%s\n' "$target" > "$limit" || exit 4
read_limit && [ "$current" -ge "$target" ] || exit 5
