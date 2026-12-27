# File operations inside the module only. The installer owns partition aliases.
# Paths below system/ are relative, e.g. vendor/etc/audio/resourcemanager.xml.
overlay_path() {
    [ -n "$1" ] && [ "$1" != / ] && [ -d "$1" ] && [ ! -L "$1/system" ] || return 1
    case "/$2/" in *//*|*/../*|*/./*) return 1 ;; esac
    _ov_path="$1/system"
    _ov_rest=$2
    while [ -n "$_ov_rest" ]; do
        _ov_part=${_ov_rest%%/*}
        _ov_path="$_ov_path/$_ov_part"
        if [ -L "$_ov_path" ]; then
            # KernelSU can promote a partition and leave system/vendor -> ../vendor.
            # Hybrid Mount keeps the directory here and links in the other direction.
            case "$_ov_part" in vendor|odm|product|system_ext) ;; *) return 1 ;; esac
            [ "$_ov_path" = "$1/system/$_ov_part" ] &&
                [ "$(readlink "$_ov_path")" = "../$_ov_part" ] &&
                [ ! -L "$1/$_ov_part" ] && [ -d "$1/$_ov_part" ] || return 1
        fi
        [ "$_ov_part" != "$_ov_rest" ] || break
        _ov_rest=${_ov_rest#*/}
    done
}

prune_overlay_dirs() {
    _od_dir=$1
    while [ "$_od_dir" != "$2/system" ] && [ ! -L "$_od_dir" ]; do
        case "$_od_dir" in "$2/system/"*) ;; *) break ;; esac
        rmdir "$_od_dir" 2>/dev/null || break
        _od_dir=${_od_dir%/*}
    done
    return 0
}

remove_overlay() {
    overlay_path "$1" "$2" || return 1
    rm -f "$_ov_path" || return 1
    prune_overlay_dirs "${_ov_path%/*}" "$1"
}

run_chcon() {
    chcon "$@" 2>/dev/null || { [ -n "$BB" ] && "$BB" chcon "$@" 2>/dev/null; }
}

# Inherit a vendor file's actual context where available. New system files have
# no reference on the ROM and use the caller's default.
label_copy() {
    _lc_ctx=""
    if [ -n "$2" ] && [ -e "$2" ]; then
        _lc_ctx=$(/system/bin/ls -dZ "$2" 2>/dev/null || ls -dZ "$2" 2>/dev/null)
        _lc_ctx=${_lc_ctx%% *}
    fi
    case "$_lc_ctx" in u:object_r:*:s0*) ;; *) _lc_ctx=$3 ;; esac
    chown 0:0 "$1" && chmod "$4" "$1" || return 1
    run_chcon "$_lc_ctx" "$1" || return 2
}

# publish_overlay MODULE RELATIVE_FILE SOURCE [ROM_FILE [DEFAULT_CONTEXT]]
# Returns 2 for a label failure, 1 for I/O. OVERLAY_CHANGED tells GPP whether
# there is anything new. Never expose an incomplete file or temp in system/.
publish_overlay() {
    OVERLAY_CHANGED=0
    overlay_path "$1" "$2" && [ -s "$3" ] && [ ! -d "$_ov_path" ] || return 1
    if [ -f "$_ov_path" ] && same_bytes "$3" "$_ov_path"; then
        return 0
    fi
    _ov_dir=${_ov_path%/*}
    _ov_ref=${4:-}
    _ov_default=${5:-u:object_r:system_file:s0}
    _ov_tmp="$1/.overlay.$$"
    [ ! -e "$_ov_tmp" ] && [ ! -L "$_ov_tmp" ] || return 1
    if (
        trap 'rm -f "$_ov_tmp"' EXIT
        cp "$3" "$_ov_tmp" || exit 1
        label_copy "$_ov_tmp" "$_ov_ref" "$_ov_default" 0644 || exit $?
        mkdir -p "$_ov_dir" || exit 1
        while [ "$_ov_dir" != "$1/system" ]; do
            _ov_ref=${_ov_ref%/*}
            # Operate on the real directory, never relabel an installer symlink.
            if [ ! -L "$_ov_dir" ]; then
                label_copy "$_ov_dir" "$_ov_ref" "$_ov_default" 0755 || exit $?
            fi
            _ov_dir=${_ov_dir%/*}
        done
        mv -f "$_ov_tmp" "$_ov_path"
    ); then
        OVERLAY_CHANGED=1
    else
        _ov_rc=$?
        prune_overlay_dirs "$_ov_dir" "$1"
        return "$_ov_rc"
    fi
}

cleanup_gpp_overlays() {
    for _gpp_rel in product/etc/displayconfig/gpp_app_list system_ext/etc/gpp_app_list; do
        overlay_path "$1" "$_gpp_rel" || continue
        rm -f "$_ov_path."*.tmp
        remove_overlay "$1" "$_gpp_rel"
    done
}
