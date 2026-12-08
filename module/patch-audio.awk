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
    while (match(rest,/<stream_config[ \t\r\n]*>/)) {
        start=consumed+RSTART; tail=substr(clean,start)
        closing=index(tail,"</stream_config>"); if (!closing) exit 2
        lengthBlock=closing+length("</stream_config>")-1
        block=substr(clean,start,lengthBlock)
        if (block ~ /<name>[ \t\r\n]*HOTWORD_VOICE_UI[ \t\r\n]*<\/name>/) {
            targets++
            blockStart=start; blockLen=lengthBlock
            attrs=block; count=0
            while (match(attrs,/get_module_version[ \t\r\n]*=/)) {
                count++; attrs=substr(attrs,RSTART+RLENGTH)
            }
            if (count!=1 || !match(block,/get_module_version[ \t\r\n]*=[ \t\r\n]*["\047](false|true)["\047]/)) exit 3
            attribute=substr(block,RSTART,RLENGTH); offset=start+RSTART-1
            match(attribute,/["\047](false|true)["\047]$/)
            valueStart=offset+RSTART; valueLength=RLENGTH-2
        }
        consumed=start+lengthBlock-1; rest=substr(clean,consumed+1)
    }
    if (targets!=1) exit 4
    out = substr(raw,1,valueStart-1) "true" substr(raw,valueStart+valueLength)
    if (fix_lpi_dmic == 1) {
        targetProfile = ""
        if (index(clean, "name=\"DUAL_MIC_16KHZ_16BIT_RAW_LPI\"") > 0) {
            targetProfile = "DUAL_MIC_16KHZ_16BIT_RAW_LPI"
        } else if (index(clean, "name=\"DUAL_MIC_16KHZ_16BIT_RAW_NLPI\"") > 0) {
            targetProfile = "DUAL_MIC_16KHZ_16BIT_RAW_NLPI"
        } else if (index(clean, "name=\"DUAL_MIC_48KHZ_16BIT_RAW_NLPI\"") > 0) {
            targetProfile = "DUAL_MIC_48KHZ_16BIT_RAW_NLPI"
        }
        if (targetProfile != "") {
            # Re-locate HOTWORD_VOICE_UI block in out (length delta is at most +/- 1 byte from false->true).
            delta = length(out) - length(raw)
            hb = substr(out, blockStart, blockLen + delta)
            if (match(hb, /<low_power[^>]*capture_profile_handset[ \t\r\n]*=[ \t\r\n]*["\047]SINGLE_MIC_16KHZ_16BIT_RAW_LPI["\047]/)) {
                seg = substr(hb, RSTART, RLENGTH)
                sub(/SINGLE_MIC_16KHZ_16BIT_RAW_LPI/, targetProfile, seg)
                hb = substr(hb, 1, RSTART - 1) seg substr(hb, RSTART + RLENGTH)
                out = substr(out, 1, blockStart - 1) hb substr(out, blockStart + blockLen + delta)
            }
        }
    }
    printf "%s", out
}
