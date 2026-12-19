# Shared by customize.sh and service.sh: install the bundled XApps app (when this zip carries it)
# and enable it in LSPosed with its whole scope. Prints one line per step.
XAPPS_PKG=io.github.leekin2.xapps
LSPD_DB=/data/adb/lspd/config/modules_config.db
APK_CERT_FILE=/data/adb/xapps_apk.cert
LEGACY_APK_HASH_FILE=/data/adb/xapps_apk.sha256
# Current XApps signing certificate SHA-256 fingerprint (used when no prior cert is pinned on /data/adb).
PINNED_CERT_SHA256=a5d715476898370bac43e4ea4d9954eadeaf5d512410b8e73be1fd03a9db797b
SCOPE_VC_FILE=/data/adb/xapps_scope_vc
GPP_OPT_IN_FILE=${XAPPS_GPP_OPT_IN:-/data/adb/xapps_gpp_on}
# The separate modules XApps replaces; XReply was merged into XNotify 4.0.
OLD_APPS="io.github.leekin2.xgoogle io.github.leekin2.xsecurity io.github.leekin2.xnotify io.github.leekin2.xreply io.github.leekin2.xaod"

_xapps_list_features() {
  _xapps_feats=$(pm list features 2>/dev/null | tr -d '\r')
  if ! printf '%s\n' "$_xapps_feats" | grep -q '^feature:'; then
    _xapps_feats=$(cmd package list features 2>/dev/null | tr -d '\r')
  fi
  printf '%s\n' "$_xapps_feats"
}

is_tablet() {
  _xapps_chars=$(getprop ro.build.characteristics 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
  case "$_xapps_chars" in
    *tablet*) return 0 ;;
  esac
  for _xapps_dp in ro.product.device ro.product.vendor.device ro.product.odm.device; do
    _xapps_dev=$(getprop "$_xapps_dp" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$_xapps_dev" in
      nabu|elish|enuma|dagu|pipa|liuqin|yudi|sheng|yunluo|xun|dizi|ruan|uke|muyu|yingtian|flute|piano|turner|flare|spark)
        return 0
        ;;
    esac
  done
  for _xapps_mp in ro.product.marketname ro.product.vendor.marketname ro.product.odm.marketname ro.product.model; do
    _xapps_mn=$(getprop "$_xapps_mp" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    [ -n "$_xapps_mn" ] || continue
    case "$_xapps_mn" in
      *"xiaomi pad"*|*"redmi pad"*|*"poco pad"*|*"mi pad"*|*"k pad"*)
        return 0
        ;;
    esac
    if printf '%s\n' "$_xapps_mn" | grep -Eq '(^|[^a-z0-9])pad([^a-z0-9]|$)'; then
      return 0
    fi
  done
  return 1
}

device_display_name() {
  for _xapps_np in ro.product.marketname ro.product.odm.marketname ro.product.vendor.marketname ro.product.model; do
    _xapps_nv=$(getprop "$_xapps_np" 2>/dev/null | tr -d '\r')
    [ -n "$_xapps_nv" ] && { printf '%s\n' "$_xapps_nv"; return 0; }
  done
  printf 'unknown\n'
}

device_codename() {
  for _xapps_cp in ro.product.device ro.product.odm.device ro.product.vendor.device; do
    _xapps_cv=$(getprop "$_xapps_cp" 2>/dev/null | tr -d '\r')
    [ -n "$_xapps_cv" ] && { printf '%s\n' "$_xapps_cv"; return 0; }
  done
  printf 'unknown\n'
}

user0_unlocked() {
  [ "$(getprop sys.user.0.ce_available 2>/dev/null | tr -d '\r')" = "true" ] ||
    [ -d /data/user/0/com.google.android.googlequicksearchbox/shared_prefs ] ||
    [ -d /data/user/0/com.android.settings/shared_prefs ]
}

is_xaod_explicitly_enabled() {
  for _xapps_hp in "/data/user/0/$XAPPS_PKG/shared_prefs/xapps_hub_switches.xml" \
                   "/data/data/$XAPPS_PKG/shared_prefs/xapps_hub_switches.xml"; do
    [ -r "$_xapps_hp" ] && [ ! -L "$_xapps_hp" ] || continue
    grep -Eq '<boolean[[:space:]]+name="aod"[[:space:]]+value="true"[[:space:]]*/>' "$_xapps_hp" 2>/dev/null && return 0
    grep -Eq '<boolean[[:space:]]+value="true"[[:space:]]+name="aod"[[:space:]]*/>' "$_xapps_hp" 2>/dev/null && return 0
    return 1
  done
  return 1
}

is_quick_entries_enabled() {
  for _xapps_qp in "/data/user/0/$XAPPS_PKG/shared_prefs/xgoogle_ui.xml" \
                   "/data/data/$XAPPS_PKG/shared_prefs/xgoogle_ui.xml" \
                   "/data/user/0/io.github.leekin2.xgoogle/shared_prefs/xgoogle_ui.xml" \
                   "/data/data/io.github.leekin2.xgoogle/shared_prefs/xgoogle_ui.xml"; do
    [ -r "$_xapps_qp" ] && [ ! -L "$_xapps_qp" ] || continue
    grep -Eq '<boolean[[:space:]]+name="feature_quick_entries"[[:space:]]+value="true"[[:space:]]*/>' "$_xapps_qp" 2>/dev/null && return 0
    grep -Eq '<boolean[[:space:]]+value="true"[[:space:]]+name="feature_quick_entries"[[:space:]]*/>' "$_xapps_qp" 2>/dev/null && return 0
    return 1
  done
  return 1
}

# Removes generated Qualcomm GPP whitelist overlays and empty overlay-only parent dirs
# without touching any other XMLs under product/etc (permissions, sysconfig, etc.).
cleanup_gpp_overlays() {
  _xapps_gpp_dir="$1"
  [ -n "$_xapps_gpp_dir" ] || return 0
  rm -f "$_xapps_gpp_dir/system/product/etc/displayconfig/gpp_app_list" \
        "$_xapps_gpp_dir/system/product/etc/displayconfig/gpp_app_list."*.tmp \
        "$_xapps_gpp_dir/system/system_ext/etc/gpp_app_list" \
        "$_xapps_gpp_dir/system/system_ext/etc/gpp_app_list."*.tmp 2>/dev/null || true
  rmdir "$_xapps_gpp_dir/system/product/etc/displayconfig" 2>/dev/null || true
  rmdir "$_xapps_gpp_dir/system/system_ext/etc" 2>/dev/null || true
  rmdir "$_xapps_gpp_dir/system/system_ext" 2>/dev/null || true
}

