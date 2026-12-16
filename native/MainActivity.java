package it.mycloud.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.webkit.MimeTypeMap;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.lang.ref.WeakReference;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Parte nativa di MyCloud. Tutto passa da qui (e non dal ponte JS di Capacitor, che sulle pagine
 * del server non è affidabile). La pagina usa l'oggetto JS "MyCloudNative":
 *  - tasto indietro (window.__appBack) con doppio tocco per uscire
 *  - download con "Salva con nome", con pausa e ripresa (pause / resume -> window.__dlState), vedi Transfer
 *  - notifica degli upload con Pausa / Riprendi (notifyUpload -> window.__transferCmd)
 *  - tocco sulle notifiche (takeAction -> window.__nativeAction), vedi NotifAction
 *  - notifiche push FCM (pushInit -> window.__pushToken)
 *  - backup automatico foto (backupGet / backupSet / backupStatus / backupNow)
 *  - schermata "Server non raggiungibile" (www/index.html#error)
 *  - menu "Condividi" di Android (shareList / shareDone -> window.__shareArrived), vedi ShareStore
 *  - blocco con impronta (lockSet / lockOff / lockInfo), vedi AppLock
 *  - apertura con altre app (openExternal)
 *  - modifica con altre app e ritorno in MyCloud (openForEdit / editList -> window.__editsCheck), vedi EditStore
 */
public class MainActivity extends BridgeActivity {

    private static class Req {
        String id, url, name, mime; long size;
        boolean edit; long fileId, userId; // solo per l'apertura con permesso di modifica
    }

    private static final String SHARE_PATH = "/__mycloud_share/";
    private static final String EDIT_PATH = "/__mycloud_edit/";
    private volatile String pageOrigin; // server della pagina visualizzata
    private WebView web;
    private AppLock lock;
    private long lastBack = 0;
    private ActivityResultLauncher<Intent> picker;
    private ActivityResultLauncher<String[]> permLauncher;
    private ActivityResultLauncher<String> notifPerm;
    private Req current;
    private final ArrayDeque<Req> queue = new ArrayDeque<>();
    private volatile String pendingAction; // azione di una notifica toccata, in attesa di essere eseguita
    private static volatile WeakReference<MainActivity> self = new WeakReference<>(null);
    private static boolean started; // false solo al primo avvio del processo

    /** Comando dai pulsanti della notifica degli upload. @return false se l'app non è più aperta */
    static boolean transferCommand(String command) {
        MainActivity a = self.get();
        if (a == null || a.isDestroyed()) return false;
        a.js("window.__transferCmd&&window.__transferCmd(" + q(command) + ")");
        return true;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        picker = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), this::onPicked);
        permLauncher = registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> onBackupPermission());
        notifPerm = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> { });
        super.onCreate(savedInstanceState);

        web = getBridge().getWebView();
        self = new WeakReference<>(this);
        if (!started) { started = true; Notifier.clearStale(this); }
        getBridge().setWebViewClient(new ErrorClient(getBridge()));
        web.addJavascriptInterface(new Native(), "MyCloudNative");

        // download "normali" (es. link diretti): stessa finestra Salva con nome
        web.setDownloadListener((url, ua, cd, mime, len) -> {
            Req r = new Req();
            r.id = "n" + System.nanoTime();
            r.url = url; r.mime = mime; r.size = Math.max(len, 0);
            r.name = URLUtil.guessFileName(url, cd, mime);
            enqueue(r);
        });

        lock = new AppLock(this, web, getBridge().getLocalUrl() + "/index.html", this::runPending);
        lock.onCreate();
        // se l'app viene ripristinata dalle recenti, la vecchia condivisione non va ripetuta
        if (savedInstanceState == null) {
            handleShare(getIntent());
            handleNotification(getIntent());
        }

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (lock.locked()) { moveTaskToBack(true); return; }
                web.evaluateJavascript(
                    "(function(){try{return window.__appBack?window.__appBack():false}catch(e){return false}})()",
                    v -> {
                        if ("true".equals(v)) return;            // la pagina ha chiuso qualcosa / è tornata indietro
                        long now = System.currentTimeMillis();
                        if (now - lastBack < 2000) { finish(); return; }
                        lastBack = now;
                        Toast.makeText(MainActivity.this, "Premi di nuovo per uscire", Toast.LENGTH_SHORT).show();
                    });
            }
        });

        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS);
        }
        Backup.apply(this); // ripristina la pianificazione dopo un aggiornamento dell'app
    }

    /* ---------- ciclo di vita ---------- */

    @Override
    public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShare(intent);
        handleNotification(intent);
    }

    @Override
    public void onStart() {
        super.onStart();
        if (lock != null) lock.onStart();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (lock != null) lock.onResume();
        // tornando dall'altra app, la pagina controlla se i documenti sono cambiati (dopo un attimo,
        // per dare il tempo di finire il salvataggio)
        if (web != null) web.postDelayed(() -> js("window.__editsCheck&&window.__editsCheck()"), 1500);
    }

    @Override
    public void onStop() {
        if (lock != null && !isChangingConfigurations()) lock.onStop();
        super.onStop();
    }

    @Override
    public void onDestroy() {
        if (self.get() == this) self = new WeakReference<>(null);
        super.onDestroy();
    }

    /* ---------- tocco su una notifica ---------- */

    private void handleNotification(Intent intent) {
        if (intent == null || intent.getAction() == null || !intent.getAction().startsWith(NotifAction.PREFIX)
                || (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
        pendingAction = intent.getStringExtra(NotifAction.EXTRA);
        intent.setAction(Intent.ACTION_MAIN); // già gestita
        runPending();
    }

    /** Esegue l'azione in attesa. Se l'app è bloccata viene richiamata dopo lo sblocco. */
    private void runPending() {
        String action = pendingAction;
        if (action == null || (lock != null && lock.locked())) return;
        try {
            JSONObject o = new JSONObject(action);
            if ("file".equals(o.optString("type"))) {
                pendingAction = null;
                openDownloaded(o.optString("token"));
                return;
            }
        } catch (Exception e) {
            pendingAction = null;
            return;
        }
        // il resto riguarda la pagina; se non è ancora pronta, lo chiederà lei all'avvio
        js("window.__nativeAction&&window.__nativeAction()");
    }

    private void openDownloaded(String token) {
        String[] f = NotifAction.lookup(this, token);
        if (f == null) { toast("Il file non è più disponibile"); return; }
        Uri uri = Uri.parse(f[0]);
        try (ParcelFileDescriptor test = getContentResolver().openFileDescriptor(uri, "r")) {
            if (test == null) throw new Exception("assente");
        } catch (Exception e) {
            toast("Il file non è più disponibile: forse è stato spostato o eliminato");
            return;
        }
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, f[1]);
            view.setClipData(ClipData.newRawUri("file", uri));
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(view); // se non c'è un'app predefinita, è Android a chiedere con quale aprire
        } catch (Exception e) {
            toast("Nessuna app sul telefono può aprire questo file");
        }
    }

    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }

    /* ---------- menu "Condividi" ---------- */

    private void handleShare(Intent intent) {
        if (!ShareStore.isShare(intent) || (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
        Intent copy = new Intent(intent);
        intent.setAction(Intent.ACTION_MAIN); // già gestito
        Toast.makeText(this, "Preparazione dei file per MyCloud…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int[] r = ShareStore.importIntent(getApplicationContext(), copy);
            runOnUiThread(() -> {
                if (r[1] > 0 || r[0] == 0)
                    Toast.makeText(this, "Non è stato possibile ricevere tutti gli elementi (controlla lo spazio libero sul telefono)", Toast.LENGTH_LONG).show();
                js("window.__shareArrived&&window.__shareArrived()");
            });
        }, "mycloud-share").start();
    }

    /** Fornisce alla pagina i blocchi dei file condivisi: la richiesta non arriva mai al server. */
    private WebResourceResponse shareResponse(Uri u) {
        ShareStore.Chunk chunk = null;
        try {
            chunk = ShareStore.open(this, u.getPath().substring(SHARE_PATH.length()),
                    Long.parseLong(u.getQueryParameter("off")), Long.parseLong(u.getQueryParameter("len")));
        } catch (Exception ignored) { }
        return chunkResponse(chunk);
    }

    private static String originOf(String url) {
        if (url == null) return null;
        Uri u = Uri.parse(url);
        return u.getScheme() == null || u.getAuthority() == null ? null : u.getScheme() + "://" + u.getAuthority();
    }

    /** Fornisce alla pagina la copia modificata da caricare: la richiesta non arriva mai al server. */
    private WebResourceResponse editResponse(Uri u) {
        ShareStore.Chunk chunk = null;
        try {
            chunk = EditStore.open(this, u.getPath().substring(EDIT_PATH.length()), originOf(u.toString()),
                    Long.parseLong(u.getQueryParameter("off")), Long.parseLong(u.getQueryParameter("len")));
        } catch (Exception ignored) { }
        return chunkResponse(chunk);
    }

    private static WebResourceResponse chunkResponse(ShareStore.Chunk chunk) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        if (chunk == null)
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, new ByteArrayInputStream(new byte[0]));
        headers.put("Content-Length", String.valueOf(chunk.size));
        return new WebResourceResponse("application/octet-stream", null, 200, "OK", headers, chunk.stream);
    }

    /* ---------- apertura con altre app ---------- */

    private static String safeName(String name) {
        String n = name == null ? "" : name.replaceAll("[\\\\/\\x00-\\x1f]", "_").trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) return "file";
        // nomi troppo lunghi: si conserva l'estensione
        if (n.length() > 80) {
            int dot = n.lastIndexOf('.');
            String ext = dot > 0 && n.length() - dot <= 12 ? n.substring(dot) : "";
            n = n.substring(0, 80 - ext.length()) + ext;
        }
        return n;
    }

    private static String mimeFor(String name, String fallback) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        // Word ed Excel: tipo dichiarato qui, senza dipendere dall'elenco presente sul telefono
        switch (ext) {
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "doc": return "application/msword";
            case "xls": return "application/vnd.ms-excel";
            default: break;
        }
        String byExt = dot < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (byExt != null) return byExt;
        return fallback == null || fallback.isEmpty() || "application/octet-stream".equals(fallback) ? "*/*" : fallback;
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private void openExternalFile(Req r) {
        // il download usa l'accesso dell'utente: è ammesso solo dal server aperto nell'app
        Uri page = Uri.parse(String.valueOf(web.getUrl())), target = Uri.parse(r.url);
        String scheme = target.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme)) || target.getAuthority() == null
                || !target.getAuthority().equals(page.getAuthority())) {
            done(r, false, "Indirizzo non valido");
            return;
        }
        Transfer t = Transfer.create(r.id);
        new Thread(() -> fetchAndOpen(r, t), "mycloud-open").start();
    }

    private void fetchAndOpen(Req r, Transfer t) {
        File root = new File(getCacheDir(), "open");
        File[] old = root.listFiles();
        if (old != null) for (File f : old) if (System.currentTimeMillis() - f.lastModified() > 24L * 60 * 60 * 1000) deleteTree(f);
        File folder = new File(root, UUID.randomUUID().toString());
        File file = new File(folder, safeName(r.name));
        if (r.edit) {
            EditStore.cleanup(this);
            // modifiche in sospeso: si riapre la copia del telefono, senza scaricare di nuovo
            File pending = EditStore.pending(this, originOf(r.url), r.userId, r.fileId);
            if (pending != null) { runOnUiThread(() -> view(r, pending, true)); return; }
        }
        String version;
        try {
            if (!folder.mkdirs()) throw new Exception("Spazio temporaneo non disponibile");
            t.listen(pageListener(r));
            version = t.fetch(r.url, file, r.size, true, false);
        } catch (Transfer.Cancelled e) {
            deleteTree(folder);
            done(r, false, null);
            return;
        } catch (Exception e) {
            deleteTree(folder);
            done(r, false, e.getMessage() == null ? "Errore nel download" : e.getMessage());
            return;
        }
        t.finish();
        if (t.isCancelled()) { deleteTree(folder); done(r, false, null); return; }
        File ready = file;
        boolean writable = false;
        if (r.edit) {
            if (version == null) { // server non aggiornato: non si può garantire un ritorno sicuro
                deleteTree(folder);
                done(r, false, "Per modificare i file aggiorna anche il server di MyCloud");
                return;
            }
            try {
                ready = EditStore.commit(this, file, file.getName(), r.mime, originOf(r.url), r.userId, r.fileId, version);
                writable = true;
                deleteTree(folder);
            } catch (Exception e) {
                deleteTree(folder);
                done(r, false, "Impossibile preparare il documento sul telefono");
                return;
            }
        }
        File target = ready;
        boolean canWrite = writable;
        runOnUiThread(() -> view(r, target, canWrite));
    }

    private void view(Req r, File file, boolean writable) {
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, mimeFor(file.getName(), r.mime));
            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | (writable ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
            view.setClipData(ClipData.newRawUri(file.getName(), uri));
            view.addFlags(flags);
            Intent chooser = Intent.createChooser(view, "Apri con");
            chooser.addFlags(flags);
            startActivity(chooser);
            done(r, true, null);
        } catch (Exception e) {
            done(r, false, "Nessuna app è riuscita ad aprire il file");
        }
    }

    /* ---------- interfaccia JS ---------- */

    private class Native {
        @JavascriptInterface
        public void save(String id, String url, String name, String mime, double size) {
            Req r = new Req();
            r.id = id; r.url = url; r.name = name; r.mime = mime; r.size = (long) size;
            runOnUiThread(() -> enqueue(r));
        }

        @JavascriptInterface
        public void openExternal(String id, String url, String name, String mime, double size) {
            Req r = new Req();
            r.id = id; r.url = url; r.name = name; r.mime = mime; r.size = (long) size;
            runOnUiThread(() -> openExternalFile(r));
        }

        @JavascriptInterface
        public void openForEdit(String id, String url, String name, String mime, double size, double fileId, double userId) {
            Req r = new Req();
            r.id = id; r.url = url; r.name = name; r.mime = mime; r.size = (long) size;
            r.edit = true; r.fileId = (long) fileId; r.userId = (long) userId;
            runOnUiThread(() -> openExternalFile(r));
        }

        @JavascriptInterface
        public String editList(double userId) { return EditStore.listJson(MainActivity.this, pageOrigin, userId); }

        @JavascriptInterface
        public String editSnapshot(String sid) { return EditStore.snapshot(MainActivity.this, sid); }

        @JavascriptInterface
        public void editSynced(String sid, String sha, String base) { EditStore.synced(MainActivity.this, sid, sha, base); }

        @JavascriptInterface
        public void editDiscard(String sid) { EditStore.discard(MainActivity.this, sid); }

        @JavascriptInterface
        public String shareList() { return ShareStore.listJson(MainActivity.this); }

        @JavascriptInterface
        public void shareDone(String id) { ShareStore.remove(MainActivity.this, id); }

        @JavascriptInterface
        public void lockSet(boolean remember) { lock.setRemember(remember); }

        @JavascriptInterface
        public void lockOff(boolean off) { lock.setOff(off); }

        @JavascriptInterface
        public String lockInfo() { return lock.infoJson(); }

        @JavascriptInterface
        public void cancel(String id) {
            Transfer t = Transfer.get(id);
            if (t != null) t.cancel();
        }

        @JavascriptInterface
        public void pause(String id) {
            Transfer t = Transfer.get(id);
            if (t != null) t.pause();
        }

        @JavascriptInterface
        public void resume(String id) {
            Transfer t = Transfer.get(id);
            if (t != null) t.resume();
        }

        /** Notifica unica degli upload. state: "running", "paused", "error", "done" oppure "none". */
        @JavascriptInterface
        public void notifyUpload(String state, String title, String text, double loaded, double total) {
            int nid = Notifier.idFor("up");
            if ("none".equals(state)) Notifier.cancel(MainActivity.this, nid);
            else if ("done".equals(state)) Notifier.done(MainActivity.this, nid, title, text, NotifAction.transfers());
            else Notifier.transfer(MainActivity.this, nid, state, title, text, (long) loaded, (long) total,
                    TransferReceiver.UPLOADS, false);
        }

        /** L'azione della notifica toccata, una sola volta; vuota se non ce n'è o se l'app è bloccata. */
        @JavascriptInterface
        public String takeAction() {
            String a = pendingAction;
            if (a == null || lock.locked()) return "";
            pendingAction = null;
            return a;
        }

        @JavascriptInterface
        public void lockTheme(boolean dark) { lock.setDark(dark); }

        @JavascriptInterface
        public String deviceName() {
            String m = Build.MODEL == null ? "" : Build.MODEL.trim();
            String b = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
            if (m.isEmpty()) return "Telefono Android";
            return m.toLowerCase().startsWith(b.toLowerCase()) || b.isEmpty() ? m : (b.substring(0, 1).toUpperCase() + b.substring(1) + " " + m);
        }

        @JavascriptInterface
        public void notifyProgress(String key, String title, String text, double loaded, double total) {
            Notifier.progress(MainActivity.this, Notifier.idFor(key), title, text, (long) loaded, (long) total, NotifAction.transfers());
        }

        @JavascriptInterface
        public void notifyDone(String key, String title, String text) {
            Notifier.done(MainActivity.this, Notifier.idFor(key), title, text, NotifAction.transfers());
        }

        @JavascriptInterface
        public void pushInit() { runOnUiThread(MainActivity.this::startPush); }

        @JavascriptInterface
        public String backupGet() { return Backup.getJson(MainActivity.this); }

        @JavascriptInterface
        public String backupStatus() { return Backup.statusJson(MainActivity.this); }

        /** @return "ok", oppure "perm" se sta chiedendo il permesso (esito in window.__backupPerm) */
        @JavascriptInterface
        public String backupSet(String json) {
            Backup.update(MainActivity.this, json);
            if (!Backup.prefs(MainActivity.this).getBoolean("enabled", false)) { Backup.apply(MainActivity.this); return "ok"; }
            String[] need = Backup.missingPermissions(MainActivity.this);
            if (need.length > 0) { runOnUiThread(() -> permLauncher.launch(need)); return "perm"; }
            Backup.apply(MainActivity.this);
            return "ok";
        }

        @JavascriptInterface
        public void backupNow() { Backup.runNow(MainActivity.this); }
    }

    private void onBackupPermission() {
        boolean ok = Backup.missingPermissions(this).length == 0;
        if (ok) Backup.apply(this);
        else Backup.prefs(this).edit().putBoolean("enabled", false).apply();
        js("window.__backupPerm&&window.__backupPerm(" + ok + ")");
    }

    /* ---------- notifiche push (FCM) ---------- */

    private void startPush() {
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(t -> {
                if (t.isSuccessful() && t.getResult() != null)
                    js("window.__pushToken&&window.__pushToken(" + q(t.getResult()) + ")");
            });
        } catch (Throwable ignored) {
            // Firebase non configurato (manca google-services.json): resta il polling normale
        }
    }

    /* ---------- schermata "Server non raggiungibile" ---------- */

    private class ErrorClient extends BridgeWebViewClient {
        ErrorClient(Bridge bridge) { super(bridge); }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            if (u.getPath() != null && u.getPath().startsWith(SHARE_PATH)) return shareResponse(u);
            if (u.getPath() != null && u.getPath().startsWith(EDIT_PATH)) return editResponse(u);
            return super.shouldInterceptRequest(view, request);
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            pageOrigin = originOf(url);
            super.onPageStarted(view, url, favicon);
        }

        @Override
        public void onPageCommitVisible(WebView view, String url) {
            super.onPageCommitVisible(view, url);
            if (lock != null) lock.onPageVisible();
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            super.onReceivedError(view, request, error);
            if (request.isForMainFrame()) showOffline(view, request.getUrl().toString());
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse resp) {
            super.onReceivedHttpError(view, request, resp);
            int c = resp.getStatusCode();
            if (request.isForMainFrame() && (c == 502 || c == 503 || c == 504)) showOffline(view, request.getUrl().toString());
        }
    }

    private void showOffline(WebView v, String failedUrl) {
        String local = getBridge().getLocalUrl();
        if (failedUrl.startsWith(local)) return;
        v.loadUrl(local + "/index.html#error-" + System.currentTimeMillis());
    }

    /* ---------- download ---------- */

    private void enqueue(Req r) {
        Transfer.create(r.id).listen(pageListener(r)); // pausa e ripresa valgono anche mentre aspetta
        if (current != null) { queue.add(r); return; }
        launch(r);
    }

    private void launch(Req r) {
        current = r;
        Transfer t = Transfer.get(r.id);
        if (t == null || t.isCancelled()) { // annullato mentre aspettava il suo turno
            done(r, false, null);
            next();
            return;
        }
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(r.mime == null || r.mime.isEmpty() ? "application/octet-stream" : r.mime);
        i.putExtra(Intent.EXTRA_TITLE, r.name == null ? "download" : r.name);
        try {
            picker.launch(i);
        } catch (Exception e) {
            done(r, false, "Impossibile aprire la selezione della cartella");
            next();
        }
    }

    private void next() {
        current = null;
        Req n = queue.poll();
        if (n != null) launch(n);
    }

    private void onPicked(ActivityResult result) {
        Req r = current;
        if (r == null) return;
        Uri uri = (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) ? result.getData().getData() : null;
        Transfer t = Transfer.get(r.id);
        if (uri == null || t == null || t.isCancelled()) {
            if (uri != null) deleteQuietly(uri);
            done(r, false, null);
        } else {
            new Thread(() -> download(r, uri, t), "mycloud-save").start();
        }
        next();
    }

    /** Avanzamento e stato di un download, riportati alla riga corrispondente della pagina. */
    private Transfer.Listener pageListener(Req r) {
        return new Transfer.Listener() {
            @Override
            public void progress(long loaded, long total) { MainActivity.this.progress(r.id, loaded, total); }

            @Override
            public void state(String state, String message) {
                js("window.__dlState&&window.__dlState(" + q(r.id) + "," + q(state) + "," + (message == null ? "null" : q(message)) + ")");
            }
        };
    }

    private void downloadNotification(Transfer t, int nid, String label) {
        synchronized (t) { // lo stato non può cambiare mentre si aggiorna la notifica
            if (t.isCancelled() || t.isFinished()) return;
            String state = t.isFailed() ? "error" : t.isPaused() ? "paused" : "running";
            String title = t.isFailed() ? "Download bloccato" : t.isPaused() ? "Download in pausa" : "Download in corso";
            Notifier.transfer(this, nid, state, title, label, t.loaded, t.total, t.id, true);
        }
    }

    private void download(Req r, Uri uri, Transfer t) {
        String label = r.name == null ? "file" : r.name;
        int nid = Notifier.idFor(r.id);
        // si scarica in un file temporaneo (così si può riprendere) e alla fine lo si copia nella posizione scelta
        File dir = new File(getCacheDir(), "dl");
        File part = new File(dir, UUID.randomUUID() + ".part");
        Transfer.PARTS.add(part.getName());
        Transfer.Listener page = pageListener(r);
        t.listen(new Transfer.Listener() {
            @Override
            public void progress(long loaded, long total) {
                page.progress(loaded, total);
                if (shouldNotify(r.id, System.currentTimeMillis())) downloadNotification(t, nid, label);
            }

            @Override
            public void state(String state, String message) {
                page.state(state, message);
                if (!"retry".equals(state)) downloadNotification(t, nid, label);
            }
        });
        try {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File[] old = dir.listFiles();
            if (old != null) for (File f : old)
                if (!Transfer.PARTS.contains(f.getName())) deleteTree(f); // resti di una sessione interrotta
            downloadNotification(t, nid, label);
            boolean resumable = r.url.matches(".*/download(\\?.*)?");
            t.fetch(r.url, part, r.size, resumable, true);
            t.finish();
            Notifier.progress(this, nid, "Salvataggio in corso", label, 0, 0, NotifAction.transfers());
            try (InputStream in = new FileInputStream(part); OutputStream out = getContentResolver().openOutputStream(uri, "w")) {
                if (out == null) throw new Exception("Impossibile scrivere il file");
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                out.flush();
            }
            progress(r.id, part.length(), part.length());
            try { // serve per aprire il file dalla notifica anche dopo la chiusura dell'app
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            Notifier.cancel(this, nid);
            Notifier.done(this, nid, "Download completato", label + " · tocca per aprire",
                    NotifAction.file(this, uri, mimeFor(label, r.mime)));
            done(r, true, null);
        } catch (Transfer.Cancelled e) {
            deleteQuietly(uri);
            Notifier.cancel(this, nid);
            done(r, false, null);
        } catch (Exception e) {
            t.finish();
            deleteQuietly(uri);
            String why = e.getMessage() == null ? "Errore nel download" : e.getMessage();
            Notifier.cancel(this, nid);
            Notifier.done(this, nid, "Download non riuscito", label + ": " + why, NotifAction.transfers());
            done(r, false, why);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            Transfer.PARTS.remove(part.getName());
        }
    }

    private final Map<String, Long> notifTimes = new ConcurrentHashMap<>();
    private boolean shouldNotify(String id, long now) {
        Long prev = notifTimes.get(id);
        if (prev != null && now - prev < 1000) return false;
        notifTimes.put(id, now);
        return true;
    }

    private void progress(String id, long loaded, long total) {
        js("window.__dlProgress&&window.__dlProgress(" + q(id) + "," + loaded + "," + total + ")");
    }

    private void done(Req r, boolean saved, String err) {
        Transfer.remove(r.id);
        notifTimes.remove(r.id);
        js("window.__dlDone&&window.__dlDone(" + q(r.id) + "," + saved + "," + (err == null ? "null" : q(err)) + ")");
    }

    private void js(String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    private static String q(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").replace("\r", " ") + "'";
    }

    private void deleteQuietly(Uri uri) {
        try { DocumentsContract.deleteDocument(getContentResolver(), uri); } catch (Exception ignored) { }
    }
}
