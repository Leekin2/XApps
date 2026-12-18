# Preserve the source bytes; edit only unambiguous HOTWORD_VOICE_UI attributes.
# Optional -v fix_lpi_dmic=1 switches HOTWORD_VOICE_UI low_power handset profile
# from SINGLE_MIC_16KHZ_16BIT_RAW_LPI (unwired MSM_DMIC on some devices like Xiaomi 17 / canoe)
# to DUAL_MIC_16KHZ_16BIT_RAW_LPI (wired SWR_MIC va-mic-dmic-lpi).
BEGIN { RS="\034"; ORS="" }
function spaces(n, s) { s=""; while(n-->0) s=s " "; return s }
function uncomment(s, p,q) {
    while ((p=index(s,"<!--"))>0) {
        q=index(substr(s,p+4),"-->"); if (!q) return ""
        q=p+q+5
        s=substr(s,1,p-1) spaces(q-p+1) substr(s,q+1)
    }
    return s
}
{
    raw=$0; clean=uncomment(raw); rest=clean; consumed=0; targets=0
    while (match(rest,/<stream_config([ \t\r\n]+[^>]*)?[ \t\r\n]*>/)) {
        start=consumed+RSTART; openLen=RLENGTH
        openTag=substr(rest,RSTART,openLen)
        if (substr(openTag, length(openTag)-1) == "/>") {
            consumed=start+openLen-1; rest=substr(clean,consumed+1)
            continue
        }
        tail=substr(clean,start)
        closing=index(tail,"</stream_config>"); if (!closing) exit 2
        lengthBlock=closing+length("</stream_config>")-1
        block=substr(clean,start,lengthBlock)
        if (block ~ /<name>[ \t\r\n]*HOTWORD_VOICE_UI[ \t\r\n]*<\/name>/) {
            targets++
            blockStart=start; blockLen=lengthBlock
            targetCleanBlock=block
        }
        consumed=start+lengthBlock-1; rest=substr(clean,consumed+1)
    }
    if (targets!=1) exit 4

    # Rewrite every uncommented get_module_version="false" inside HOTWORD_VOICE_UI to "true".
    # If get_module_version is absent (count == 0) or already "true", keep raw bytes intact
    # instead of failing with unsupported.
    hb_raw = substr(raw, blockStart, blockLen)
    hb_rest = targetCleanBlock; hb_out = ""; hb_pos = 1
    while (match(hb_rest, /get_module_version[ \t\r\n]*=[ \t\r\n]*["\047]false["\047]/)) {
        m_start = RSTART; m_len = RLENGTH
        seg_start = hb_pos + m_start - 1
        seg = substr(hb_raw, seg_start, m_len)
        sub(/false/, "true", seg)
        hb_out = hb_out substr(hb_raw, hb_pos, m_start - 1) seg
        hb_pos = seg_start + m_len
        hb_rest = substr(targetCleanBlock, hb_pos)
    }
    if (hb_pos > 1) {
        hb_raw = hb_out substr(hb_raw, hb_pos)
        out = substr(raw, 1, blockStart - 1) hb_raw substr(raw, blockStart + blockLen)
    } else {
        out = raw
    }

    if (fix_lpi_dmic == 1) {
        # Never write NLPI or 48kHz profiles into <low_power>; restrict lookup strictly to a
        # real <capture_profile> definition for DUAL_MIC_16KHZ_16BIT_RAW_LPI.
        targetProfile = ""
        if (clean ~ /<capture_profile[ \t\r\n]+[^>]*name[ \t\r\n]*=[ \t\r\n]*["\047]DUAL_MIC_16KHZ_16BIT_RAW_LPI["\047][^>]*>/) {
            targetProfile = "DUAL_MIC_16KHZ_16BIT_RAW_LPI"
        }
        if (targetProfile != "") {
            # Re-locate HOTWORD_VOICE_UI block in out and match against its uncommented mirror
            # so commented-out <low_power> tags are never patched instead of the active tag.
            # Preserve existing multi-mic (TRI_MIC / QUAD_MIC) profiles untouched; only rewrite
            # capture_profile_handset from SINGLE_MIC_16KHZ_16BIT_RAW_LPI to DUAL_MIC_16KHZ_16BIT_RAW_LPI.
            delta = length(out) - length(raw)
            hb = substr(out, blockStart, blockLen + delta)
            hb_clean = uncomment(hb)
            if (hb_clean != "" && hb_clean !~ /<low_power[^>]*capture_profile_handset[ \t\r\n]*=[ \t\r\n]*["\047](TRI_MIC|QUAD_MIC)_/) {
                hb_rest = hb_clean; hb_out = ""; hb_pos = 1
                while (match(hb_rest, /<low_power[^>]*capture_profile_handset[ \t\r\n]*=[ \t\r\n]*["\047]SINGLE_MIC_16KHZ_16BIT_RAW_LPI["\047]/)) {
                    m_start = RSTART; m_len = RLENGTH
                    seg_start = hb_pos + m_start - 1
                    seg = substr(hb, seg_start, m_len)
                    if (match(seg, /capture_profile_handset[ \t\r\n]*=[ \t\r\n]*["\047]SINGLE_MIC_16KHZ_16BIT_RAW_LPI["\047]/)) {
                        attr = substr(seg, RSTART, RLENGTH)
                        sub(/SINGLE_MIC_16KHZ_16BIT_RAW_LPI/, targetProfile, attr)
                        seg = substr(seg, 1, RSTART - 1) attr substr(seg, RSTART + RLENGTH)
                    }
                    hb_out = hb_out substr(hb, hb_pos, m_start - 1) seg
                    hb_pos = seg_start + m_len
                    hb_rest = substr(hb_clean, hb_pos)
                }
                if (hb_pos > 1) {
                    hb = hb_out substr(hb, hb_pos)
                    out = substr(out, 1, blockStart - 1) hb substr(out, blockStart + blockLen + delta)
                }
            }
        }
    }
    printf "%s", out
}
