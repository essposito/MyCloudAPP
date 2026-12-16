package it.mycloud.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipFile;

/**
 * Copie dei documenti aperti in altre app con permesso di modifica.
 * Per ogni copia: edit/<sid>/<nome file> (il documento) ed edit/<sid>.json (informazioni).
 * "hash" è l'impronta dell'ultima versione allineata con il server: se il documento è diverso,
 * ci sono modifiche da caricare. Una copia con modifiche non viene MAI eliminata o sovrascritta
 * automaticamente. Sta nella memoria privata dell'app, non nella cache che Android può svuotare.
 */
final class EditStore {

    private static final long KEEP_CLEAN_MS = 7L * 24 * 60 * 60 * 1000;

    static File root(Context c) {
        File d = new File(c.getFilesDir(), "edit");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[0-9a-f\\-]{36}");
    }

    private static File metaFile(Context c, String sid) { return new File(root(c), sid + ".json"); }

    private static File snapFile(Context c, String sid) { return new File(root(c), sid + ".snap"); }

    static String newId() { return UUID.randomUUID().toString(); }

    static File document(Context c, String sid, String name) { return new File(new File(root(c), sid), name); }

    private static JSONObject read(Context c, String sid) {
        if (!validId(sid)) return null;
        try (InputStream in = new FileInputStream(metaFile(c, sid));
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static void write(Context c, JSONObject meta) throws Exception {
        String sid = meta.getString("id");
        File tmp = new File(root(c), sid + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(meta.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(metaFile(c, sid))) throw new IOException("salvataggio non riuscito");
    }

    /** Impronta SHA-256; se "copy" non è null, nello stesso passaggio ne scrive una copia identica. */
    private static String hash(File file, File copy) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file); OutputStream out = copy == null ? null : new FileOutputStream(copy)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
                if (out != null) out.write(buf, 0, n);
            }
        }
        StringBuilder s = new StringBuilder();
        for (byte b : md.digest()) s.append(String.format("%02x", b & 0xff));
        return s.toString();
    }

    /** @return l'impronta attuale se il documento è stato modificato, altrimenti null */
    private static String changedHash(Context c, JSONObject m) {
        File doc = document(c, m.optString("id"), m.optString("name"));
        // un file vuoto di solito significa che l'altra app lo sta ancora scrivendo
        if (!doc.isFile() || (doc.length() == 0 && m.optLong("size") > 0)) return null;
        try {
            String h = hash(doc, null);
            return h.equals(m.optString("hash")) ? null : h;
        } catch (Exception e) {
            return null;
        }
    }

    private static List<JSONObject> sessions(Context c, String origin, double userId) {
        List<JSONObject> out = new ArrayList<>();
        File[] files = root(c).listFiles();
        if (files == null) return out;
        for (File f : files) {
            if (!f.getName().endsWith(".json")) continue;
            JSONObject m = read(c, f.getName().substring(0, f.getName().length() - 5));
            if (m != null && origin != null && origin.equals(m.optString("origin")) && m.optLong("userId") == (long) userId) out.add(m);
        }
        return out;
    }

    /** Copie con modifiche non ancora caricate, per l'utente e il server indicati. */
    static synchronized String listJson(Context c, String origin, double userId) {
        JSONArray out = new JSONArray();
        for (JSONObject m : sessions(c, origin, userId)) {
            String h = changedHash(c, m);
            if (h == null) continue;
            try {
                out.put(new JSONObject().put("id", m.getString("id")).put("fileId", m.getLong("fileId"))
                        .put("name", m.getString("name")).put("base", m.getString("base")).put("stamp", h));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    /** La copia da riaprire così com'è, se per questo file ci sono modifiche in sospeso. */
    static synchronized File pending(Context c, String origin, long userId, long fileId) {
        for (JSONObject m : sessions(c, origin, userId))
            if (m.optLong("fileId") == fileId && changedHash(c, m) != null) return document(c, m.optString("id"), m.optString("name"));
        return null;
    }

    /**
     * Registra un documento appena scaricato (in "part"). Una copia già esistente e senza modifiche
     * viene riutilizzata: l'altra app potrebbe averla ancora aperta.
     * @return il documento da aprire
     */
    static synchronized File commit(Context c, File part, String name, String mime, String origin,
                                    long userId, long fileId, String base) throws Exception {
        File changed = pending(c, origin, userId, fileId);
        if (changed != null) return changed;
        String sid = null;
        for (JSONObject m : sessions(c, origin, userId))
            if (m.optLong("fileId") == fileId && name.equals(m.optString("name"))) sid = m.optString("id");
        if (sid == null) sid = newId();
        File doc = document(c, sid, name);
        File folder = doc.getParentFile();
        if (folder == null || (!folder.isDirectory() && !folder.mkdirs())) throw new IOException("Memoria non disponibile");
        String h = hash(part, null);
        long size = part.length();
        if (!part.renameTo(doc)) throw new IOException("Impossibile preparare il documento");
        write(c, new JSONObject().put("id", sid).put("fileId", fileId).put("userId", userId).put("origin", origin)
                .put("name", name).put("mime", mime == null ? "" : mime).put("base", base)
                .put("hash", h).put("size", size).put("time", System.currentTimeMillis()));
        return doc;
    }

    /** Copia stabile del documento, da caricare. @return { sha, size } oppure { error } */
    static synchronized String snapshot(Context c, String sid) {
        try {
            JSONObject m = read(c, sid);
            if (m == null) return new JSONObject().put("error", "Copia non trovata").toString();
            File snap = snapFile(c, sid);
            String sha = hash(document(c, sid, m.getString("name")), snap);
            // i formati moderni di Office sono archivi: se non si aprono, il salvataggio è incompleto
            if (m.getString("name").toLowerCase().matches(".*\\.(docx|xlsx|pptx|odt|ods|odp)$")) {
                try (ZipFile zip = new ZipFile(snap)) {
                    if (zip.size() == 0) throw new IOException("vuoto");
                } catch (IOException e) {
                    return new JSONObject().put("error", "Il documento sembra incompleto: chiudilo nell'altra app e riprova").toString();
                }
            }
            return new JSONObject().put("sha", sha).put("size", snap.length()).toString();
        } catch (Exception e) {
            return "{\"error\":\"Impossibile leggere la copia modificata\"}";
        }
    }

    static synchronized void synced(Context c, String sid, String sha, String base) {
        try {
            JSONObject m = read(c, sid);
            if (m == null) return;
            long size = snapFile(c, sid).length();
            write(c, m.put("hash", sha).put("base", base).put("size", size).put("time", System.currentTimeMillis()));
            //noinspection ResultOfMethodCallIgnored
            snapFile(c, sid).delete();
        } catch (Exception ignored) {
            // se non si riesce a registrare, al prossimo controllo verrà richiesto di nuovo
        }
    }

    static synchronized void discard(Context c, String sid) {
        if (!validId(sid)) return;
        //noinspection ResultOfMethodCallIgnored
        metaFile(c, sid).delete();
        //noinspection ResultOfMethodCallIgnored
        snapFile(c, sid).delete();
        deleteTree(new File(root(c), sid));
    }

    /** Elimina dopo 7 giorni le sole copie senza modifiche. */
    static synchronized void cleanup(Context c) {
        File[] files = root(c).listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.getName().endsWith(".json")) continue;
            String sid = f.getName().substring(0, f.getName().length() - 5);
            JSONObject m = read(c, sid);
            if (m == null || System.currentTimeMillis() - m.optLong("time") < KEEP_CLEAN_MS) continue;
            File doc = document(c, sid, m.optString("name"));
            try {
                if (!doc.isFile() || hash(doc, null).equals(m.optString("hash"))) discard(c, sid);
            } catch (Exception ignored) { }
        }
    }

    /** Un blocco della copia da caricare, solo per il server da cui proviene il documento. */
    static ShareStore.Chunk open(Context c, String sid, String origin, long off, long len) {
        JSONObject m = read(c, sid);
        if (m == null || origin == null || !origin.equals(m.optString("origin"))) return null;
        return ShareStore.chunk(snapFile(c, sid), off, len);
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private EditStore() { }
}
