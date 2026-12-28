#!/bin/sh
# Use shell builtins only. The launcher supplies the socket request in bytes.
limit=/proc/sys/net/core/rmem_max
target=$1
case "$target" in ''|*[!0-9]*) exit 2 ;; esac
IFS= read -r current < "$limit" || exit 3
case "$current" in ''|*[!0-9]*) exit 3 ;; esac
[ "$current" -ge "$target" ] && exit 0
[ "$current" -lt "$target" ] || exit 3
printf '%s\n' "$target" > "$limit" || exit 4
IFS= read -r current < "$limit" && [ "$current" -ge "$target" ] || exit 5
