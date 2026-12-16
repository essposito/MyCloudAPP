package it.mycloud.app;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.notification.StatusBarNotification;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

/** Notifiche locali: avanzamento/esito dei trasferimenti, backup foto e messaggi push. */
final class Notifier {
    static final String CH_PROGRESS = "mycloud_progress";
    static final String CH_EVENTS = "mycloud_events";
    private static final String LIVE = "mc_live";

    private Notifier() { }

    private static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel p = new NotificationChannel(CH_PROGRESS, "Trasferimenti in corso", NotificationManager.IMPORTANCE_LOW);
        p.setDescription("Avanzamento di upload, download e backup");
        NotificationChannel e = new NotificationChannel(CH_EVENTS, "Avvisi e completamenti", NotificationManager.IMPORTANCE_DEFAULT);
        e.setDescription("Trasferimenti completati e notifiche dal tuo cloud");
        nm.createNotificationChannel(p);
        nm.createNotificationChannel(e);
    }

    /** Tocco sulla notifica: apre MyCloud e gli passa l'azione da eseguire (vedi NotifAction). */
    private static PendingIntent open(Context c, int id, String action) {
        Intent i = new Intent(c, MainActivity.class)
                .setAction(NotifAction.PREFIX + id) // rende diversa l'azione di ogni notifica
                .putExtra(NotifAction.EXTRA, action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(c, id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent button(Context c, int id, int slot, String action, String ref) {
        Intent i = new Intent(c, TransferReceiver.class).setAction(action).putExtra("ref", ref).putExtra("nid", id);
        return PendingIntent.getBroadcast(c, id * 4 + slot, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void show(Context c, int id, NotificationCompat.Builder b) {
        try {
            NotificationManagerCompat.from(c).notify(id, b.build());
        } catch (SecurityException ignored) { /* permesso notifiche negato */ }
    }

    private static NotificationCompat.Builder base(Context c, int id, String channel, String title, String text, String action) {
        channels(c);
        return new NotificationCompat.Builder(c, channel)
                .setSmallIcon(R.drawable.ic_stat_mycloud)
                .setContentTitle(title).setContentText(text)
                .setContentIntent(open(c, id, action));
    }

    private static void bar(NotificationCompat.Builder b, long loaded, long total) {
        if (total > 0) {
            int pct = (int) Math.min(100, loaded * 100 / total);
            b.setProgress(100, pct, false).setSubText(pct + "%");
        } else {
            b.setProgress(0, 0, true);
        }
    }

    /** Notifica "in corso" con barra di avanzamento (total <= 0 = indeterminata). */
    static void progress(Context c, int id, String title, String text, long loaded, long total, String action) {
        NotificationCompat.Builder b = base(c, id, CH_PROGRESS, title, text, action)
                .setOngoing(true).setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW);
        bar(b, loaded, total);
        show(c, id, b);
    }

    /**
     * Upload o download con i pulsanti per controllarlo. state: "running", "paused" oppure "error".
     * ref indica a TransferReceiver cosa controllare.
     */
    static void transfer(Context c, int id, String state, String title, String text, long loaded, long total,
                         String ref, boolean cancellable) {
        boolean running = "running".equals(state), error = "error".equals(state);
        NotificationCompat.Builder b = base(c, id, error ? CH_EVENTS : CH_PROGRESS, title, text, NotifAction.transfers())
                .setOngoing(running).setOnlyAlertOnce(true)
                .setPriority(error ? NotificationCompat.PRIORITY_DEFAULT : NotificationCompat.PRIORITY_LOW);
        b.getExtras().putBoolean(LIVE, true);
        if (!error && (running || total > 0)) bar(b, loaded, total);
        if (running) b.addAction(0, "Pausa", button(c, id, 0, TransferReceiver.PAUSE, ref));
        else b.addAction(0, "Riprendi", button(c, id, 1, TransferReceiver.RESUME, ref));
        if (cancellable) b.addAction(0, "Annulla", button(c, id, 2, TransferReceiver.CANCEL, ref));
        show(c, id, b);
    }

    /** All'avvio dell'app: le notifiche di trasferimenti della sessione precedente non sono più valide. */
    static void clearStale(Context c) {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            for (StatusBarNotification n : nm.getActiveNotifications())
                if (n.getNotification().extras.getBoolean(LIVE)) nm.cancel(n.getTag(), n.getId());
        } catch (Exception ignored) { }
    }

    /** Notifica finale (sostituisce quella di avanzamento con lo stesso id). */
    static void done(Context c, int id, String title, String text, String action) {
        show(c, id, base(c, id, CH_EVENTS, title, text, action)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT));
    }

    static void cancel(Context c, int id) {
        try { NotificationManagerCompat.from(c).cancel(id); } catch (Exception ignored) { }
    }

    static int idFor(String key) {
        return 1000 + (key == null ? 0 : (key.hashCode() & 0x3fffffff) % 100000);
    }
}
