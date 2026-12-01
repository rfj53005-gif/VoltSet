#!/system/bin/sh
set -eu
PATH=/system/bin
export PATH

MODDIR=${0%/*}
BUNDLE="$MODDIR/backend"
SH="$BUNDLE/voltset.sh"
CONF=/data/adb/voltset/persistent/auto-restore.conf

[ -r "$SH" ] || exit 0
[ -r "$CONF" ] && grep -qx 'enabled=1' "$CONF" || exit 0

# Runs on Magisk, APatch, and KernelSU: waits for boot completion, applies the
# initial auto-restore (idempotent with boot-completed.sh under lock), then
# performs a delayed recheck in case a late vendor/HyperOS service resets SDAM2.
i=0
while [ "$(getprop sys.boot_completed 2>/dev/null || true)" != "1" ] && [ "$i" -lt 60 ]; do
    sleep 2
    i=$((i + 1))
done

/system/bin/timeout -k 2s 45s /system/bin/sh "$SH" "$BUNDLE" auto_restore || true

sleep 25
/system/bin/timeout -k 2s 45s /system/bin/sh "$SH" "$BUNDLE" auto_restore --recheck || true
