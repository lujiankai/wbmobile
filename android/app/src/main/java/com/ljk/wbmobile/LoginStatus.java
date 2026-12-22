package com.ljk.wbmobile;

import org.json.JSONObject;

/** Only the local account service can confirm a sign-in. */
enum LoginStatus {
    WAITING, AUTHENTICATED, FAILED, UNAVAILABLE;

    static LoginStatus parse(String response) {
        try {
            JSONObject root = new JSONObject(response);
            JSONObject data = root.has("data") ? root.getJSONObject("data") : root;
            if (Boolean.TRUE.equals(data.opt("authenticated"))) return AUTHENTICATED;
            if (!Boolean.FALSE.equals(data.opt("authenticated"))) return UNAVAILABLE;
            if (!data.isNull("loginError") && !data.optString("loginError").trim().isEmpty()) return FAILED;
            return WAITING;
        } catch (Exception invalid) {
            return UNAVAILABLE;
        }
    }
}
