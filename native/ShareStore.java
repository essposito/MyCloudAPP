package it.mycloud.app;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Parcelable;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * File ricevuti dal menu "Condividi". Vengono copiati subito (il permesso di lettura concesso
 * dall'altra app è temporaneo) e restano in attesa finché la pagina non li ha caricati.
 * Ogni elemento è composto da <id>.bin (contenuto) e <id>.json (informazioni, scritto per ultimo).
 */
final class ShareStore {

    private static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;

    static File dir(Context c) {
        File d = new File(c.getNoBackupFilesDir(), "shared");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    static boolean isShare(Intent i) {
        return i != null && (Intent.ACTION_SEND.equals(i.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(i.getAction()));
    }

    /** Da chiamare fuori dal thread principale. @return { elementi ricevuti, elementi non riusciti } */
    @SuppressWarnings("deprecation")
    static int[] importIntent(Context c, Intent i) {
        Set<Uri> uris = new LinkedHashSet<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            ArrayList<Parcelable> list = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) for (Parcelable p : list) if (p instanceof Uri) uris.add((Uri) p);
        } else {
            Parcelable p = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (p instanceof Uri) uris.add((Uri) p);
        }
        if (uris.isEmpty() && i.getClipData() != null) {
            for (int k = 0; k < i.getClipData().getItemCount(); k++) {
                Uri u = i.getClipData().getItemAt(k).getUri();
                if (u != null) uris.add(u);
            }
        }
        int ok = 0, failed = 0;
        for (Uri u : uris) {
            // solo "content://" di altre app: mai percorsi locali o file privati di MyCloud
            String auth = u.getAuthority();
            if (!"content".equals(u.getScheme()) || auth == null || auth.contains(c.getPackageName())) { failed++; continue; }
            try (InputStream in = c.getContentResolver().openInputStream(u)) {
                if (in == null) throw new IOException("file non leggibile");
                String mime = c.getContentResolver().getType(u);
                add(c, in, displayName(c, u, mime), mime);
                ok++;
            } catch (Exception e) {
                failed++;
            }
        }
        if (uris.isEmpty()) { // solo testo o un link: diventa un file .txt
            CharSequence text = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null && text.length() > 0) {
                String name = "Testo condiviso " + new SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ITALY).format(new Date()) + ".txt";
                try (InputStream in = new java.io.ByteArrayInputStream(text.toString().getBytes(StandardCharsets.UTF_8))) {
                    add(c, in, name, "text/plain");
                    ok++;
                } catch (Exception e) {
                    failed++;
                }
            }
        }
        return new int[]{ok, failed};
    }

    private static String displayName(Context c, Uri u, String mime) {
        String name = null;
        try (Cursor cur = c.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) name = cur.getString(0);
        } catch (Exception ignored) { }
        if (name == null || name.trim().isEmpty()) {
            String ext = mime == null ? null : android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            name = "File condiviso " + System.currentTimeMillis() + (ext == null ? "" : "." + ext);
        }
        return name;
    }

    private static void add(Context c, InputStream in, String name, String mime) throws Exception {
        String id = UUID.randomUUID().toString();
        File bin = new File(dir(c), id + ".bin"), tmp = new File(dir(c), id + ".tmp"), meta = new File(dir(c), id + ".json");
        try {
            try (OutputStream out = new FileOutputStream(bin)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("mime", mime == null ? "application/octet-stream" : mime);
            o.put("size", bin.length());
            o.put("time", System.currentTimeMillis());
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(meta)) throw new IOException("salvataggio non riuscito");
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            bin.delete();
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
    }

    static String listJson(Context c) {
        JSONArray out = new JSONArray();
        File[] files = dir(c).listFiles();
        if (files == null) return out.toString();
        long now = System.currentTimeMillis();
        for (File f : files) {
            // dopo 7 giorni le copie temporanee vengono eliminate
            if (now - f.lastModified() > KEEP_MS) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                continue;
            }
            if (!f.getName().endsWith(".json")) continue;
            try {
                out.put(new JSONObject(readText(f)));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    private static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f); java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[0-9a-f\\-]{36}");
    }

    static void remove(Context c, String id) {
        if (!validId(id)) return;
        //noinspection ResultOfMethodCallIgnored
        new File(dir(c), id + ".json").delete();
        //noinspection ResultOfMethodCallIgnored
        new File(dir(c), id + ".bin").delete();
    }

    static void clear(Context c) {
        File[] files = dir(c).listFiles();
        if (files != null) for (File f : files) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    /** Un blocco del file, per il caricamento. @return null se non esiste o la richiesta non è valida */
    static Chunk open(Context c, String id, long off, long len) {
        return validId(id) ? chunk(new File(dir(c), id + ".bin"), off, len) : null;
    }

    static Chunk chunk(File bin, long off, long len) {
        if (off < 0 || len < 0 || !bin.isFile() || off > bin.length()) return null;
        try {
            FileInputStream in = new FileInputStream(bin);
            in.getChannel().position(off);
            long size = Math.min(len, bin.length() - off);
            return new Chunk(new Limited(in, size), size);
        } catch (IOException e) {
            return null;
        }
    }

    static final class Chunk {
        final InputStream stream;
        final long size;
        Chunk(InputStream stream, long size) { this.stream = stream; this.size = size; }
    }

    private static final class Limited extends FilterInputStream {
        private long left;
        Limited(InputStream in, long left) { super(in); this.left = left; }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = super.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(super.available(), left);
        }
    }

    private ShareStore() { }
}