# Returns 0 only on non-XRING, non-MediaTek devices with Qualcomm gppservice hardware.
has_qualcomm_gpp_service() {
  for _xapps_gp in ro.mi.os.soc.vendor ro.soc.manufacturer ro.board.platform ro.hardware ro.hardware.chipname ro.soc.model ro.product.board; do
    _xapps_gv=$(getprop "$_xapps_gp" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$_xapps_gv" in
      *xring*|*o1_asic*|*o3_asic*) return 1 ;;
    esac
  done
  _xapps_gm=$(getprop ro.soc.manufacturer 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
  _xapps_gmod=$(getprop ro.soc.model 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
  case "$_xapps_gm:$_xapps_gmod" in
    xiaomi:o1|xiaomi:o1*|xiaomi:o3|xiaomi:o3*) return 1 ;;
  esac
  for _xapps_gd in ro.product.device ro.product.vendor.device ro.product.odm.device ro.product.system.device; do
    _xapps_gdv=$(getprop "$_xapps_gd" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$_xapps_gdv" in
      dijun|jinghu|violin|yingtian|lhasa) return 1 ;;
    esac
  done
  for _xapps_mp in ro.mi.os.soc.vendor ro.soc.manufacturer ro.board.platform ro.hardware ro.hardware.chipname ro.soc.model ro.mediatek.platform; do
    _xapps_mv=$(getprop "$_xapps_mp" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$_xapps_mv" in
      mt[0-9]*|mtk|mtk_*|mtk-*|*mediatek*|*dimensity*) return 1 ;;
    esac
  done
  [ -x "${XAPPS_GPP_BIN_SYSEXT:-/system_ext/bin/gppservice}" ] && return 0
  [ -x "${XAPPS_GPP_BIN_VENDOR:-/vendor/bin/gppservice}" ] && return 0
  [ "$(getprop ro.vendor.display.gppservice.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')" = "true" ] && return 0
  return 1
}

# Fail-closed check for whether an existing XApps install explicitly opted into GPP (GT_SUPER_RES /
# KASHI_GAME_ALL) with the XSecurity part enabled. Optional args ($1 hub_xml, $2 sec_xml, $3 state_xml)
# allow deterministic unit testing without touching /data.
is_gpp_opt_in_enabled_in_prefs() {
  _xapps_st=""
  _xapps_hp=""
  _xapps_sp=""
  if [ "$#" -gt 0 ]; then
    [ -n "$1" ] && [ -r "$1" ] && [ ! -L "$1" ] && _xapps_hp="$1"
    [ -n "${2:-}" ] && [ -r "$2" ] && [ ! -L "$2" ] && _xapps_sp="$2"
    [ -n "${3:-}" ] && [ -r "$3" ] && [ ! -L "$3" ] && _xapps_st="$3"
  else
    for _cand in "/data/user/0/$XAPPS_PKG/shared_prefs/xapps_gpp_opt_in_state.xml" \
                 "/data/data/$XAPPS_PKG/shared_prefs/xapps_gpp_opt_in_state.xml"; do
      [ -r "$_cand" ] && [ ! -L "$_cand" ] && { _xapps_st="$_cand"; break; }
    done
    for _cand in "/data/user/0/$XAPPS_PKG/shared_prefs/xapps_hub_switches.xml" \
                 "/data/data/$XAPPS_PKG/shared_prefs/xapps_hub_switches.xml"; do
      [ -r "$_cand" ] && [ ! -L "$_cand" ] && { _xapps_hp="$_cand"; break; }
    done
    for _cand in "/data/user/0/$XAPPS_PKG/shared_prefs/xsecurity_switches.xml" \
                 "/data/data/$XAPPS_PKG/shared_prefs/xsecurity_switches.xml"; do
      [ -r "$_cand" ] && [ ! -L "$_cand" ] && { _xapps_sp="$_cand"; break; }
    done
  fi
  if [ -n "$_xapps_st" ]; then
    if grep -Eq '<boolean[[:space:]]+name="effective_opt_in"[[:space:]]+value="true"[[:space:]]*/>' "$_xapps_st" 2>/dev/null ||
       grep -Eq '<boolean[[:space:]]+value="true"[[:space:]]+name="effective_opt_in"[[:space:]]*/>' "$_xapps_st" 2>/dev/null; then
      return 0
    fi
    if grep -Eq '<boolean[[:space:]]+name="effective_opt_in"[[:space:]]+value="false"[[:space:]]*/>' "$_xapps_st" 2>/dev/null ||
       grep -Eq '<boolean[[:space:]]+value="false"[[:space:]]+name="effective_opt_in"[[:space:]]*/>' "$_xapps_st" 2>/dev/null; then
      return 1
    fi
  fi
  if [ -n "$_xapps_hp" ]; then
    if grep -Eq '<boolean[[:space:]]+name="security"[[:space:]]+value="false"[[:space:]]*/>' "$_xapps_hp" 2>/dev/null ||
       grep -Eq '<boolean[[:space:]]+value="false"[[:space:]]+name="security"[[:space:]]*/>' "$_xapps_hp" 2>/dev/null; then
      return 1
    fi
  fi
  if [ -n "$_xapps_sp" ]; then
    if grep -Eq '<boolean[[:space:]]+[^>]*name="kashi_game_all"[^>]*/>' "$_xapps_sp" 2>/dev/null; then
      if grep -Eq '<boolean[[:space:]]+name="kashi_game_all"[[:space:]]+value="true"[[:space:]]*/>' "$_xapps_sp" 2>/dev/null ||
         grep -Eq '<boolean[[:space:]]+value="true"[[:space:]]+name="kashi_game_all"[[:space:]]*/>' "$_xapps_sp" 2>/dev/null; then
        return 0
      fi
      return 1
    fi
    if grep -Eq '<boolean[[:space:]]+name="gt_super_res"[[:space:]]+value="true"[[:space:]]*/>' "$_xapps_sp" 2>/dev/null ||
       grep -Eq '<boolean[[:space:]]+value="true"[[:space:]]+name="gt_super_res"[[:space:]]*/>' "$_xapps_sp" 2>/dev/null; then
      return 0
    fi
    return 1
  fi
  return 1
}

has_telephony() {
  _xapps_noril=$(getprop ro.radio.noril 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
  _xapps_nomodem=$(getprop ro.vendor.audio.pad.no.modem 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
  _xapps_qspa=$(getprop ro.boot.vendor.qspa.modem 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
  case "$_xapps_noril" in
    true|1|yes) return 1 ;;
  esac
  case "$_xapps_nomodem" in
    true|1|yes) return 1 ;;
  esac
  [ "$_xapps_qspa" = "disabled" ] && return 1
  _xapps_feats=$(_xapps_list_features)
  if printf '%s\n' "$_xapps_feats" | grep -q '^feature:'; then
    printf '%s\n' "$_xapps_feats" | grep -Eq '^feature:android\.hardware\.telephony($|=)'
    return $?
  fi
  ! is_tablet
}

has_nfc() {
  _xapps_feats=$(_xapps_list_features)
  if printf '%s\n' "$_xapps_feats" | grep -q '^feature:'; then
    printf '%s\n' "$_xapps_feats" | grep -Eq '^feature:android\.hardware\.nfc(\.hce)?($|=)'
    return $?
  fi
  ! is_tablet
}

has_aod_hw() {
  _xapps_disp=$(getprop ro.vendor.display.type 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
  [ "$_xapps_disp" = "lcd" ] && return 1
  return 0
}

# Returns 0 only when a real (non-stub) Android Auto package is installed on the device.
has_real_android_auto() {
  _xapps_aa_paths=$(pm path com.google.android.projection.gearhead 2>/dev/null | sed -n 's/^package://p' | tr -d '\r')
  [ -n "$_xapps_aa_paths" ] || return 1
  if printf '%s\n' "$_xapps_aa_paths" | grep -Fq '/data/app/'; then
    _xapps_aa_ver=$(dumpsys -t 5 package com.google.android.projection.gearhead 2>/dev/null | grep -E '^[[:space:]]*versionName=' | head -n 1 | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$_xapps_aa_ver" in
      *stub*) return 1 ;;
    esac
    return 0
  fi
  if printf '%s\n' "$_xapps_aa_paths" | grep -Fq 'AndroidAutoStub'; then
    return 1
  fi
  _xapps_aa_ver=$(dumpsys -t 5 package com.google.android.projection.gearhead 2>/dev/null | grep -E '^[[:space:]]*versionName=' | head -n 1 | tr -d '\r' | tr '[:upper:]' '[:lower:]')
  case "$_xapps_aa_ver" in
    *stub*) return 1 ;;
  esac
  return 0
}

# Returns 0 if the package has Java/DEX code (HAS_CODE flag) or if package flags are unavailable
# (fail-open so phones and recovery installs never drop valid packages). Returns 1 only when
# package flags are readable and HAS_CODE is absent (e.g. pure Flutter AOT / 0-DEX apps).
pkg_has_code() {
  _xapps_pkg="$1"
  [ -n "$_xapps_pkg" ] || return 0
  _xapps_flags=$(dumpsys -t 5 package "$_xapps_pkg" 2>/dev/null | grep -E '^[[:space:]]+(pkgF|f)lags=\[' | head -n 1 | tr -d '\r')
  if [ -z "$_xapps_flags" ]; then
    _xapps_flags=$(pm dump "$_xapps_pkg" 2>/dev/null | grep -E '^[[:space:]]+(pkgF|f)lags=\[' | head -n 1 | tr -d '\r')
  fi
  [ -n "$_xapps_flags" ] || return 0
  printf '%s\n' "$_xapps_flags" | grep -Eq '(^|[[:space:]]|\[)HAS_CODE([[:space:]]|\]|$)'
}

# Filters out packages that must not be added to LSPosed scope on tablets, and records
# the excluded package names in $_xapps_tmp/pruned.txt so upgrades also prune stale rows.
# On phones (!is_tablet), nothing is filtered: every installed XApps scope entry is kept.
filter_scope_packages() {
  _xapps_pkg_file="$1"
  _xapps_apk="$2"
  _xapps_tmp="$3"
  rm -f "$_xapps_tmp/pruned.txt" 2>/dev/null || true
  is_tablet || return 0
  _xapps_bb=$(find_busybox)
  _xapps_tr=$(resolve_tool tr "$_xapps_bb" 2>/dev/null || echo tr)
  $_xapps_tr -d '\r' < "$_xapps_pkg_file" > "$_xapps_tmp/packages.clean" 2>/dev/null || return 0
  _xapps_excl=""
  _xapps_add_excl() {
    case " $_xapps_excl " in
      *" $1 "*) ;;
      *) _xapps_excl="${_xapps_excl}${_xapps_excl:+ }$1" ;;
    esac
  }
  if ! has_telephony; then
    _xapps_add_excl "com.android.phone"
  fi
  if ! has_aod_hw && ! is_xaod_explicitly_enabled && ! is_quick_entries_enabled; then
    _xapps_add_excl "com.miui.aod"
  fi
  _xapps_candidates=""
  if [ -n "$_xapps_apk" ] && [ -f "$_xapps_apk" ]; then
    if [ -n "$_xapps_bb" ] && "$_xapps_bb" unzip -p "$_xapps_apk" META-INF/xposed/scope.list > "$_xapps_tmp/scope.list" 2>/dev/null && [ -s "$_xapps_tmp/scope.list" ]; then
      _xapps_candidates=$($_xapps_tr -d '\r' < "$_xapps_tmp/scope.list")
    elif command -v unzip > /dev/null 2>&1 && unzip -p "$_xapps_apk" META-INF/xposed/scope.list > "$_xapps_tmp/scope.list" 2>/dev/null && [ -s "$_xapps_tmp/scope.list" ]; then
      _xapps_candidates=$($_xapps_tr -d '\r' < "$_xapps_tmp/scope.list")
    fi
  fi
  _xapps_seen=" "
  case $- in *f*) _xapps_had_noglob=1 ;; *) _xapps_had_noglob=0; set -f ;; esac
  for _xapps_p in $_xapps_candidates com.miui.home com.miui.gallery; do
    case "$_xapps_p" in
      ""|system|*[!A-Za-z0-9._]*) continue ;;
    esac
    case "$_xapps_seen" in
      *" $_xapps_p "*) continue ;;
    esac
    _xapps_seen="$_xapps_seen$_xapps_p "
    case " $_xapps_excl " in
      *" $_xapps_p "*) continue ;;
    esac
    grep -Fqx "package:$_xapps_p" "$_xapps_tmp/packages.clean" 2>/dev/null || continue
    if ! pkg_has_code "$_xapps_p"; then
      _xapps_add_excl "$_xapps_p"
    fi
  done
  [ "$_xapps_had_noglob" = 0 ] && set +f
  if [ -z "$_xapps_excl" ]; then
    rm -f "$_xapps_tmp/packages.clean"
    return 0
  fi
  printf '%s\n' $_xapps_excl > "$_xapps_tmp/pruned.txt" 2>/dev/null || true
  {
    while IFS= read -r _xapps_line || [ -n "$_xapps_line" ]; do
      _xapps_name=${_xapps_line#package:}
      case " $_xapps_excl " in
        *" $_xapps_name "*) continue ;;
      esac
      printf '%s\n' "$_xapps_line"
    done < "$_xapps_tmp/packages.clean"
  } > "$_xapps_tmp/packages.filtered"
  rm -f "$_xapps_tmp/packages.clean"
  if grep -q '^package:' "$_xapps_tmp/packages.filtered" 2>/dev/null; then
    mv -f "$_xapps_tmp/packages.filtered" "$_xapps_pkg_file"
  else
    rm -f "$_xapps_tmp/packages.filtered"
  fi
}

