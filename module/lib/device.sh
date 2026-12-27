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

# Use the same platform exclusions during install, pre-mount and runtime sync.
detect_soc() {
    [ -z "$IS_XRING" ] || [ -z "$IS_MTK" ] || return 0
    IS_XRING=0
    IS_MTK=0
    for prop in ro.mi.os.soc.vendor ro.soc.manufacturer ro.board.platform ro.hardware \
                ro.hardware.chipname ro.soc.model ro.product.board ro.mediatek.platform; do
        pval=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
        case "$pval" in
            *xring*|*o[0-9]_asic*|*o[0-9][0-9]_asic*) IS_XRING=1 ;;
            mt[0-9]*|mtk*|*mediatek*|*dimensity*) IS_MTK=1 ;;
        esac
        case "$prop" in
            ro.soc.manufacturer) soc_mfg=$pval ;;
            ro.soc.model) soc_model=$pval ;;
        esac
    done
    case "$soc_mfg:$soc_model" in *xiaomi*:o[0-9]*) IS_XRING=1 ;; esac
    for prop in ro.product.device ro.product.vendor.device ro.product.odm.device ro.product.system.device; do
        case "$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')" in
            dijun|jinghu|violin|yingtian|lhasa) IS_XRING=1; break ;;
        esac
    done
}

has_qualcomm_gpp_service() {
    detect_soc
    [ "$IS_XRING" = 0 ] && [ "$IS_MTK" = 0 ] || return 1
    [ -x "${XAPPS_GPP_BIN_SYSEXT:-/system_ext/bin/gppservice}" ] ||
        [ -x "${XAPPS_GPP_BIN_VENDOR:-/vendor/bin/gppservice}" ] ||
        [ "$(getprop ro.vendor.display.gppservice.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')" = true ]
}

has_stock_android_auto() {
    for aa_apk in /product/priv-app/AndroidAutoStubPrebuilt/*.apk \
                  /system/product/priv-app/AndroidAutoStubPrebuilt/*.apk \
                  /system_ext/priv-app/AndroidAutoStubPrebuilt/*.apk \
                  /system/system_ext/priv-app/AndroidAutoStubPrebuilt/*.apk \
                  /mi_ext/product/priv-app/AndroidAutoStubPrebuilt/*.apk \
                  /system/priv-app/AndroidAutoStubPrebuilt/*.apk; do
        [ -f "$aa_apk" ] && return 0
    done
    dumpsys -t 5 package com.google.android.projection.gearhead 2>/dev/null | grep -Fq AndroidAutoStubPrebuilt
}

has_riscv_enrollment() {
    for r_apk in /product/priv-app/HotwordEnrollment*RISCV_WIDEBAND*/*.apk \
                 /system/product/priv-app/HotwordEnrollment*RISCV_WIDEBAND*/*.apk \
                 /system_ext/priv-app/HotwordEnrollment*RISCV_WIDEBAND*/*.apk; do
        [ -f "$r_apk" ] && return 0
    done
    if pm path com.android.hotwordenrollment.xgoogle 2>/dev/null | grep -Fq 'RISCV_WIDEBAND' ||
       pm path com.android.hotwordenrollment.okgoogle 2>/dev/null | grep -Fq 'RISCV_WIDEBAND'; then
        return 0
    fi
    return 1
}
has_stock_hotword_v37() {
    h_pkg="$1"
    for h_apk in /product/priv-app/HotwordEnrollment*HEXAGON*/*.apk \
                 /system/product/priv-app/HotwordEnrollment*HEXAGON*/*.apk \
                 /system_ext/priv-app/HotwordEnrollment*HEXAGON*/*.apk; do
        [ -f "$h_apk" ] && return 0
    done
    if [ -n "$h_pkg" ]; then
        h_vc=$(dumpsys -t 5 package "$h_pkg" 2>/dev/null | sed -n 's/^[[:space:]]*versionCode=\([0-9][0-9]*\).*/\1/p' | sort -rn | head -n 1 | tr -d '\r')
        case "$h_vc" in
            ""|*[!0-9]*) h_vc=0 ;;
        esac
        [ "$h_vc" -ge 37 ] && return 0
    fi
    return 1
}

# The firmware partition can appear after post-fs-data. Cache "none" only
# after boot and only when we actually read firmware.
detect_hotword_ops() {
    adsp_hotword=""
    detect_soc
    [ "$IS_MTK" = 0 ] && [ "$IS_XRING" = 0 ] || return 0
    _fp=$(getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
    _cache="${XAPPS_ADB_DIR:-/data/adb}/xapps_adsp_ops.cache"
    if [ -n "$_fp" ] && [ -r "$_cache" ]; then
        case "$(cat "$_cache" 2>/dev/null)" in
            "$_fp|1") adsp_hotword=1 ;;
            "$_fp|0") adsp_hotword=0 ;;
            "$_fp|none|boot") adsp_hotword=none ;;
        esac
    fi
    if [ -z "$adsp_hotword" ]; then
        _scanned=0
        for f in /vendor/firmware_mnt/image/adsp.b* /vendor/firmware_mnt/image/adsp.mbn \
                 /firmware/image/adsp.b* /firmware/image/adsp.mbn \
                 /vendor/firmware/adsp.b* /vendor/firmware/adsp.mbn \
                 /odm/firmware/adsp* \
                 /vendor/dsp/adsp/*.so /vendor/lib/rfsa/adsp/*.so /odm/lib/rfsa/adsp/*.so; do
            [ -f "$f" ] && [ -r "$f" ] || continue
            _scanned=1
            if grep_bin_q SignalFramer "$f"; then
                adsp_hotword=1
                break
            fi
            if [ -z "$adsp_hotword" ] && grep_bin_q BasicClassifier "$f"; then
                adsp_hotword=0
            fi
        done
        _value=$adsp_hotword
        if [ -z "$_value" ] && [ "$1" = boot ] && [ "$_scanned" = 1 ]; then
            adsp_hotword=none
            _value="none|boot"
        fi
        if [ -n "$_fp" ] && [ -n "$_value" ]; then
            write_state "$_cache" "$_fp|$_value" || true
        fi
    fi
    if [ -n "$adsp_hotword" ]; then
        set_prop -n ro.xapps.hotword_signal_ops "$adsp_hotword" >/dev/null 2>&1 || true
    fi
}
