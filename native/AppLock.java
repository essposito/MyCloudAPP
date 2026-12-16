package it.mycloud.app;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.WebView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import org.json.JSONObject;

/**
 * Blocco dell'app con impronta (o PIN / sequenza del telefono come alternativa).
 * Attivo quando la sessione è "Resta connesso". È una protezione locale del telefono:
 * l'accesso ai dati resta controllato dal server.
 */
final class AppLock {

    /** Tempo in secondo piano dopo il quale viene richiesto di nuovo lo sblocco. */
    private static final long GRACE_MS = 60_000;

    private final FragmentActivity activity;
    private final WebView web;
    private final String startUrl;
    private final Runnable onUnlock;
    private volatile View cover;
    private LinearLayout card;
    private TextView message;
    private boolean autoPrompt, running, revealOnLoad;
    private long stoppedAt;

    AppLock(FragmentActivity activity, WebView web, String startUrl, Runnable onUnlock) {
        this.onUnlock = onUnlock;
        this.activity = activity;
        this.web = web;
        this.startUrl = startUrl;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("mycloud_lock", Context.MODE_PRIVATE);
    }

    private boolean deviceSecure() {
        KeyguardManager k = (KeyguardManager) activity.getSystemService(Context.KEYGUARD_SERVICE);
        return Build.VERSION.SDK_INT >= 23 && k != null && k.isDeviceSecure();
    }

    private boolean required() {
        // senza un blocco schermo sul telefono non c'è nulla con cui sbloccare
        return prefs(activity).getBoolean("remember", false) && !prefs(activity).getBoolean("off", false) && deviceSecure();
    }

    /* ---------- chiamate dalla pagina ---------- */

    void setRemember(boolean on) { prefs(activity).edit().putBoolean("remember", on).apply(); }

    void setOff(boolean off) { prefs(activity).edit().putBoolean("off", off).apply(); }

    void setDark(boolean dark) { prefs(activity).edit().putBoolean("dark", dark).apply(); }

    String infoJson() {
        try {
            return new JSONObject().put("secure", deviceSecure()).put("off", prefs(activity).getBoolean("off", false)).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    /* ---------- ciclo di vita ---------- */

    boolean locked() { return cover != null; }

    void onCreate() { if (required()) show(); }

    void onStop() { stoppedAt = SystemClock.elapsedRealtime(); }

    void onStart() {
        if (cover == null && stoppedAt > 0 && SystemClock.elapsedRealtime() - stoppedAt > GRACE_MS && required()) show();
    }

    void onResume() {
        if (cover != null && autoPrompt) {
            autoPrompt = false;
            cover.post(this::authenticate);
        }
    }

    /** La pagina successiva all'uscita dall'account è visibile: si può togliere la copertura. */
    void onPageVisible() {
        if (!revealOnLoad) return;
        revealOnLoad = false;
        web.clearHistory();
        hide();
    }

    /* ---------- schermata di blocco (stessi colori e forme del sito) ---------- */

    private boolean dark;
    private float dp;

    private int px(float v) { return Math.round(v * dp); }

    private int color(String light, String night) { return Color.parseColor(dark ? night : light); }

    private int accent() { return color("#0B57D0", "#A8C7FA"); }

    private int textColor() { return color("#1F1F1F", "#E3E3E3"); }

    private int muted() { return color("#5F6368", "#9AA0A6"); }

    private GradientDrawable shape(int fill, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(px(radius));
        return g;
    }

    private LinearLayout.LayoutParams lp(int width, int height, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(width, height);
        p.topMargin = px(top);
        p.gravity = Gravity.CENTER_HORIZONTAL;
        return p;
    }

    private TextView label(String text, float sp, int colorValue, boolean medium) {
        TextView t = new TextView(activity);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(colorValue);
        t.setGravity(Gravity.CENTER);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private ImageView icon(int res, int tint, int pad, GradientDrawable background) {
        ImageView v = new ImageView(activity);
        v.setImageResource(res);
        v.setColorFilter(tint);
        v.setPadding(px(pad), px(pad), px(pad), px(pad));
        v.setBackground(background);
        return v;
    }

    /** Pulsante a pillola come quelli del sito; fill trasparente = pulsante di solo testo. */
    private TextView pill(String text, int fill, int textColorValue, View.OnClickListener click) {
        TextView b = label(text, 16, textColorValue, true);
        b.setPadding(px(20), px(13), px(20), px(13));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33888888), shape(fill, 26), shape(Color.WHITE, 26)));
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(click);
        return b;
    }

