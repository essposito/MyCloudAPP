# MyCloud — app Android (Capacitor)

La build parte da GitHub Actions (`.github/workflows/build.yml`) e produce l'APK come artifact.

- `www/index.html` — scelta dell'indirizzo del server e schermata "Server non raggiungibile" (Riprova / Cambia indirizzo)
- `native/` — codice Android aggiunto alla build: `MainActivity` (tasto indietro, Salva con nome, notifiche),
  `PhotoBackupWorker`/`Backup` (backup foto in background con WorkManager), `MyCloudMessagingService` (push FCM),
  `patch_android.py` (permessi, servizio e dipendenze)
- `resources/` — icona e splash screen (`@capacitor/assets`); per cambiarli sostituisci i PNG mantenendo i nomi
- Push (facoltative): secret `GOOGLE_SERVICES_JSON_B64` = base64 di `google-services.json` (vedi README del server)
- Menu «Condividi»: `ShareStore` copia i file ricevuti in un'area temporanea (al massimo 7 giorni); la pagina li carica a blocchi
- Impronta: `AppLock` blocca l'app all'apertura (e dopo oltre 60 secondi in secondo piano) quando è attivo «Resta connesso»
- «Apri con»: il file viene scaricato nella cache dell'app e passato all'applicazione scelta tramite FileProvider
- Modifica con altre app: per Office, OpenDocument, RTF, CSV, TXT e MD `EditStore` conserva una copia modificabile nella memoria privata; al rientro la pagina chiede se aggiornare il file (la versione precedente va nel Cestino). Le copie con modifiche non caricate non vengono eliminate automaticamente
- Download: `Transfer` li scarica in un file temporaneo con pausa, ripresa dal punto raggiunto (gli ZIP ricominciano) e nuovi tentativi, poi li copia nella posizione scelta (per un momento serve il doppio dello spazio)
- Notifiche: toccandole si apre il file scaricato, il pannello dei trasferimenti, lo spazio condiviso o il backup (`NotifAction`); «Pausa», «Riprendi» e «Annulla» sono gestiti da `TransferReceiver`. Gli upload sono eseguiti dalla pagina: se Android chiude l'app, vanno selezionati di nuovo gli stessi file (ripartono da dove erano arrivati)
- Le funzioni richiedono anche `server.js` e `public/index.html` aggiornati sul server
