#!/system/bin/sh
# A reset leaves the Google apps without their permissions (China ROMs have no Google setup
# wizard to grant them), and HyperOS keeps asking before Google may see the installed apps,
# show on the lock screen or start from the background, even after "always allow".
# The first time an app is seen, all its permissions and HyperOS app ops are allowed. Later on the
# user's own choice counts: an update only grants permissions the user never answered, and only app
# ops HyperOS set back to "ask" are allowed again at boot.
STATE=/data/adb/xgoogle_granted
DIR=${0%/*}
[ "$DIR" = "$0" ] && DIR=.
CALENDAR=com.google.android.syncadapters.calendar
TMP_DUMP="$STATE.dump.$$"
TMP_STATE="$STATE.tmp.$$"
WL_DUMP="$STATE.wl.$$"
DOZE_TMP="$STATE.wl.tmp.$$"
cleanup() {
    rm -f "$TMP_DUMP" "$TMP_STATE" "$WL_DUMP" "$DOZE_TMP"
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM
trap 'cleanup; exit 129' HUP
touch "$STATE" 2>/dev/null || true
# Drops the package's line from the state file and writes the given new line, if any.
set_state() {
    pkg_re=$(printf '%s' "$1" | sed 's/\./\\./g')
    if { grep -v "^$pkg_re " "$STATE" 2>/dev/null || true; [ -z "$2" ] || printf '%s %s\n' "$1" "$2"; } > "$TMP_STATE"; then
        mv -f "$TMP_STATE" "$STATE" || rm -f "$TMP_STATE"
    else
        rm -f "$TMP_STATE"
    fi
}
# International ROMs ship Google's calendar sync adapter, so Google accounts sync into the system
# calendar. It is installed once: if the user uninstalls it, it stays uninstalled.
if ! grep -Fqx "installed $CALENDAR" "$STATE" 2>/dev/null && [ -f "$DIR/calendar/GoogleCalendarSyncAdapter.apk" ]; then
    if ! pm path "$CALENDAR" > /dev/null 2>&1; then
        apk_size=$(stat -c %s "$DIR/calendar/GoogleCalendarSyncAdapter.apk" 2>/dev/null | tr -d '[:space:]')
        case "$apk_size" in
            ""|*[!0-9]*) apk_size=$(wc -c < "$DIR/calendar/GoogleCalendarSyncAdapter.apk" 2>/dev/null | tr -d '[:space:]') ;;
        esac
        case "$apk_size" in
            ""|*[!0-9]*) apk_size=0 ;;
        esac
        if [ "$apk_size" -gt 0 ]; then
            if pm install -S "$apk_size" < "$DIR/calendar/GoogleCalendarSyncAdapter.apk" > /dev/null 2>&1; then
                # The sync service lists the new adapter's accounts a moment after the install.
                sleep 3
            fi
        fi
    fi
    pm path "$CALENDAR" > /dev/null 2>&1 && printf 'installed %s\n' "$CALENDAR" >> "$STATE"
fi
for pkg in com.google.android.googlequicksearchbox com.google.android.gms com.google.android.gsf \
        com.android.vending com.google.android.apps.restore com.google.android.apps.bard \
        com.google.android.apps.photos com.google.android.apps.walletnfcrel \
        com.google.android.documentsui com.android.documentsui com.google.android.projection.gearhead "$CALENDAR" \
        com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
    known=0
    grep -Fq "$pkg versionCode=" "$STATE" 2>/dev/null && known=1
    if ! pm path "$pkg" > /dev/null 2>&1; then
        # Uninstalled (and PackageManager is answering): a later install starts over.
        [ "$known" = 1 ] && pm path android > /dev/null 2>&1 && set_state "$pkg" ""
        continue
    fi
    dumpsys -t 10 package "$pkg" 2>/dev/null | cat > "$TMP_DUMP"
    version=$(grep -o 'versionCode=[0-9]*' "$TMP_DUMP" 2>/dev/null | head -n 1 | tr -d '\r')
    if [ -n "$version" ] && ! grep -Fqx "$pkg $version" "$STATE" 2>/dev/null; then
        answered='^$'
        [ "$known" = 1 ] && answered='USER_SET|USER_FIXED'
        # Fixed, hard-restricted and install-time permissions refuse the grant; that is fine.
        # Only user 0 is read: a cloned app or a second space answers the same permissions on its own.
        for perm in $(sed -n '/^ *User 0:/,/^ *User [1-9]/p' "$TMP_DUMP" | grep -o '[a-zA-Z0-9_.]*: granted=false.*' | grep -vE "$answered" | cut -d: -f1 | sort -u); do
            pm grant --user 0 "$pkg" "$perm" > /dev/null 2>&1
        done
        set_state "$pkg" "$version"
    fi
    rm -f "$TMP_DUMP"
    case "$pkg" in
        com.google.android.googlequicksearchbox|com.google.android.apps.bard|com.google.android.documentsui|com.android.documentsui)
            for op in 10008 10020 10021 10022; do
                appops set "$pkg" "$op" allow > /dev/null 2>&1
            done
            ;;
    esac
    # Play services stay fully allowed: every other Google app depends on them.
    modes='ask|ignore|deny'
    [ "$known" = 1 ] && [ "$pkg" != com.google.android.gms ] && [ "$pkg" != com.google.android.gsf ] && modes=ask
    for op in $(appops get "$pkg" 2>/dev/null | grep -oE "MIUIOP\([0-9]+\): ($modes)" | grep -oE '[0-9]+'); do
        appops set "$pkg" "$op" allow > /dev/null 2>&1
    done
done
# Only exempt Google App and DSP hotword enrollment from Deep Doze when Google is the active
# voice interaction service; never hold Gemini (bard) or DocumentsUI out of Deep Doze.
# Record packages we newly added so uninstall.sh (and upgrades) can cleanly remove only our additions.
DOZE_STATE=/data/adb/xapps_doze_added
voice_active=0
case "$(settings get secure voice_interaction_service 2>/dev/null | head -n 1 | tr -d '\r')" in
    com.google.android.googlequicksearchbox/*) voice_active=1 ;;
esac
# Reclaim previously added Doze exemptions for packages that no longer need them.
if [ -f "$DOZE_STATE" ]; then
    reclaim_pkgs="com.google.android.apps.bard com.google.android.documentsui com.android.documentsui"
    if [ "$voice_active" != "1" ]; then
        reclaim_pkgs="$reclaim_pkgs com.google.android.googlequicksearchbox com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle"
    fi
    if : > "$DOZE_TMP" 2>/dev/null; then
        kept_any=0
        while IFS= read -r saved_pkg || [ -n "$saved_pkg" ]; do
            saved_pkg=$(printf '%s' "$saved_pkg" | tr -d '\r')
            [ -n "$saved_pkg" ] || continue
            case " $reclaim_pkgs " in
                *" $saved_pkg "*)
                    dumpsys deviceidle whitelist "-$saved_pkg" > /dev/null 2>&1 || true
                    ;;
                *)
                    printf '%s\n' "$saved_pkg" >> "$DOZE_TMP"
                    kept_any=1
                    ;;
            esac
        done < "$DOZE_STATE"
        if [ "$kept_any" = "1" ]; then
            mv -f "$DOZE_TMP" "$DOZE_STATE" || rm -f "$DOZE_TMP"
        else
            rm -f "$DOZE_TMP" "$DOZE_STATE"
        fi
    else
        rm -f "$DOZE_TMP"
    fi
fi
if [ "$voice_active" = "1" ]; then
    dumpsys deviceidle whitelist 2>/dev/null | cat > "$WL_DUMP"
    for pkg in com.google.android.googlequicksearchbox \
            com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
        pm path "$pkg" > /dev/null 2>&1 || continue
        am set-standby-bucket "$pkg" active > /dev/null 2>&1 || true
        if [ -s "$WL_DUMP" ] && ! grep -Fq ",$pkg," "$WL_DUMP"; then
            if dumpsys deviceidle whitelist "+$pkg" > /dev/null 2>&1; then
                grep -Fqx "$pkg" "$DOZE_STATE" 2>/dev/null || printf '%s\n' "$pkg" >> "$DOZE_STATE"
            fi
        fi
    done
    rm -f "$WL_DUMP"
fi
# A newly installed app stays stopped until it is opened, and the sync service skips stopped apps.
# Each Google account added before the adapter was installed gets calendar sync turned on, as
# when the account is added on an international ROM; a sync the user turned off stays off.
if pm path "$CALENDAR" > /dev/null 2>&1; then
    pm unstop --user 0 "$CALENDAR" > /dev/null 2>&1
    accounts=$(dumpsys -t 10 content 2>/dev/null | grep -oE '[^[:space:]]+/com\.google u0 \[com\.android\.calendar\]' | cut -d/ -f1 | tr -d '\r' | sort -u)
    if [ -n "$accounts" ] && [ -f "$DIR/calendar/sync-setup.dex" ]; then
        ( set -f; CLASSPATH="$DIR/calendar/sync-setup.dex" app_process /system/bin SyncSetup com.android.calendar $accounts ) > /dev/null 2>&1
    fi
fi
# Some China ROMs ship with the backup service deactivated; Google backup and restore need it.
# This only makes the service available: whether Google backs up stays the user's choice.
bmgr activated 2>/dev/null | grep -Fq 'currently activated' || bmgr activate true > /dev/null 2>&1
# Android Switch records the restore in a secure setting; installed from Play it crashes without this.
pm path com.google.android.apps.restore > /dev/null 2>&1 &&
    pm grant --user 0 com.google.android.apps.restore android.permission.WRITE_SECURE_SETTINGS > /dev/null 2>&1
exit 0
