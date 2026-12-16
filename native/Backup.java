package it.mycloud.app;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import androidx.core.content.ContextCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Configurazione e pianificazione del backup automatico delle foto (WorkManager). */
final class Backup {
    static final String PREFS = "mycloud_backup";
    static final String WORK = "mycloud-photo-backup";
    static final String WORK_NOW = "mycloud-photo-backup-now";

    private Backup() { }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static Uri imagesUri() { return MediaStore.Images.Media.EXTERNAL_CONTENT_URI; }
    static Uri videosUri() { return MediaStore.Video.Media.EXTERNAL_CONTENT_URI; }

    /** Configurazione mostrata alla pagina (senza il token). */
    static String getJson(Context c) {
        SharedPreferences p = prefs(c);
        JSONObject o = new JSONObject();
        try {
            o.put("enabled", p.getBoolean("enabled", false));
            o.put("wifiOnly", p.getBoolean("wifiOnly", true));
            o.put("charging", p.getBoolean("charging", false));
            o.put("videos", p.getBoolean("videos", false));
            o.put("folder", p.getString("folder", ""));
            o.put("device", p.getString("device", ""));
            o.put("sid", p.getString("sid", ""));
        } catch (JSONException ignored) { }
        return o.toString();
    }

    /** Unisce le chiavi presenti nel JSON alla configurazione salvata. */
    static void update(Context c, String json) {
        try {
            JSONObject j = new JSONObject(json);
            SharedPreferences p = prefs(c);
            SharedPreferences.Editor e = p.edit();
            boolean wasOn = p.getBoolean("enabled", false);
            if (j.has("server")) e.putString("server", j.getString("server").replaceAll("/+$", ""));
            if (j.has("token")) e.putString("token", j.getString("token"));
            if (j.has("sid")) e.putString("sid", j.getString("sid"));
            if (j.has("folder")) e.putString("folder", j.getString("folder"));
            if (j.has("device")) e.putString("device", j.getString("device"));
            if (j.has("wifiOnly")) e.putBoolean("wifiOnly", j.getBoolean("wifiOnly"));
            if (j.has("charging")) e.putBoolean("charging", j.getBoolean("charging"));
            if (j.has("videos")) e.putBoolean("videos", j.getBoolean("videos"));
            if (j.has("existing")) e.putBoolean("existing", j.getBoolean("existing"));
            if (j.optBoolean("rescan", false)) { // "Carica anche le foto già presenti": si riparte dall'inizio (il server salta quelle già caricate)
                e.putBoolean("existing", true).putLong("lastImg", 0).putLong("lastVid", p.getBoolean("videos", false) ? 0 : -1);
            }
            if (j.has("enabled")) {
                boolean on = j.getBoolean("enabled");
                e.putBoolean("enabled", on);
                if (on && !wasOn) { // nuova attivazione: si parte da "adesso" (oppure da zero se richiesto)
                    e.putLong("lastImg", -1).putLong("lastVid", -1).putInt("uploaded", 0).putString("lastError", "");
                }
                if (!on) e.remove("token");
            }
            e.apply();
        } catch (JSONException ignored) { }
    }

    static String[] missingPermissions(Context c) {
        SharedPreferences p = prefs(c);
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            need.add(Manifest.permission.READ_MEDIA_IMAGES);
            if (p.getBoolean("videos", false)) need.add(Manifest.permission.READ_MEDIA_VIDEO);
        } else {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        List<String> miss = new ArrayList<>();
        for (String s : need)
            if (ContextCompat.checkSelfPermission(c, s) != PackageManager.PERMISSION_GRANTED) miss.add(s);
        return miss.toArray(new String[0]);
    }

    static long maxId(Context c, Uri base) {
        try (Cursor q = c.getContentResolver().query(base, new String[]{MediaStore.MediaColumns._ID}, null, null, "_id DESC")) {
            if (q != null && q.moveToFirst()) return q.getLong(0);
        } catch (Exception ignored) { }
        return 0;
    }

    static int pending(Context c, Uri base, long last) {
        try (Cursor q = c.getContentResolver().query(base, new String[]{MediaStore.MediaColumns._ID}, "_id > ?", new String[]{String.valueOf(Math.max(last, 0))}, null)) {
            return q == null ? 0 : q.getCount();
        } catch (Exception e) { return 0; }
    }

    /** Fissa i punti di partenza ("solo foto nuove") la prima volta che i permessi sono disponibili. */
    static void initBaselines(Context c) {
        SharedPreferences p = prefs(c);
        boolean existing = p.getBoolean("existing", false);
        SharedPreferences.Editor e = p.edit();
        if (p.getLong("lastImg", -1) < 0) e.putLong("lastImg", existing ? 0 : maxId(c, imagesUri()));
        if (p.getBoolean("videos", false) && p.getLong("lastVid", -1) < 0) e.putLong("lastVid", existing ? 0 : maxId(c, videosUri()));
        e.apply();
    }

    static String statusJson(Context c) {
        SharedPreferences p = prefs(c);
        JSONObject o = new JSONObject();
        try {
            boolean perm = missingPermissions(c).length == 0;
            o.put("permission", perm);
            o.put("uploaded", p.getInt("uploaded", 0));
            o.put("lastRun", p.getLong("lastRun", 0));
            o.put("lastError", p.getString("lastError", ""));
            if (perm && p.getBoolean("enabled", false)) {
                long li = p.getLong("lastImg", -1), lv = p.getLong("lastVid", -1);
                int n = li >= 0 ? pending(c, imagesUri(), li) : 0;
                if (p.getBoolean("videos", false) && lv >= 0) n += pending(c, videosUri(), lv);
                o.put("pending", n);
            }
        } catch (JSONException ignored) { }
        return o.toString();
    }

    /** (Ri)pianifica il controllo periodico secondo le opzioni scelte, oppure lo ferma. */
    static void apply(Context c) {
        SharedPreferences p = prefs(c);
        WorkManager wm = WorkManager.getInstance(c);
        if (!p.getBoolean("enabled", false)) {
            wm.cancelUniqueWork(WORK);
            wm.cancelUniqueWork(WORK_NOW);
            return;
        }
        initBaselines(c);
        Constraints cons = new Constraints.Builder()
                .setRequiredNetworkType(p.getBoolean("wifiOnly", true) ? NetworkType.UNMETERED : NetworkType.CONNECTED)
                .setRequiresCharging(p.getBoolean("charging", false))
                .build();
        PeriodicWorkRequest w = new PeriodicWorkRequest.Builder(PhotoBackupWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(cons).build();
        wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, w);
    }

    /** "Esegui ora": rispetta la scelta Wi-Fi/dati, ignora il vincolo di ricarica. */
    static void runNow(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("enabled", false)) return;
        initBaselines(c);
        Constraints cons = new Constraints.Builder()
                .setRequiredNetworkType(p.getBoolean("wifiOnly", true) ? NetworkType.UNMETERED : NetworkType.CONNECTED)
                .build();
        OneTimeWorkRequest w = new OneTimeWorkRequest.Builder(PhotoBackupWorker.class).setConstraints(cons).build();
        WorkManager.getInstance(c).enqueueUniqueWork(WORK_NOW, ExistingWorkPolicy.REPLACE, w);
    }

    static ContentResolver cr(Context c) { return c.getContentResolver(); }
}