# Fallback SQLite pruning when sqlite3 is installed (ONLY on tablets, NEVER on phones).
prune_tablet_scope_sqlite() {
  _xapps_db="$1"
  _xapps_prune_file="$2"
  is_tablet || return 0
  [ -f "$_xapps_db" ] && [ -s "$_xapps_prune_file" ] || return 0
  _xapps_sql_bin=""
  for _xapps_sq in sqlite3 /system/bin/sqlite3 /system/xbin/sqlite3 /data/adb/ksu/bin/sqlite3 /data/adb/ap/bin/sqlite3; do
    if command -v "$_xapps_sq" > /dev/null 2>&1; then
      _xapps_sql_bin="$_xapps_sq"
      break
    elif [ -x "$_xapps_sq" ]; then
      _xapps_sql_bin="$_xapps_sq"
      break
    fi
  done
  [ -n "$_xapps_sql_bin" ] || return 0
  _xapps_in=""
  while IFS= read -r _xapps_pkg || [ -n "$_xapps_pkg" ]; do
    case "$_xapps_pkg" in
      ""|system|*[!A-Za-z0-9._]*) continue ;;
    esac
    _xapps_in="${_xapps_in}${_xapps_in:+, }'$_xapps_pkg'"
  done < "$_xapps_prune_file"
  [ -n "$_xapps_in" ] || return 0
  _xapps_has_mid=0
  "$_xapps_sql_bin" "$_xapps_db" "PRAGMA busy_timeout=5000; PRAGMA table_info(modules);" 2>/dev/null | grep -Fq '|mid|' && _xapps_has_mid=1
  if [ "$_xapps_has_mid" = "1" ]; then
    "$_xapps_sql_bin" "$_xapps_db" "PRAGMA busy_timeout=5000; DELETE FROM scope WHERE mid = (SELECT mid FROM modules WHERE module_pkg_name='$XAPPS_PKG') AND user_id = 0 AND app_pkg_name IN ($_xapps_in);" > /dev/null 2>&1 || true
  else
    "$_xapps_sql_bin" "$_xapps_db" "PRAGMA busy_timeout=5000; DELETE FROM scope WHERE module_pkg_name='$XAPPS_PKG' AND user_id = 0 AND app_pkg_name IN ($_xapps_in);" > /dev/null 2>&1 || true
  fi
}

