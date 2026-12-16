package it.mycloud.app;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;

/** Riceve le notifiche push (FCM) inviate dal server MyCloud. */
public class MyCloudMessagingService extends FirebaseMessagingService {

    @Override
    public void onMessageReceived(RemoteMessage message) {
        Map<String, String> d = message.getData();
        String title = d.get("title"), body = d.get("body");
        if (body == null && message.getNotification() != null) {
            title = message.getNotification().getTitle();
            body = message.getNotification().getBody();
        }
        if (body == null) return;
        Notifier.done(this, (int) (System.currentTimeMillis() % 1000000) + 200000, title == null ? "MyCloud" : title, body,
                NotifAction.server(d.get("kind"), d.get("target"), d.get("uid")));
    }

    @Override
    public void onNewToken(String token) {
        SharedPreferences p = getSharedPreferences("mycloud_push", Context.MODE_PRIVATE);
        p.edit().putString("token", token).putBoolean("dirty", true).apply(); // la pagina lo registra al prossimo avvio
    }
}
