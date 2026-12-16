package it.mycloud.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

/**
 * Cosa fare quando si tocca una notifica. L'azione viaggia come piccolo JSON.
 * MainActivity è raggiungibile da altre app, quindi nella notifica non finisce mai l'indirizzo di un file:
 * solo un codice casuale, valido per i file registrati qui da MyCloud.
 */
final class NotifAction {

    static final String EXTRA = "mc_action";
    static final String PREFIX = "it.mycloud.app.NOTIF.";
    private static final int KEEP = 60;

    static String transfers() { return "{\"type\":\"transfers\"}"; }

    static String backup() { return "{\"type\":\"backup\"}"; }

    /** Notifica inviata dal server (condivisioni, spazio, cestino…). */
    static String server(String kind, String target, String userId) {
        try {
            return new JSONObject().put("type", "server").put("kind", kind == null ? "" : kind)
                    .put("target", target == null ? "" : target).put("uid", userId == null ? "" : userId).toString();
        } catch (Exception e) {
            return transfers();
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("mycloud_notif", Context.MODE_PRIVATE);
    }

    private static JSONArray files(Context c) {
        try { return new JSONArray(prefs(c).getString("files", "[]")); } catch (Exception e) { return new JSONArray(); }
    }

    /** Registra un file scaricato, per poterlo aprire dalla notifica. */
    static synchronized String file(Context c, Uri uri, String mime) {
        try {
            String token = UUID.randomUUID().toString();
            JSONArray old = files(c), list = new JSONArray();
            list.put(new JSONObject().put("t", token).put("uri", uri.toString()).put("mime", mime));
            for (int i = 0; i < old.length(); i++) {
                if (list.length() < KEEP) list.put(old.getJSONObject(i));
                else release(c, old.getJSONObject(i).optString("uri"));
            }
            prefs(c).edit().putString("files", list.toString()).apply();
            return new JSONObject().put("type", "file").put("token", token).toString();
        } catch (Exception e) {
            return transfers();
        }
    }

    /** @return { indirizzo, tipo } del file registrato, oppure null */
    static synchronized String[] lookup(Context c, String token) {
        JSONArray list = files(c);
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o != null && o.optString("t").equals(token)) return new String[]{o.optString("uri"), o.optString("mime")};
        }
        return null;
    }

    private static void release(Context c, String uri) {
        try {
            c.getContentResolver().releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) { }
    }

    private NotifAction() { }
}