find_busybox() {
  for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
    [ -x "$bb" ] && { printf '%s\n' "$bb"; return 0; }
  done
  command -v busybox 2>/dev/null || true
}

resolve_tool() {
  tool="$1"
  bb="$2"
  if command -v "$tool" > /dev/null 2>&1; then
    printf '%s\n' "$tool"
  elif [ -n "$bb" ]; then
    printf '%s %s\n' "$bb" "$tool"
  else
    return 1
  fi
}

pick_hex_mode() {
  bb="$1"
  if command -v od > /dev/null 2>&1 && printf 'A' | od -v -An -tx1 > /dev/null 2>&1; then
    printf 'od\n'
  elif [ -n "$bb" ] && printf 'A' | "$bb" od -v -An -tx1 > /dev/null 2>&1; then
    printf 'bb-od\n'
  elif command -v hexdump > /dev/null 2>&1 && printf 'A' | hexdump -v -e '1/1 "%02x "' > /dev/null 2>&1; then
    printf 'hexdump\n'
  elif [ -n "$bb" ] && printf 'A' | "$bb" hexdump -v -e '1/1 "%02x "' > /dev/null 2>&1; then
    printf 'bb-hexdump\n'
  else
    return 1
  fi
}

dump_hex() {
  mode="$1"
  bb="$2"
  case "$mode" in
    od) od -v -An -tx1 2>/dev/null ;;
    bb-od) "$bb" od -v -An -tx1 2>/dev/null ;;
    hexdump) hexdump -v -e '1/1 "%02x "' 2>/dev/null ;;
    bb-hexdump) "$bb" hexdump -v -e '1/1 "%02x "' 2>/dev/null ;;
    *) return 1 ;;
  esac
}