    private void showMain() {
        card.removeAllViews();

        GradientDrawable logo = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#0B57D0"), Color.parseColor("#4F8CFF")});
        logo.setCornerRadius(px(22));
        card.addView(icon(R.drawable.ic_stat_mycloud, Color.WHITE, 15, logo), lp(px(72), px(72), 0));
        card.addView(label("MyCloud", 23, textColor(), true), lp(-1, -2, 16));
        card.addView(label("L'app è bloccata", 15, muted(), false), lp(-1, -2, 4));

        GradientDrawable circle = shape(color("#C2E7FF", "#0842A0"), 44);
        ImageView finger = icon(R.drawable.ic_fingerprint, color("#0B57D0", "#D3E3FD"), 20, circle);
        finger.setContentDescription("Sblocca MyCloud");
        finger.setClickable(true);
        finger.setFocusable(true);
        finger.setOnClickListener(v -> authenticate());
        card.addView(finger, lp(px(88), px(88), 28));

        message = label("Usa l'impronta digitale o il blocco schermo del telefono", 13, muted(), false);
        card.addView(message, lp(-1, -2, 14));

        card.addView(pill("Sblocca", accent(), color("#FFFFFF", "#131314"), v -> authenticate()), lp(-1, -2, 24));
        card.addView(pill("Esci dall'account", Color.TRANSPARENT, accent(), v -> showLogout()), lp(-1, -2, 6));
    }

    /** Conferma di uscita, dentro la stessa scheda invece della finestra standard di Android. */
    private void showLogout() {
        card.removeAllViews();
        card.addView(label("Uscire dall'account?", 21, textColor(), true), lp(-1, -2, 0));
        card.addView(label("Per rientrare serviranno nome utente e password. I file condivisi non ancora caricati verranno rimossi dall'app.",
                14, muted(), false), lp(-1, -2, 12));
        card.addView(pill("Esci", Color.parseColor("#D93025"), Color.WHITE, v -> logout()), lp(-1, -2, 24));
        card.addView(pill("Annulla", Color.TRANSPARENT, accent(), v -> showMain()), lp(-1, -2, 6));
    }

    private void show() {
        boolean systemDark = (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        dark = prefs(activity).getBoolean("dark", systemDark);
        dp = activity.getResources().getDisplayMetrics().density;

        card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(26), px(32), px(26), px(24));
        card.setBackground(shape(color("#FFFFFF", "#1B1B1D"), 28));
        card.setElevation(px(6));

        int width = Math.min(px(380), activity.getResources().getDisplayMetrics().widthPixels - px(32));
        LinearLayout center = new LinearLayout(activity);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(0, px(24), 0, px(24));
        center.addView(card, lp(width, -2, 0));

        ScrollView box = new ScrollView(activity); // con lo schermo in orizzontale la scheda scorre
        box.setFillViewport(true);
        box.addView(center, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.setBackgroundColor(color("#F6F8FC", "#131314"));
        box.setClickable(true);
        box.setFocusableInTouchMode(true);
        box.setElevation(px(100));

        showMain();
        cover = box;
        autoPrompt = true;
        activity.addContentView(box, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        InputMethodManager ime = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (ime != null) ime.hideSoftInputFromWindow(web.getWindowToken(), 0);
        web.setVisibility(View.INVISIBLE);
        box.requestFocus();
    }

    private void hide() {
        if (cover == null) return;
        ((ViewGroup) cover.getParent()).removeView(cover);
        cover = null;
        autoPrompt = false;
        stoppedAt = 0;
        web.setVisibility(View.VISIBLE);
        web.requestFocus();
    }

    private void authenticate() {
        if (cover == null || running || revealOnLoad) return;
        running = true;
        BiometricPrompt prompt = new BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                        running = false;
                        hide();
                        onUnlock.run();
                    }

                    @Override
                    public void onAuthenticationError(int code, @NonNull CharSequence error) {
                        running = false;
                        if (message != null) message.setText("App ancora bloccata. " + error);
                    }
                });
        try {
            prompt.authenticate(new BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Sblocca MyCloud")
                    .setSubtitle("Impronta digitale o blocco schermo del telefono")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK
                            | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    .build());
        } catch (Exception e) {
            running = false;
            message.setText("Sblocco non disponibile su questo telefono. Puoi uscire dall'account e accedere di nuovo.");
        }
    }

    /** Alternativa se non si riesce a sbloccare: cancella l'accesso e torna al login. */
    private void logout() {
        CookieManager.getInstance().removeAllCookies(done -> {
            CookieManager.getInstance().flush();
            setRemember(false);
            ShareStore.clear(activity);
            revealOnLoad = true;
            web.loadUrl(startUrl);
        });
    }
}
