# Shared by customize.sh and service.sh: install the bundled XApps app (when this zip carries it)
# and enable it in LSPosed with its whole scope. Prints one line per step.
XAPPS_PKG=io.github.leekin2.xapps
LSPD_DB=/data/adb/lspd/config/modules_config.db
APK_CERT_FILE=/data/adb/xapps_apk.cert
LEGACY_APK_HASH_FILE=/data/adb/xapps_apk.sha256
# Current XApps signing certificate SHA-256 fingerprint (used when no prior cert is pinned on /data/adb).
PINNED_CERT_SHA256=a5d715476898370bac43e4ea4d9954eadeaf5d512410b8e73be1fd03a9db797b
# The separate modules XApps replaces; XReply was merged into XNotify 4.0.
OLD_APPS="io.github.leekin2.xgoogle io.github.leekin2.xsecurity io.github.leekin2.xnotify io.github.leekin2.xreply io.github.leekin2.xaod"

find_awk() {
  for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
    [ -x "$bb" ] && { printf '%s awk\n' "$bb"; return 0; }
  done
  if command -v busybox > /dev/null 2>&1; then
    printf 'busybox awk\n'
  elif command -v awk > /dev/null 2>&1; then
    printf 'awk\n'
  else
    return 1
  fi
}

is_sha256_hex() {
  case "$1" in
    *[!0-9a-f]*) return 1 ;;
    *) [ "${#1}" -eq 64 ] ;;
  esac
}