find_awk() {
  bb=$(find_busybox)
  if [ -n "$bb" ] && "$bb" awk 'BEGIN { exit 0 }' > /dev/null 2>&1; then
    printf '%s awk\n' "$bb"
  elif command -v awk > /dev/null 2>&1; then
    printf 'awk\n'
  else
    return 1
  fi
}

is_uint() {
  case "$1" in
    ""|*[!0-9]*) return 1 ;;
    *) return 0 ;;
  esac
}

is_sha256_hex() {
  case "$1" in
    *[!0-9a-f]*) return 1 ;;
    *) [ "${#1}" -eq 64 ] ;;
  esac
}

# Extracts the active APK Signature Scheme v2/v3 signing certificate SHA-256 digest(s)
# directly from the APK Signing Block without executing any code from the APK.
# Writes any failure reason to stderr so callers capturing stdout can report it.
extract_apk_certs() {
  apk_file="$1"
  bb=$(find_busybox)
  awk_bin=$(find_awk) || { printf '%s\n' "awk-missing" >&2; return 1; }
  stat_bin=$(resolve_tool stat "$bb") || { printf '%s\n' "stat-missing" >&2; return 1; }
  tail_bin=$(resolve_tool tail "$bb") || { printf '%s\n' "tail-missing" >&2; return 1; }
  head_bin=$(resolve_tool head "$bb") || { printf '%s\n' "head-missing" >&2; return 1; }
  sha_bin=$(resolve_tool sha256sum "$bb") || { printf '%s\n' "sha256sum-missing" >&2; return 1; }
  tr_bin=$(resolve_tool tr "$bb") || { printf '%s\n' "tr-missing" >&2; return 1; }
  hex_mode=$(pick_hex_mode "$bb") || { printf '%s\n' "od-missing" >&2; return 1; }
  sz=$($stat_bin -c %s "$apk_file" 2>/dev/null | $tr_bin -d '\r\n')
  is_uint "$sz" && [ "$sz" -ge 64 ] || { printf '%s\n' "stat-failed" >&2; return 1; }
  tail_len=$sz
  [ "$tail_len" -gt 65557 ] && tail_len=65557
  cd_off=$($tail_bin -c "$tail_len" "$apk_file" 2>/dev/null | dump_hex "$hex_mode" "$bb" | $awk_bin -v sz="$sz" '
    BEGIN { for (i = 0; i < 256; i++) H[sprintf("%02x", i)] = i; n = 0 }
    { for (i = 1; i <= NF; i++) b[n++] = tolower($i) }
    END {
      if (n < 22) exit 1
      for (i = n - 22; i >= 0; i--) {
        if (b[i]=="50" && b[i+1]=="4b" && b[i+2]=="05" && b[i+3]=="06") {
          clen = H[b[i+20]] + H[b[i+21]] * 256
          if (i + 22 + clen == n) {
            cd = H[b[i+16]] + H[b[i+17]]*256 + H[b[i+18]]*65536 + H[b[i+19]]*16777216
            if (cd != 4294967295 && cd >= 32 && cd < sz) { printf "%.0f\n", cd; exit 0 }
          }
        }
      }
      exit 1
    }
  ') || { printf '%s\n' "eocd-not-found" >&2; return 1; }
  is_uint "$cd_off" && [ "$cd_off" -ge 32 ] || { printf '%s\n' "eocd-invalid" >&2; return 1; }
  blk_size=$($tail_bin -c "+$((cd_off - 24 + 1))" "$apk_file" 2>/dev/null | $head_bin -c 24 | dump_hex "$hex_mode" "$bb" | $awk_bin -v cd="$cd_off" '
    BEGIN { for (i = 0; i < 256; i++) H[sprintf("%02x", i)] = i; n = 0 }
    { for (i = 1; i <= NF; i++) b[n++] = tolower($i) }
    END {
      if (n != 24) exit 1
      m = ""
      for (i = 8; i < 24; i++) m = m b[i]
      if (m != "41504b2053696720426c6f636b203432") exit 1
      if (b[4]!="00" || b[5]!="00" || b[6]!="00" || b[7]!="00") exit 1
      bsz = H[b[0]] + H[b[1]]*256 + H[b[2]]*65536 + H[b[3]]*16777216
      if (bsz < 24 || bsz > cd - 8) exit 1
      printf "%.0f\n", bsz
    }
  ') || { printf '%s\n' "sigblock-not-found" >&2; return 1; }
  is_uint "$blk_size" && [ "$blk_size" -ge 24 ] || { printf '%s\n' "sigblock-invalid" >&2; return 1; }
  blk_start=$((cd_off - 8 - blk_size))
  blk_head_len=$((blk_size - 16))
  [ "$blk_start" -ge 0 ] && [ "$blk_head_len" -ge 8 ] || { printf '%s\n' "sigblock-bounds" >&2; return 1; }
  ranges=$($tail_bin -c "+$((blk_start + 1))" "$apk_file" 2>/dev/null | $head_bin -c "$blk_head_len" | dump_hex "$hex_mode" "$bb" | $awk_bin -v bsz="$blk_size" -v bstart="$blk_start" '
    BEGIN { for (i = 0; i < 256; i++) H[sprintf("%02x", i)] = i; n = 0 }
    function u32(o) { return H[b[o]] + H[b[o+1]]*256 + H[b[o+2]]*65536 + H[b[o+3]]*16777216 }
    function isz4(o) { return b[o]=="00" && b[o+1]=="00" && b[o+2]=="00" && b[o+3]=="00" }
    function parse_scheme(vpos, vend,   slen, sp, s_len, sd_len, sd, dig_len, cpos, certs_len, cp, cend, clen, out) {
      if (vpos + 4 > vend) return ""
      slen = u32(vpos)
      if (vpos + 4 + slen != vend || slen < 12) return ""
      sp = vpos + 4; out = ""
      while (sp < vend) {
        if (sp + 8 > vend) return ""
        s_len = u32(sp)
        if (s_len < 12 || sp + 4 + s_len > vend) return ""
        sd_len = u32(sp + 4)
        sd = sp + 8
        if (sd_len < 12 || sd + sd_len > sp + 4 + s_len) return ""
        dig_len = u32(sd)
        cpos = sd + 4 + dig_len
        if (cpos + 4 > sd + sd_len) return ""
        certs_len = u32(cpos)
        if (certs_len <= 4 || cpos + 4 + certs_len > sd + sd_len) return ""
        cp = cpos + 4; cend = cpos + 4 + certs_len
        while (cp < cend) {
          if (cp + 4 > cend) return ""
          clen = u32(cp)
          if (clen <= 0 || cp + 4 + clen > cend) return ""
          out = out sprintf("%.0f %.0f\n", bstart + cp + 4, clen)
          cp += 4 + clen
        }
        sp += 4 + s_len
      }
      return out
    }
    { for (i = 1; i <= NF; i++) b[n++] = tolower($i) }
    END {
      if (n != bsz - 16 || !isz4(4) || u32(0) != bsz) exit 1
      pos = 8; v2 = ""; v3 = ""; v31 = ""
      while (pos + 12 <= n) {
        if (!isz4(pos + 4)) exit 1
        plen = u32(pos)
        if (plen < 4 || pos + 8 + plen > n) exit 1
        pid = b[pos+8] b[pos+9] b[pos+10] b[pos+11]
        if (pid == "1a870971") {
          r = parse_scheme(pos + 12, pos + 8 + plen)
          if (r == "") exit 1
          v2 = v2 r
        } else if (pid == "c06853f0") {
          r = parse_scheme(pos + 12, pos + 8 + plen)
          if (r == "") exit 1
          v3 = v3 r
        } else if (pid == "61ad931b") {
          r = parse_scheme(pos + 12, pos + 8 + plen)
          if (r == "") exit 1
          v31 = v31 r
        }
        pos += 8 + plen
      }
      if (pos != n) exit 1
      res = (v31 != "") ? v31 : ((v3 != "") ? v3 : v2)
      if (res == "") exit 1
      printf "%s", res
    }
  ') || { printf '%s\n' "scheme-parse-failed" >&2; return 1; }
  [ -n "$ranges" ] || { printf '%s\n' "no-cert-ranges" >&2; return 1; }
  certs=""
  had_ifs=${IFS+1}
  old_ifs=$IFS
  case $- in *f*) had_noglob=1 ;; *) had_noglob=0; set -f ;; esac
  IFS='
'
  for line in $ranges; do
    IFS=' '
    set -- $line
    coff=$1; clen=$2
    if [ -n "$had_ifs" ]; then IFS=$old_ifs; else unset IFS; fi
    if ! is_uint "$coff" || ! is_uint "$clen" || [ "$clen" -le 0 ]; then
      [ "$had_noglob" = 0 ] && set +f
      printf '%s\n' "bad-cert-range" >&2
      return 1
    fi
    csha=$($tail_bin -c "+$((coff + 1))" "$apk_file" 2>/dev/null | $head_bin -c "$clen" | $sha_bin 2>/dev/null)
    csha=$(printf '%s' "${csha%% *}" | $tr_bin '[:upper:]' '[:lower:]')
    if ! is_sha256_hex "$csha" || [ "$csha" = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" ]; then
      [ "$had_noglob" = 0 ] && set +f
      printf '%s\n' "sha256-failed" >&2
      return 1
    fi
    certs="${certs}${certs:+
}$csha"
  done
  if [ -n "$had_ifs" ]; then IFS=$old_ifs; else unset IFS; fi
  [ "$had_noglob" = 0 ] && set +f
  [ -n "$certs" ] || { printf '%s\n' "empty-certs" >&2; return 1; }
  printf '%s\n' "$certs"
}

all_certs_match() {
  actual_list="$1"
  expected_cert="$2"
  is_sha256_hex "$expected_cert" || return 1
  found=0
  had_ifs=${IFS+1}
  old_ifs=$IFS
  case $- in *f*) had_noglob=1 ;; *) had_noglob=0; set -f ;; esac
  IFS='
