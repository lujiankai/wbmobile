package com.ljk.wbmobile;

import android.content.Context;
import android.content.SharedPreferences;

final class Config {
    private final SharedPreferences sp;
    private final Secrets secrets;

    Config(Context context) {
        sp = context.getSharedPreferences("wb", Context.MODE_PRIVATE);
        secrets = new Secrets(context, "wb");
    }

    String host() { return sp.getString("host", ""); }
    int port() { return sp.getInt("port", 8890); }
    String password() { return secrets.read("password"); }
    String base() { return Endpoints.base(host(), port()); }

    void save(String host, int port, String password) {
        if (Endpoints.base(host, port) == null) throw new IllegalArgumentException("地址无效，远程连接需要 HTTPS");
        SharedPreferences.Editor edit = sp.edit().putString("host", host).putInt("port", port);
        if (!secrets.put(edit, "password", password).commit()) throw new IllegalStateException("配置保存失败");
    }
}
