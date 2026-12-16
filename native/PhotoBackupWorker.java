package it.mycloud.app;

import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Carica sul server le foto (e, se richiesto, i video) comparsi dopo l'attivazione del backup.
 * Usa lo stesso upload a blocchi riprendibile del sito, con un token dedicato e revocabile.
 */
public class PhotoBackupWorker extends Worker {

    private static final int CHUNK = 2 * 1024 * 1024;
    private static final int NOTIF_ID = 7001;

    private static class Resp { int code; String body; }
    private static class Item { long id; String name, mime; long size, mtime; }
    private static class AuthException extends IOException { AuthException() { super("Sessione scaduta: riattiva il backup"); } }
    /** Errore che non dipende dal singolo file (es. spazio esaurito): si ferma e riprova più tardi senza saltare foto. */
    private static class StopException extends IOException { StopException(String m) { super(m); } }

    public PhotoBackupWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        SharedPreferences sp = Backup.prefs(ctx);
        if (!sp.getBoolean("enabled", false)) return Result.success();
        if (Backup.missingPermissions(ctx).length > 0) {
            sp.edit().putString("lastError", "Manca il permesso di leggere le foto").putLong("lastRun", System.currentTimeMillis()).apply();
            return Result.failure();
        }
        Backup.initBaselines(ctx);
        int[] uploaded = {0};
        String err = null;
        boolean retry = false;
        try {
            retry = run(ctx, sp, false, uploaded);
            if (!isStopped() && sp.getBoolean("videos", false)) retry |= run(ctx, sp, true, uploaded);
        } catch (AuthException e) {
            err = e.getMessage();
        } catch (InterruptedIOException e) {
            retry = true;
        } catch (Exception e) {
            err = e.getMessage() == null ? "Errore sconosciuto" : e.getMessage();
            retry = true;
        }
        SharedPreferences.Editor ed = sp.edit().putLong("lastRun", System.currentTimeMillis())
                .putInt("uploaded", sp.getInt("uploaded", 0) + uploaded[0]);
        if (err != null) ed.putString("lastError", err); else if (!retry) ed.putString("lastError", "");
        ed.apply();
        if (uploaded[0] > 0) Notifier.done(ctx, NOTIF_ID, "Backup foto completato", uploaded[0] + (uploaded[0] == 1 ? " nuovo file caricato" : " nuovi file caricati"), NotifAction.backup());
        else Notifier.cancel(ctx, NOTIF_ID);
        if (err != null && err.startsWith("Sessione scaduta")) return Result.failure();
        return retry ? Result.retry() : Result.success();
    }

    /** @return true se resta lavoro da riprovare più tardi */
    private boolean run(Context ctx, SharedPreferences sp, boolean video, int[] uploaded) throws IOException {
        Uri base = video ? Backup.videosUri() : Backup.imagesUri();
        String key = video ? "lastVid" : "lastImg";
        long last = sp.getLong(key, 0);
        List<Item> items = new ArrayList<>();
        String[] proj = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_MODIFIED, "datetaken"};
        try (Cursor q = ctx.getContentResolver().query(base, proj, "_id > ?", new String[]{String.valueOf(last)}, "_id ASC")) {
            while (q != null && q.moveToNext() && items.size() < 500) {
                Item it = new Item();
                it.id = q.getLong(0); it.name = q.getString(1); it.size = q.getLong(2); it.mime = q.getString(3);
                long taken = q.isNull(5) ? 0 : q.getLong(5);
                it.mtime = taken > 0 ? taken : q.getLong(4) * 1000;
                items.add(it);
            }
        }
        boolean retry = false;
        int n = 0;
        for (Item it : items) {
            if (isStopped()) return true;
            Notifier.progress(ctx, NOTIF_ID, "Backup foto in corso", (n + 1) + " di " + items.size() + " · " + it.name, n, items.size(), NotifAction.backup());
            int fails = sp.getInt("fail_" + (video ? "v" : "i") + it.id, 0);
            try {
                if (it.size > 0) upload(ctx, sp, base, it, video);
                sp.edit().putLong(key, it.id).remove("fail_" + (video ? "v" : "i") + it.id).apply();
                uploaded[0]++;
            } catch (AuthException e) {
                throw e;
            } catch (InterruptedIOException | StopException e) {
                throw e;
            } catch (IOException e) {
                if (fails + 1 >= 5) { // file che non si riesce a caricare: lo saltiamo per non bloccare il resto
                    sp.edit().putLong(key, it.id).putString("lastError", "Saltato «" + it.name + "»: " + e.getMessage()).apply();
                } else {
                    sp.edit().putInt("fail_" + (video ? "v" : "i") + it.id, fails + 1).apply();
                    retry = true;
                    break; // mantiene l'ordine: si riprova dallo stesso file
                }
            }
            n++;
        }
        return retry || items.size() >= 500;
    }

    private void upload(Context ctx, SharedPreferences sp, Uri base, Item it, boolean video) throws IOException {
        String server = sp.getString("server", ""), token = sp.getString("token", "");
        if (server.isEmpty() || token.isEmpty()) throw new AuthException();
        JSONObject init = new JSONObject();
        try {
            init.put("name", it.name == null ? "foto-" + it.id : it.name);
            init.put("size", it.size);
            init.put("mime", it.mime == null ? "application/octet-stream" : it.mime);
            init.put("folder", sp.getString("folder", "Backup foto"));
            init.put("key", "bk:" + sp.getString("device", "") + ":" + (video ? "v" : "i") + ":" + it.id);
            init.put("dedupe", true);
            init.put("mtime", it.mtime);
        } catch (Exception e) { throw new IOException(e.getMessage()); }

        byte[] ib = init.toString().getBytes(StandardCharsets.UTF_8);
        Resp r = request("POST", server + "/api/uploads", token, "application/json", ib, ib.length);
        check(r);
        JSONObject j = parse(r);
        if (j.optBoolean("done")) return;
        String uid = j.optString("id");
        long off = j.optLong("offset", 0);

        Uri uri = ContentUris.withAppendedId(base, it.id);
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) throw new IOException("File non leggibile");
            FileChannel ch = new FileInputStream(pfd.getFileDescriptor()).getChannel();
            byte[] buf = new byte[CHUNK];
            while (true) {
                if (isStopped()) throw new InterruptedIOException("stop");
                ch.position(off);
                int n = 0;
                while (n < buf.length) {
                    int k = ch.read(ByteBuffer.wrap(buf, n, buf.length - n));
                    if (k < 0) break;
                    n += k;
                }
                if (n == 0 && off < it.size) throw new IOException("File modificato durante il caricamento");
                Resp pr = null;
                for (int attempt = 0; ; attempt++) {
                    try {
                        pr = request("PUT", server + "/api/uploads/" + uid + "?offset=" + off, token, "application/octet-stream", buf, n);
                        break;
                    } catch (IOException e) {
                        if (attempt >= 4 || e instanceof InterruptedIOException) throw e;
                        try { Thread.sleep(2000L << attempt); } catch (InterruptedException ie) { throw new InterruptedIOException("stop"); }
                    }
                }
                if (pr.code == 409) { off = parse(pr).optLong("offset", off); continue; }
                check(pr);
                JSONObject pj = parse(pr);
                off = pj.optLong("offset", off + n);
                if (pj.optBoolean("done")) return;
            }
        }
    }

    private static void check(Resp r) throws IOException {
        if (r.code == 401) throw new AuthException();
        if (r.code != 200) {
            String m = "Errore del server (" + r.code + ")";
            try { m = new JSONObject(r.body).optString("error", m); } catch (Exception ignored) { }
            if (r.code == 413 || r.code >= 500) throw new StopException(m);
            throw new IOException(m);
        }
    }

    private static JSONObject parse(Resp r) throws IOException {
        try { return new JSONObject(r.body); } catch (Exception e) { throw new IOException("Risposta non valida dal server"); }
    }

    private static Resp request(String method, String url, String token, String ctype, byte[] body, int len) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(20000);
            c.setReadTimeout(90000);
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("Content-Type", ctype);
            c.setRequestProperty("Accept-Encoding", "identity");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(len);
            try (OutputStream out = c.getOutputStream()) { out.write(body, 0, len); }
            Resp r = new Resp();
            r.code = c.getResponseCode();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (in != null) {
                byte[] b = new byte[8192];
                int k;
                while ((k = in.read(b)) != -1) bo.write(b, 0, k);
                in.close();
            }
            r.body = bo.toString("UTF-8");
            return r;
        } finally {
            c.disconnect();
        }
    }
}