'
  for c in $actual_list; do
    [ -n "$c" ] || continue
    found=1
    if [ "$c" != "$expected_cert" ]; then
      if [ -n "$had_ifs" ]; then IFS=$old_ifs; else unset IFS; fi
      [ "$had_noglob" = 0 ] && set +f
      return 1
    fi
  done
  if [ -n "$had_ifs" ]; then IFS=$old_ifs; else unset IFS; fi
  [ "$had_noglob" = 0 ] && set +f
  [ "$found" = "1" ]
}

# Copies an old app's own settings file under the name XApps uses, unless XApps has one already.
copy_prefs() {
  src_root=/data/data/$1
  src_dir=$src_root/shared_prefs
  src=$src_dir/$2.xml
  dst_root=/data/data/$XAPPS_PKG
  dir=$dst_root/shared_prefs
  dst=$dir/$3.xml
  tmp_dst=$dst.$$.tmp
  cp_bb=$(find_busybox)
  cp_stat=$(resolve_tool stat "$cp_bb" 2>/dev/null || echo stat)
  am force-stop "$XAPPS_PKG" 2>/dev/null
  for p in "$src_root" "$src_dir" "$src" "$dst_root" "$dir" "$dst" "$tmp_dst"; do
    [ ! -L "$p" ] || return 1
  done
  [ -f "$src" ] && [ ! -e "$dst" ] || return 0
  src_root_uid=$($cp_stat -c %u "$src_root" 2>/dev/null) || return 1
  src_uid=$($cp_stat -c %u "$src" 2>/dev/null) || return 1
  is_uint "$src_root_uid" && [ "$src_uid" = "$src_root_uid" ] || return 1
  uid=$($cp_stat -c %u "$dst_root" 2>/dev/null) || return 1
  is_uint "$uid" || return 1
  # The app's own label, with its per-app categories (restorecon leaves those out).
  ctx=$(/system/bin/ls -dZ "$dst_root" 2>/dev/null || ls -dZ "$dst_root" 2>/dev/null) || ctx=""
  ctx=${ctx%% *}
  case "$ctx" in
    u:object_r:*) ;;
    *) ctx="" ;;
  esac
  mkdir -p "$dir" && [ ! -L "$dir" ] && chown -h "$uid:$uid" "$dir" && chmod 771 "$dir" || return 1
  if [ -n "$ctx" ]; then
    chcon -h "$ctx" "$dir" || return 1
  fi
  if ! { cp -f "$src" "$tmp_dst" && [ ! -L "$tmp_dst" ] && chown -h "$uid:$uid" "$tmp_dst" && chmod 660 "$tmp_dst" &&
         { [ -z "$ctx" ] || chcon -h "$ctx" "$tmp_dst"; } &&
         mv -f "$tmp_dst" "$dst"; }; then
    rm -f "$tmp_dst"
    return 1
  fi
  echo "settings: copied $1 $2"
}

