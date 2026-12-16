package it.mycloud.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Pulsanti "Pausa", "Riprendi" e "Annulla" delle notifiche: agiscono senza aprire l'app. */
public class TransferReceiver extends BroadcastReceiver {

    static final String PAUSE = "it.mycloud.app.PAUSE";
    static final String RESUME = "it.mycloud.app.RESUME";
    static final String CANCEL = "it.mycloud.app.CANCEL";
    /** Riferimento usato per tutti gli upload (gestiti dalla pagina); i download usano il proprio id. */
    static final String UPLOADS = "uploads";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction(), ref = intent.getStringExtra("ref");
        int nid = intent.getIntExtra("nid", 0);
        if (action == null || ref == null) return;
        if (UPLOADS.equals(ref)) {
            String command = PAUSE.equals(action) ? "pause_up" : RESUME.equals(action) ? "resume_up" : null;
            if (command != null && !MainActivity.transferCommand(command)) Notifier.cancel(context, nid); // app chiusa
            return;
        }
        Transfer t = Transfer.get(ref);
        if (t == null) { Notifier.cancel(context, nid); return; } // notifica rimasta da una sessione precedente
        if (PAUSE.equals(action)) t.pause();
        else if (RESUME.equals(action)) t.resume();
        else if (CANCEL.equals(action)) { t.cancel(); Notifier.cancel(context, nid); }
    }
}
