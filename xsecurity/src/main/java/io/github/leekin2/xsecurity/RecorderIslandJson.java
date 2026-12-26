package io.github.leekin2.xsecurity;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Patches HyperOS Screen Recorder's Super Island JSON payload to add a pause/resume button and
 * freeze the island timer while paused. Returns the original input unchanged if malformed.
 */
final class RecorderIslandJson {
    static final String ICON_PAUSE = "miui.focus.pic_xapps_pause";
    static final String ICON_PAUSE_DARK = "miui.focus.pic_xapps_pause_dark";
    static final String ICON_RESUME = "miui.focus.pic_xapps_resume";
    static final String ICON_RESUME_DARK = "miui.focus.pic_xapps_resume_dark";

    private RecorderIslandJson() { }

    static String patch(String json, boolean paused, long pausedAtWallMs,
                        String actionTitle, String actionUri, boolean addButton) {
        if (json == null || json.isEmpty()) return json;
        try {
            JSONObject root = new JSONObject(json);
            JSONObject paramV2 = root.optJSONObject("param_v2");
            if (paramV2 == null) return json;

            if (addButton) {
                JSONArray actions = paramV2.optJSONArray("actions");
                if (actions != null && actions.length() < 3 && !containsOurButton(actions)) {
                    String icon = paused ? ICON_RESUME : ICON_PAUSE;
                    String iconDark = paused ? ICON_RESUME_DARK : ICON_PAUSE_DARK;
                    JSONObject btn = new JSONObject()
                            .put("actionIcon", icon)
                            .put("actionIconDark", iconDark)
                            .put("actionTitle", actionTitle == null ? "" : actionTitle)
                            .put("actionIntentType", 2)
                            .put("actionIntent", actionUri == null ? "" : actionUri);
                    JSONArray updated = new JSONArray();
                    updated.put(btn);
                    for (int i = 0; i < actions.length(); i++) {
                        updated.put(actions.get(i));
                    }
                    paramV2.put("actions", updated);
                }
            }

            if (paused) {
                JSONObject paramIsland = paramV2.optJSONObject("param_island");
                if (paramIsland != null) {
                    JSONObject bigArea = paramIsland.optJSONObject("bigIslandArea");
                    if (bigArea != null) {
                        JSONObject digitInfo = bigArea.optJSONObject("sameWidthDigitInfo");
                        if (digitInfo != null) {
                            freezeTimer(digitInfo.optJSONObject("timerInfo"), pausedAtWallMs);
                        }
                    }
                }
                JSONObject chatInfo = paramV2.optJSONObject("chatInfo");
                if (chatInfo != null) {
                    freezeTimer(chatInfo.optJSONObject("timerInfo"), pausedAtWallMs);
                }
            }

            return root.toString();
        } catch (Throwable malformed) {
            return json;
        }
    }

    private static boolean containsOurButton(JSONArray actions) {
        for (int i = 0; i < actions.length(); i++) {
            JSONObject item = actions.optJSONObject(i);
            if (item == null) continue;
            String icon = item.optString("actionIcon", "");
            if (ICON_PAUSE.equals(icon) || ICON_RESUME.equals(icon)) return true;
        }
        return false;
    }

    private static void freezeTimer(JSONObject timerInfo, long pausedAtWallMs) throws org.json.JSONException {
        if (timerInfo == null) return;
        timerInfo.put("timerType", 2);
        timerInfo.put("timerSystemCurrent", pausedAtWallMs);
    }
}