# Old XGoogle / XSecurity / XNotify / XReply / XAod apps: their settings come over first. Prints
# the apps whose settings could not be copied: they stay installed (uninstalling would lose the
# settings for good) and are switched off in LSPosed instead, so they never hook next to XApps.
copy_old_settings() {
  for pkg in $OLD_APPS; do
    pm path "$pkg" > /dev/null 2>&1 || continue
    am force-stop "$pkg" 2>/dev/null
    copied=true
    case "$pkg" in
      *.xgoogle) copy_prefs "$pkg" xgoogle_ui xgoogle_ui > /dev/null || copied=false ;;
      *.xsecurity)
        copy_prefs "$pkg" switches xsecurity_switches > /dev/null || copied=false
        copy_prefs "$pkg" ui xsecurity_ui > /dev/null || copied=false ;;
    esac
    [ "$copied" = true ] || echo "$pkg"
  done
}

# Uninstalls the old apps, except those given as arguments.
# $1: "off" when the kept apps were switched off in LSPosed, "kept" otherwise; then the kept apps.
retire_old_apps() {
  mode=$1; shift
  for pkg in $OLD_APPS; do
    pm path "$pkg" > /dev/null 2>&1 || continue
    case " $* " in
      *" $pkg "*)
        if [ "$mode" = off ]; then
          echo "old app: $pkg kept and switched off in LSPosed, its settings could not be copied. Uninstall it by hand"
        else
          echo "old app: $pkg kept, its settings could not be copied. Switch it off in LSPosed and uninstall it by hand"
        fi
        continue ;;
    esac
    if pm uninstall "$pkg" > /dev/null 2>&1; then echo "old app: $pkg uninstalled"; else echo "old app: $pkg could not be uninstalled, remove it by hand"; fi
  done
}

