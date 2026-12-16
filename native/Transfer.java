package it.mycloud.app;

import android.webkit.CookieManager;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Un download che si può mettere in pausa, riprendere e annullare.
 * I file singoli ripartono dal punto raggiunto (richiesta Range), dopo aver controllato che sul server
 * non siano cambiati. Gli archivi ZIP, creati al momento, dopo un'interruzione ricominciano da capo.
 * Se la connessione cade, dopo 3 tentativi automatici il download resta fermo in attesa di "Riprendi".
 */
final class Transfer {

    interface Listener {
        void progress(long loaded, long total);
        /** state: "running", "paused", "retry" oppure "error" (fermo, si può riprendere) */
        void state(String state, String message);
    }

    static final class Cancelled extends Exception { }

    /** Errore che riprovare non risolverebbe (file non più disponibile, spazio esaurito…). */
    private static final class Fatal extends Exception { Fatal(String m) { super(m); } }

    private static final Map<String, Transfer> ALL = new ConcurrentHashMap<>();
    /** File temporanei in uso: non vanno eliminati dalla pulizia. */
    static final Set<String> PARTS = Collections.newSetFromMap(new ConcurrentHashMap<>());

    final String id;
    private boolean paused, failed, cancelled, finished, interrupted, resumable;
    private HttpURLConnection connection;
    private volatile Listener listener;
    volatile long loaded, total;

    private Transfer(String id) { this.id = id; }

    static Transfer create(String id) {
        Transfer t = new Transfer(id);
        ALL.put(id, t);
        return t;
    }

    static Transfer get(String id) { return id == null ? null : ALL.get(id); }

    static void remove(String id) { ALL.remove(id); }

    void listen(Listener l) { listener = l; }

    synchronized boolean isPaused() { return paused; }

    synchronized boolean isFailed() { return failed; }

    synchronized boolean isCancelled() { return cancelled; }

    synchronized boolean isFinished() { return finished; }

    /** Download completo: da qui in poi pausa e ripresa non hanno più effetto. */
    synchronized void finish() { finished = true; paused = false; failed = false; }

    void pause() {
        synchronized (this) {
            if (cancelled || finished || paused) return;
            paused = true;
            // chiudendo la connessione la pausa è immediata anche se il trasferimento è bloccato
            if (resumable) interrupt();
        }
        emit("paused", null);
    }

    void resume() {
        synchronized (this) {
            if (cancelled || finished || !paused) return;
            paused = false;
            failed = false;
            notifyAll();
        }
        emit("running", null);
    }

    synchronized void cancel() {
        if (cancelled || finished) return;
        cancelled = true;
        interrupt();
        notifyAll();
    }

    private synchronized void interrupt() {
        HttpURLConnection c = connection;
        if (c == null) return;
        interrupted = true;
        new Thread(c::disconnect, "mycloud-stop").start(); // la rete non si tocca dal thread dell'interfaccia
    }

    private void emit(String state, String message) {
        Listener l = listener;
        if (l != null) l.state(state, message);
    }

    /** Attende finché il download è in pausa. */
    synchronized void await() throws Cancelled, InterruptedException {
        while (paused && !cancelled) wait();
        if (cancelled) throw new Cancelled();
    }

    private synchronized void delay(long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms, left = ms;
        while (!cancelled && !paused && left > 0) {
            wait(left);
            left = end - System.currentTimeMillis();
        }
    }

    /** Scarica in "part". @return la versione del file sul server (intestazione X-Updated-At), se presente */
    String fetch(String url, File part, long expected, boolean canResume, boolean redirects) throws Exception {
        synchronized (this) { resumable = canResume; }
        long got = 0;
        String version = null;
        int fails = 0;
        while (true) {
            await();
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(45000);
                c.setInstanceFollowRedirects(redirects);
                c.setRequestProperty("Accept-Encoding", "identity");
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) c.setRequestProperty("Cookie", cookie);
                if (got > 0) c.setRequestProperty("Range", "bytes=" + got + "-");
                synchronized (this) {
                    if (cancelled) throw new Cancelled();
                    if (paused && canResume) continue;
                    connection = c;
                    interrupted = false;
                }
                int code = c.getResponseCode();
                if (code == 416 && got > 0) { got = 0; continue; }
                if (code != 200 && !(code == 206 && got > 0)) {
                    String m = "Errore del server (" + code + ")";
                    if (code < 500 && code != 408 && code != 429) throw new Fatal(m);
                    throw new IOException(m);
                }
                String v = c.getHeaderField("X-Updated-At");
                if (got > 0 && (code != 206 || !Objects.equals(v, version))) { // file cambiato: si ricomincia
                    got = 0;
                    if (code == 206) continue;
                }
                version = v;
                long length = c.getContentLengthLong(), all = length >= 0 ? got + length : 0;
                if (all <= 0) {
                    try { all = Long.parseLong(c.getHeaderField("X-Total-Size")); } catch (Exception ignored) { }
                }
                if (all <= 0) all = expected;
                File folder = part.getParentFile();
                if (folder != null && length > folder.getUsableSpace()) throw new Fatal("Spazio insufficiente sul telefono");
                long read = 0, last = 0;
                try (InputStream in = c.getInputStream(); RandomAccessFile out = new RandomAccessFile(part, "rw")) {
                    out.setLength(got);
                    out.seek(got);
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (isCancelled()) throw new Cancelled();
                        out.write(buf, 0, n);
                        got += n;
                        read += n;
                        fails = 0;
                        loaded = got;
                        total = Math.max(all, got);
                        long now = System.currentTimeMillis();
                        if (now - last > 250 && !isPaused()) {
                            last = now;
                            Listener l = listener;
                            if (l != null) l.progress(loaded, total);
                        }
                        if (isPaused()) {
                            if (canResume) break;
                            await(); // archivio ZIP: la connessione resta aperta
                        }
                    }
                }
                if (isCancelled()) throw new Cancelled();
                synchronized (this) { if (interrupted || (paused && canResume)) continue; }
                if (length >= 0 && read < length) throw new IOException("Download incompleto");
                return version;
            } catch (Fatal e) {
                throw new Exception(e.getMessage());
            } catch (IOException e) {
                if (isCancelled()) throw new Cancelled();
                if (!canResume) got = 0;
                synchronized (this) { if (interrupted || paused && canResume) continue; } // interrotto dalla pausa
                if (part.getParentFile() != null && part.getParentFile().getUsableSpace() < 1024 * 1024)
                    throw new Exception("Spazio insufficiente sul telefono");
                if (++fails <= 3) {
                    emit("retry", "Connessione instabile: nuovo tentativo in corso… (" + fails + "/3)");
                    delay(2000L * fails);
                } else {
                    fails = 0;
                    synchronized (this) { paused = true; failed = true; }
                    emit("error", canResume ? "Download bloccato: connessione interrotta"
                            : "Download bloccato: l'archivio ricomincerà da capo");
                }
            } finally {
                synchronized (this) { connection = null; }
                if (c != null) c.disconnect();
            }
        }
    }
}
