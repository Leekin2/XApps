# The private manifest starts with the device identity. The remaining records
# are "stock SHA256 | expected SHA256 | partition-relative path". Equal hashes
# describe stock configs which already support hotword and need no overlay.
AUDIO="$MODDIR/audio"
ROM_ROOT=${XAPPS_ROM_ROOT:-}
ADB_DIR=${XAPPS_ADB_DIR:-/data/adb}

audio_path() {
    case "$1" in *[!A-Za-z0-9_./+-]*|*/../*|*/./*|*//*) return 1 ;; esac
    case "$1" in vendor/etc/*|odm/etc/*|vendor/odm/etc/*) ;; *) return 1 ;; esac
    case "${1#*/etc/}" in
        audio/*/*/*) return 1 ;;
        audio/*|resourcemanager*.xml) ;;
        *) return 1 ;;
    esac
    case "${1##*/}" in resourcemanager*.xml) return 0 ;; *) return 1 ;; esac
}

# Only these leaves belong to the PAL generator. This also finds orphans
# after a lost manifest or power interruption during publication.
audio_prune() {
    for _part in odm vendor vendor/odm; do
        _etc="$MODDIR/system/$_part/etc"
        for _xml in "$_etc"/resourcemanager*.xml "$_etc/audio"/resourcemanager*.xml \
                    "$_etc/audio"/*/resourcemanager*.xml; do
            [ -f "$_xml" ] || continue
            _rel=${_xml#"$MODDIR/system/"}
            case " $1 " in *" $_rel "*) continue ;; esac
            remove_overlay "$MODDIR" "$_rel" || return 1
        done
    done
}

# Before mounting compare the ROM and our file separately. Afterwards check
# what the audio service will actually read, regardless of the mount backend.
audio_check() {
    [ ! -L "$AUDIO" ] && [ -s "$AUDIO/manifest" ] && [ ! -L "$AUDIO/manifest" ] &&
        [ -f "$AUDIO/state" ] && [ ! -L "$AUDIO/state" ] || return 1
    IFS='|' read -r generation checksum 2>/dev/null < "$AUDIO/state" || return 1
    [ -n "$checksum" ] && [ "$(sha256_of "$AUDIO/manifest")" = "$checksum" ] || return 1
    _count=0
    _stock=0
    _published=""
    {
        IFS= read -r _identity || return 1
        [ "$1" = live ] || [ "$_identity" = "$IDENTITY" ] || return 1
        while IFS='|' read -r _before _after _path; do
            audio_path "$_path" && is_sha256_hex "$_before" && is_sha256_hex "$_after" || return 1
            _target="$ROM_ROOT/$_path"
            if [ "$1" = live ]; then
                if [ -z "$ROM_ROOT" ] && [ -r "/proc/1/root/$_path" ]; then
                    _target="/proc/1/root/$_path"
                fi
                [ "$(sha256_of "$_target")" = "$_after" ] || return 1
            else
                [ "$(sha256_of "$_target")" = "$_before" ] || return 1
                if [ "$_before" != "$_after" ]; then
                    overlay_path "$MODDIR" "$_path" &&
                        [ "$(sha256_of "$_ov_path")" = "$_after" ] &&
                        same_bytes "$_target" "$AUDIO/originals/$_path" || return 1
                fi
            fi
            if [ "$_before" != "$_after" ]; then
                _count=$((_count + 1))
                _published="$_published $_path"
            else
                _stock=1
            fi
        done
    } < "$AUDIO/manifest"
    if [ "$_count" -gt 0 ]; then
        [ "$generation" = "staged:$_count" ] || return 1
    else
        [ "$_stock" = 1 ] && [ "$generation" = already-enabled ] || return 1
    fi
    [ "$1" = live ] || audio_prune "$_published"
}

# "prepared:N" is the legacy APK's ready signal. Never publish it on the
# strength of a staged file alone. This is also safe to repeat after unlock.
verify_audio() {
    case "$(cat "$MODDIR/audio-state" 2>/dev/null)" in
        staged:*|prepared:*|already-enabled|not-loaded) ;;
        *) return 1 ;;
    esac
    if audio_check live; then
        case "$generation" in
            staged:*) write_state "$MODDIR/audio-state" "prepared:$_count" ;;
            already-enabled) write_state "$MODDIR/audio-state" already-enabled ;;
        esac
    else
        write_state "$MODDIR/audio-state" not-loaded
        return 1
    fi
}