xapps_setup() {
  apk_src="$1"
  old_umask=$(umask 2>/dev/null || echo 022)
  umask 077
  tmp="/data/adb/.xapps-setup.$$"
  rm -rf "$tmp"
  if ! mkdir -p "$tmp" || ! chmod 0700 "$tmp"; then
    echo "app: could not create temp dir"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  bb_setup=$(find_busybox)
  stat_setup=$(resolve_tool stat "$bb_setup" 2>/dev/null || echo stat)
  tr_setup=$(resolve_tool tr "$bb_setup" 2>/dev/null || echo tr)
  tail_setup=$(resolve_tool tail "$bb_setup" 2>/dev/null || echo tail)
  head_setup=$(resolve_tool head "$bb_setup" 2>/dev/null || echo head)
  installed_fresh=0
  if [ -f "$apk_src" ]; then
    size=$($stat_setup -c %s "$apk_src" 2>/dev/null | $tr_setup -d '\r\n')
    out=""
    # Stream through cat so system_server receives a pipefs FD instead of an adb_data_file FD.
    if ! is_uint "$size" || [ "$size" -le 0 ] || ! out=$(cat "$apk_src" 2>/dev/null | pm install -r -S "$size" 2>&1); then
      echo "app: install failed: ${out:-unreadable apk}"
      case "$out" in *SIGNATURES*|*UPDATE_INCOMPATIBLE*) echo "app: uninstall the XApps app first, then flash again" ;; esac
      rm -rf "$tmp"; umask "$old_umask"; return 1
    fi
    installed_fresh=1
    echo "app: installed"
  fi
  apk_paths=$(pm path "$XAPPS_PKG" 2>/dev/null | sed -n 's/^package://p' | $tr_setup -d '\r')
  apk=$(printf '%s\n' "$apk_paths" | grep -F '/base.apk' | $head_setup -n 1)
  [ -n "$apk" ] || apk=$(printf '%s\n' "$apk_paths" | $head_setup -n 1)
  if [ -z "$apk" ]; then
    echo "app: not installed"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  # Validate APK path, ownership, permissions, and integrity before running ScopeWriter as root.
  case "$apk" in
    /data/app/*) ;;
    *)
      echo "app: refusing untrusted apk path ($apk)"
      rm -rf "$tmp"; umask "$old_umask"; return 1
      ;;
  esac
  case "$apk" in
    */../*|*/..)
      echo "app: refusing untrusted apk path ($apk)"
      rm -rf "$tmp"; umask "$old_umask"; return 1
      ;;
  esac
  apk_uid=$($stat_setup -c %u "$apk" 2>/dev/null)
  apk_mode=$($stat_setup -c %a "$apk" 2>/dev/null)
  if [ -L "$apk" ] || [ ! -f "$apk" ] || [ "$apk_uid" != "1000" ]; then
    echo "app: refusing untrusted apk ownership or file type (uid=${apk_uid:-?}, path=$apk)"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  case "$apk_mode" in
    ""|*[!0-7]*|*[2367])
      echo "app: refusing world-writable apk (mode=${apk_mode:-?})"
      rm -rf "$tmp"; umask "$old_umask"; return 1
      ;;
  esac
  apk_certs=$(extract_apk_certs "$apk" 2>"$tmp/cert.err") || apk_certs=""
  if [ -z "$apk_certs" ]; then
    cert_err=$(cat "$tmp/cert.err" 2>/dev/null | $tr_setup -d '\r\n')
    echo "app: refusing untrusted or unreadable apk signature (${cert_err:-unknown})"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  primary_cert=$(printf '%s\n' "$apk_certs" | $head_setup -n 1)
  if [ "$installed_fresh" = "1" ]; then
    if ! all_certs_match "$apk_certs" "$primary_cert"; then
      echo "app: refusing multi-signer apk"
      rm -rf "$tmp"; umask "$old_umask"; return 1
    fi
    if [ ! -L "$APK_CERT_FILE" ]; then
      printf '%s\n' "$primary_cert" > "$tmp/apk.cert" && chmod 600 "$tmp/apk.cert" && mv -f "$tmp/apk.cert" "$APK_CERT_FILE"
    fi
    [ -f "$LEGACY_APK_HASH_FILE" ] && [ ! -L "$LEGACY_APK_HASH_FILE" ] && rm -f "$LEGACY_APK_HASH_FILE" 2>/dev/null
  elif [ -L "$APK_CERT_FILE" ]; then
    echo "app: refusing symlinked cert pin"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  elif [ -f "$APK_CERT_FILE" ]; then
    expected_cert=$($tr_setup -d '[:space:]' < "$APK_CERT_FILE" 2>/dev/null | $tr_setup '[:upper:]' '[:lower:]')
    if ! all_certs_match "$apk_certs" "$expected_cert"; then
      echo "app: apk signing certificate mismatch, flash full zip or update LSPosed manually"
      rm -rf "$tmp"; umask "$old_umask"; return 1
    fi
  else
    pinned_ok=0
    case "$apk_src" in
      */*) mod_cert_file="${apk_src%/*}/xapps-cert.sha256" ;;
      *) mod_cert_file="" ;;
    esac
    if [ -n "$mod_cert_file" ] && [ -f "$mod_cert_file" ] && [ ! -L "$mod_cert_file" ]; then
      mod_cert=$($tr_setup -d '[:space:]' < "$mod_cert_file" 2>/dev/null | $tr_setup '[:upper:]' '[:lower:]')
      all_certs_match "$apk_certs" "$mod_cert" && pinned_ok=1
    fi
    if [ "$pinned_ok" = "0" ] && all_certs_match "$apk_certs" "$PINNED_CERT_SHA256"; then
      pinned_ok=1
    fi
    if [ "$pinned_ok" = "0" ]; then
      echo "app: untrusted apk signing certificate, flash full XApps zip"
      rm -rf "$tmp"; umask "$old_umask"; return 1
    fi
    printf '%s\n' "$primary_cert" > "$tmp/apk.cert" && chmod 600 "$tmp/apk.cert" && mv -f "$tmp/apk.cert" "$APK_CERT_FILE"
    [ -f "$LEGACY_APK_HASH_FILE" ] && [ ! -L "$LEGACY_APK_HASH_FILE" ] && rm -f "$LEGACY_APK_HASH_FILE" 2>/dev/null
  fi
  if [ ! -f "$LSPD_DB" ]; then
    echo "lsposed: not found, install LSPosed and enable XApps there"
    rm -rf "$tmp"; umask "$old_umask"; retire_old_apps kept $(copy_old_settings); return 0
  fi
  # Pipe through cat so system_server receives a pipefs FD instead of an adb_data_file FD (SELinux/Binder denies direct redirects under /data/adb).
  pm list packages 2>/dev/null | cat > "$tmp/packages.txt"
  if ! grep -q '^package:' "$tmp/packages.txt" 2>/dev/null; then
    cmd package list packages 2>/dev/null | cat > "$tmp/packages.txt"
  fi
  if ! grep -q '^package:' "$tmp/packages.txt" 2>/dev/null; then
    echo "lsposed: package manager unavailable, enable XApps and tick its scope in LSPosed"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  filter_scope_packages "$tmp/packages.txt" "$apk" "$tmp"
  pruned=""
  if is_tablet && [ -s "$tmp/pruned.txt" ]; then
    pruned=$($tr_setup '\r\n' '  ' < "$tmp/pruned.txt")
  fi
  kept=$(copy_old_settings)
  # Let LSPosed finish its async PACKAGE_REPLACED write after a fresh install before updating the WAL DB.
  [ "$installed_fresh" = "1" ] && sleep 1
  # Before the old apps go: uninstalling one drops its LSPosed settings.
  if [ -n "$pruned" ]; then
    res=$(app_process -Djava.class.path="$apk" /system/bin io.github.leekin2.xapps.ScopeWriter "$LSPD_DB" "$apk" 0 "$tmp/packages.txt" $OLD_APPS --disable $kept --prune $pruned 2>"$tmp/scope.err" | $tail_setup -n 1 | $tr_setup -d '\r')
  else
    res=$(app_process -Djava.class.path="$apk" /system/bin io.github.leekin2.xapps.ScopeWriter "$LSPD_DB" "$apk" 0 "$tmp/packages.txt" $OLD_APPS --disable $kept 2>"$tmp/scope.err" | $tail_setup -n 1 | $tr_setup -d '\r')
  fi
  err=$($tail_setup -n 3 "$tmp/scope.err" 2>/dev/null | $tr_setup '\r\n' '  ')
  case "$res" in
    ok*)
      if is_tablet && [ -s "$tmp/pruned.txt" ]; then
        prune_tablet_scope_sqlite "$LSPD_DB" "$tmp/pruned.txt"
      fi
      if [ ! -L "$SCOPE_VC_FILE" ]; then
        app_vc=$(dumpsys -t 5 package "$XAPPS_PKG" 2>/dev/null | sed -n 's/^[[:space:]]*versionCode=\([0-9][0-9]*\).*/\1/p' | $head_setup -n 1 | $tr_setup -d '\r')
        if is_uint "$app_vc"; then
          printf '%s\n' "$app_vc" > "$tmp/scope.vc" && chmod 600 "$tmp/scope.vc" && mv -f "$tmp/scope.vc" "$SCOPE_VC_FILE"
        fi
      fi
      ;;
  esac
  rm -rf "$tmp"
  umask "$old_umask"
  case "$res" in
    ok*)
      set -- $res
      echo "lsposed: enabled, scope ticked ($2 new), old settings copied ($3)"
      retire_old_apps off $kept
      ;;
    *)
      echo "lsposed: could not write (${res:-no answer}${err:+; $err}), enable XApps and tick its scope in LSPosed"
      for pkg in $OLD_APPS; do
        pm path "$pkg" > /dev/null 2>&1 && echo "old app: $pkg kept, its LSPosed settings were not copied. Uninstall it by hand"
      done
      ;;
  esac
  return 0
}