# Extracts the active APK Signature Scheme v2/v3 signing certificate SHA-256 digest(s)
# directly from the APK Signing Block without executing any code from the APK.
extract_apk_certs() {
  apk_file="$1"
  awk_bin=$(find_awk) || return 1
  sz=$(stat -c %s "$apk_file" 2>/dev/null)
  [ -n "$sz" ] && [ "$sz" -ge 64 ] || return 1
  tail_len=$sz
  [ "$tail_len" -gt 65557 ] && tail_len=65557
  cd_off=$(tail -c "$tail_len" "$apk_file" 2>/dev/null | od -v -An -tx1 2>/dev/null | $awk_bin -v sz="$sz" '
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
  ') || return 1
  [ -n "$cd_off" ] && [ "$cd_off" -ge 32 ] || return 1
  blk_size=$(tail -c "+$((cd_off - 24 + 1))" "$apk_file" 2>/dev/null | head -c 24 | od -v -An -tx1 2>/dev/null | $awk_bin -v cd="$cd_off" '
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
  ') || return 1
  [ -n "$blk_size" ] && [ "$blk_size" -ge 24 ] || return 1
  blk_start=$((cd_off - 8 - blk_size))
  blk_head_len=$((blk_size - 16))
  [ "$blk_start" -ge 0 ] && [ "$blk_head_len" -ge 8 ] || return 1
  ranges=$(tail -c "+$((blk_start + 1))" "$apk_file" 2>/dev/null | head -c "$blk_head_len" | od -v -An -tx1 2>/dev/null | $awk_bin -v bsz="$blk_size" -v bstart="$blk_start" '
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
  ') || return 1
  [ -n "$ranges" ] || return 1
  certs=""
  old_ifs=$IFS
  IFS='
'
  for line in $ranges; do
    IFS=$old_ifs
    set -- $line
    coff=$1; clen=$2
    [ -n "$coff" ] && [ -n "$clen" ] || { IFS=$old_ifs; return 1; }
    csha=$(tail -c "+$((coff + 1))" "$apk_file" 2>/dev/null | head -c "$clen" | sha256sum 2>/dev/null)
    csha=$(printf '%s' "${csha%% *}" | tr '[:upper:]' '[:lower:]')
    is_sha256_hex "$csha" || { IFS=$old_ifs; return 1; }
    certs="${certs}${certs:+
}$csha"
  done
  IFS=$old_ifs
  [ -n "$certs" ] || return 1
  printf '%s\n' "$certs"
}

all_certs_match() {
  actual_list="$1"
  expected_cert="$2"
  is_sha256_hex "$expected_cert" || return 1
  found=0
  old_ifs=$IFS
  IFS='
'
  for c in $actual_list; do
    [ -n "$c" ] || continue
    found=1
    if [ "$c" != "$expected_cert" ]; then
      IFS=$old_ifs
      return 1
    fi
  done
  IFS=$old_ifs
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
  am force-stop "$XAPPS_PKG" 2>/dev/null
  for p in "$src_root" "$src_dir" "$src" "$dst_root" "$dir" "$dst" "$tmp_dst"; do
    [ ! -L "$p" ] || return 1
  done
  [ -f "$src" ] && [ ! -e "$dst" ] || return 0
  src_root_uid=$(stat -c %u "$src_root" 2>/dev/null) || return 1
  src_uid=$(stat -c %u "$src" 2>/dev/null) || return 1
  [ -n "$src_root_uid" ] && [ "$src_uid" = "$src_root_uid" ] || return 1
  uid=$(stat -c %u "$dst_root" 2>/dev/null) || return 1
  [ -n "$uid" ] || return 1
  # The app's own label, with its per-app categories (restorecon leaves those out).
  ctx=$(/system/bin/ls -dZ "$dst_root" 2>/dev/null) || ctx=""
  ctx=${ctx%% *}
  mkdir -p "$dir" && [ ! -L "$dir" ] && chown -h "$uid:$uid" "$dir" && chmod 771 "$dir" || return 1
  if [ -n "$ctx" ] && [ "$ctx" != "?" ]; then
    chcon -h "$ctx" "$dir" || return 1
  fi
  if ! { cp -f "$src" "$tmp_dst" && [ ! -L "$tmp_dst" ] && chown -h "$uid:$uid" "$tmp_dst" && chmod 660 "$tmp_dst" &&
         { [ -z "$ctx" ] || [ "$ctx" = "?" ] || chcon -h "$ctx" "$tmp_dst"; } &&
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
  installed_fresh=0
  if [ -f "$apk_src" ]; then
    size=$(stat -c %s "$apk_src" 2>/dev/null)
    out=""
    if [ -z "$size" ] || [ "$size" -le 0 ] || ! out=$(pm install -r -S "$size" < "$apk_src" 2>&1); then
      echo "app: install failed: ${out:-unreadable apk}"
      case "$out" in *SIGNATURES*|*UPDATE_INCOMPATIBLE*) echo "app: uninstall the XApps app first, then flash again" ;; esac
      rm -rf "$tmp"; umask "$old_umask"; return 1
    fi
    installed_fresh=1
    echo "app: installed"
  fi
  apk_paths=$(pm path "$XAPPS_PKG" 2>/dev/null | sed -n 's/^package://p' | tr -d '\r')
  apk=$(printf '%s\n' "$apk_paths" | grep -F '/base.apk' | head -n 1)
  [ -n "$apk" ] || apk=$(printf '%s\n' "$apk_paths" | head -n 1)
  if [ -z "$apk" ]; then
    echo "app: not installed"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  # Validate APK path, ownership, permissions, and integrity before running ScopeWriter as root.
  case "$apk" in
    /data/app/*) ;;
    *)
      echo "app: refusing untrusted apk path"
      rm -rf "$tmp"; umask "$old_umask"; return 1
      ;;
  esac
  case "$apk" in
    */../*|*/..)
      echo "app: refusing untrusted apk path"
      rm -rf "$tmp"; umask "$old_umask"; return 1
      ;;
  esac
  apk_uid=$(stat -c %u "$apk" 2>/dev/null)
  apk_mode=$(stat -c %a "$apk" 2>/dev/null)
  if [ -L "$apk" ] || [ ! -f "$apk" ] || [ "$apk_uid" != "1000" ]; then
    echo "app: refusing untrusted apk ownership or file type"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  case "$apk_mode" in
    ""|*[2367])
      echo "app: refusing world-writable apk"
      rm -rf "$tmp"; umask "$old_umask"; return 1
      ;;
  esac
  apk_certs=$(extract_apk_certs "$apk") || apk_certs=""
  if [ -z "$apk_certs" ]; then
    echo "app: refusing untrusted or unreadable apk signature"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  primary_cert=$(printf '%s\n' "$apk_certs" | head -n 1)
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
    expected_cert=$(tr -d '[:space:]' < "$APK_CERT_FILE" 2>/dev/null | tr '[:upper:]' '[:lower:]')
    if ! all_certs_match "$apk_certs" "$expected_cert"; then
      echo "app: apk signing certificate mismatch, flash full zip or update LSPosed manually"
      rm -rf "$tmp"; umask "$old_umask"; return 1
    fi
  else
    pinned_ok=0
    mod_cert_file="${apk_src%/*}/xapps-cert.sha256"
    if [ -f "$mod_cert_file" ] && [ ! -L "$mod_cert_file" ]; then
      mod_cert=$(tr -d '[:space:]' < "$mod_cert_file" 2>/dev/null | tr '[:upper:]' '[:lower:]')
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
  pm list packages > "$tmp/packages.txt" 2>/dev/null
  if [ ! -s "$tmp/packages.txt" ]; then
    echo "lsposed: package manager unavailable, enable XApps and tick its scope in LSPosed"
    rm -rf "$tmp"; umask "$old_umask"; return 1
  fi
  kept=$(copy_old_settings)
  # Before the old apps go: uninstalling one drops its LSPosed settings.
  res=$(app_process -Djava.class.path="$apk" /system/bin io.github.leekin2.xapps.ScopeWriter "$LSPD_DB" "$apk" 0 "$tmp/packages.txt" $OLD_APPS --disable $kept 2>"$tmp/scope.err" | tail -n 1)
  err=$(tail -n 3 "$tmp/scope.err" 2>/dev/null | tr '\n' ' ')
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
