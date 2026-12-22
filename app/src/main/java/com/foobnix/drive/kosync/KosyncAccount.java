package com.foobnix.drive.kosync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import com.foobnix.opds.OPDS;

import java.util.Locale;
import java.util.UUID;

import okhttp3.HttpUrl;

/**
 * The KOReader sync account, in the app's private preferences only: never in the log or in the
 * Librera folder, which is on shared storage and synced. With Komga the user name is a secret too,
 * the API key.
 */
public class KosyncAccount {

    private static final String PREFS = "KosyncAccount";

    public String server = "";
    public String user = "";
    public String password = "";
    public boolean enabled;
    /** The server refused the account: nothing is sent until the user signs in again. */
    public boolean rejected;
    public String device = "";
    public String deviceId = "";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static KosyncAccount get(Context c) {
        final SharedPreferences sp = prefs(c);
        final KosyncAccount a = new KosyncAccount();
        a.server = sp.getString("server", "");
        a.user = sp.getString("user", "");
        a.password = sp.getString("password", "");
        a.enabled = sp.getBoolean("enabled", false);
        a.rejected = sp.getBoolean("rejected", false);
        a.device = "Librera " + Build.MODEL;
        a.deviceId = sp.getString("deviceId", "");
        if (a.deviceId.isEmpty()) {
            a.deviceId = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.US);
            sp.edit().putString("deviceId", a.deviceId).apply();
        }
        return a;
    }

    public void save(Context c) {
        prefs(c).edit()
                .putString("server", server)
                .putString("user", user)
                .putString("password", password)
                .putBoolean("enabled", enabled)
                .putBoolean("rejected", rejected)
                .apply();
    }

    public boolean isSignedIn() {
        return !server.isEmpty();
    }

    public boolean isActive() {
        return enabled && isSignedIn();
    }

    /** What the settings show. Not the user: that can be a key. */
    public String serverLabel() {
        final HttpUrl url = HttpUrl.parse(server);
        return url == null ? server : url.host();
    }

    public KosyncClient client() {
        return new KosyncClient(server, user, password, OPDS.client);
    }
}
