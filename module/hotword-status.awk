# Keep initialization, destruction and detector type within the same voiceinteraction session,
# isolate user 0 from Dual Apps (user 999) / Work Profile sections, and verify active DSP
# recognition sessions from dumpsys soundtrigger (Android 17+ / non-HDS).
BEGIN {
    available = 0
    vi_user = 0
    vi_disabled = 0
    vi_temp_disabled = 0
    vi_disconnected = 0
    google = 0
    google_component = 0
    initialized = 0
    destroyed = 1
    type = ""
    dsp = 0
    software = 0

    in_st = 0
    in_st_active = 0
    st_disabled = 0
    st_google = 0
    st_active = 0
}
function flush_vi() {
    if (vi_user == 0 && google && initialized && !destroyed) {
        if (type == "trusted_hotword_dsp") dsp = 1
        if (type == "trusted_hotword_software") software = 1
    }
    initialized = 0
    destroyed = 1
    type = ""
}
function flush_st(    k) {
    for (k in st_state) {
        if (st_state[k] == "active") st_active = 1
        delete st_state[k]
    }
}
function trim(s) {
    sub(/^[[:space:]]+/, "", s)
    sub(/[[:space:]]+$/, "", s)
    return s
}
{ sub(/\r$/, "") }
/VOICE INTERACTION/ {
    flush_st()
    in_st = 0
    in_st_active = 0
    st_google = 0
    vi_user = 0
    available = 1
    next
}
!in_st && /^[[:space:]]*User[[:space:]]+[0-9]+:/ {
    flush_vi()
    u = $0
    sub(/^[[:space:]]*User[[:space:]]+/, "", u)
    sub(/[^0-9].*$/, "", u)
    vi_user = u + 0
    google = 0
    next
}
!in_st && /(mUser|userId|[[:space:]]user)[=:][[:space:]]*[0-9]+/ {
    u = $0
    sub(/^.*(mUser|userId|[[:space:]]user)[=:][[:space:]]*/, "", u)
    sub(/[^0-9].*$/, "", u)
    if (u != "") {
        new_u = u + 0
        if (new_u != vi_user) {
            flush_vi()
            google = 0
        }
        vi_user = new_u
    }
}
!in_st && vi_user == 0 && /mEnableService:[[:space:]]*false/ { vi_disabled = 1 }
!in_st && vi_user == 0 && /mEnableService:[[:space:]]*true/ { vi_disabled = 0 }
!in_st && vi_user == 0 && /mTemporarilyDisabled:[[:space:]]*true/ { vi_temp_disabled = 1 }
!in_st && vi_user == 0 && /mTemporarilyDisabled:[[:space:]]*false/ { vi_temp_disabled = 0 }
!in_st && vi_user == 0 && /mComponent=/ {
    flush_vi()
    google = ($0 ~ /mComponent=com\.google\.android\.googlequicksearchbox\//)
    if (google) {
        google_component = 1
        vi_disconnected = 0
    }
}
!in_st && vi_user == 0 && /mService=null/ {
    if (google) vi_disconnected = 1
}
!in_st && vi_user == 0 && /mService=[^[:space:]]+/ && $0 !~ /mService=null/ {
    if (google) vi_disconnected = 0
}
!in_st && vi_user == 0 && /mCallback=/ { flush_vi() }
!in_st && vi_user == 0 && /Active session:/ { flush_vi(); google = 0 }
!in_st && vi_user == 0 && /mInitialized[=:]/ { initialized = ($0 ~ /mInitialized[=:][[:space:]]*true/) }
!in_st && vi_user == 0 && /mDestroyed[=:]/ { destroyed = !($0 ~ /mDestroyed[=:][[:space:]]*false/) }
!in_st && vi_user == 0 && /DetectorType[=:]/ {
    type = $0
    sub(/^.*DetectorType[=:]/, "", type)
    type = trim(type)
    sub(/[[:space:],}].*$/, "", type)
}
/##Service-Wide logs:|##Device state logs:|##Active Session dumps:/ {
    flush_vi()
    flush_st()
    in_st = 1
    st_google = 0
    in_st_active = ($0 ~ /##Active Session dumps:/) ? 1 : 0
    next
}
in_st && /DeviceState:/ {
    val = $0
    sub(/^.*DeviceState:[[:space:]]*/, "", val)
    val = trim(val)
    sub(/[[:space:],}].*$/, "", val)
    if (val == "DISABLE") st_disabled = 1
    else if (val == "ENABLE" || val == "CAPTURE") st_disabled = 0
    next
}
in_st && in_st_active && /for package:/ {
    flush_st()
    st_google = ($0 ~ /for package:[[:space:]]*com\.google\.android\.googlequicksearchbox([^A-Za-z0-9_.]|$)/)
    next
}
in_st && in_st_active && st_google {
    if ($0 ~ /for:[[:space:]]*[0-9A-Fa-f-]+/) {
        uuid = $0
        sub(/^.*for:[[:space:]]*/, "", uuid)
        sub(/[^0-9A-Fa-f-].*$/, "", uuid)
        if (uuid != "") {
            if ($0 ~ /ERROR|FAIL|STOP_RECOGNITION|PAUSE|SUSPEND|UNLOAD|DETACH|ABORT|INVALIDATE/) {
                st_state[uuid] = "stopped"
            } else if ($0 ~ /START_RECOGNITION|RESUME_RECOGNITION|RESUME/) {
                st_state[uuid] = "active"
            }
        }
    }
}
END {
    flush_vi()
    flush_st()
    if (!dsp && available && google_component && !vi_disabled && !vi_temp_disabled && !vi_disconnected && !st_disabled && st_active) {
        dsp = 1
    }
    print (!available ? "unknown" : dsp ? "dsp" : software ? "software" : "inactive")
}
