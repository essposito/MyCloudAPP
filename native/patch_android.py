#!/usr/bin/env python3
"""Aggiunge al progetto Android generato da `cap add android`: permessi, servizio FCM e dipendenze."""
import os, re, sys

MANIFEST = 'android/app/src/main/AndroidManifest.xml'
GRADLE = 'android/app/build.gradle'

PERMS = [
    '<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />',
    '<uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />',
    '<uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />',
    '<uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />',
    '<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />',
    '<uses-permission android:name="android.permission.USE_BIOMETRIC" />',
]
SERVICE = ('<service android:name=".MyCloudMessagingService" android:exported="false">'
           '<intent-filter><action android:name="com.google.firebase.MESSAGING_EVENT" /></intent-filter></service>')
# Voce "MyCloud" nel menu Condividi di Android, per uno o più file di qualsiasi tipo (e testo / link)
SHARE = ''.join('    <intent-filter>\n'
                '                <action android:name="android.intent.action.%s" />\n'
                '                <category android:name="android.intent.category.DEFAULT" />\n'
                '                <data android:mimeType="*/*" />\n'
                '            </intent-filter>\n        ' % a for a in ('SEND', 'SEND_MULTIPLE'))
PROVIDER = ('<provider android:name="androidx.core.content.FileProvider" android:authorities="${applicationId}.fileprovider" '
            'android:exported="false" android:grantUriPermissions="true">'
            '<meta-data android:name="android.support.FILE_PROVIDER_PATHS" android:resource="@xml/file_paths" /></provider>')
PATHS = 'android/app/src/main/res/xml/file_paths.xml'
# cartelle condivisibili con altre app: copie in sola lettura (cache) e copie modificabili (memoria privata)
FILE_PATHS = {'mycloud_open': '<cache-path name="mycloud_open" path="open/" />',
              'mycloud_edit': '<files-path name="mycloud_edit" path="edit/" />'}
DEPS = [
    "implementation 'com.google.firebase:firebase-messaging:24.0.1'",
    "implementation 'androidx.work:work-runtime:2.9.1'",
    "implementation 'androidx.biometric:biometric:1.1.0'",
]

m = open(MANIFEST, encoding='utf-8').read()
for p in PERMS:
    name = re.search(r'android:name="([^"]+)"', p).group(1)
    if name not in m:
        m = m.replace('</manifest>', '    ' + p + '\n</manifest>')
if 'MyCloudMessagingService' not in m:
    m = m.replace('</application>', '    ' + SERVICE + '\n    </application>')
if 'TransferReceiver' not in m:  # pulsanti Pausa / Riprendi delle notifiche
    m = m.replace('</application>', '    <receiver android:name=".TransferReceiver" android:exported="false" />\n    </application>')
if 'android.intent.action.SEND' not in m:
    act = re.search(r'<activity\b(?:(?!</activity>).)*?MainActivity(?:(?!</activity>).)*(?=</activity>)', m, flags=re.S)
    if not act:
        sys.exit('MainActivity non trovata in ' + MANIFEST)
    block = act.group(0)
    if 'android:launchMode' not in block:  # una sola istanza: le condivisioni arrivano all'app già aperta
        block = block.replace('<activity', '<activity android:launchMode="singleTask"', 1)
    m = m[:act.start()] + block + SHARE + m[act.end():]
if 'androidx.core.content.FileProvider' not in m:
    m = m.replace('</application>', '    ' + PROVIDER + '\n    </application>')
open(MANIFEST, 'w', encoding='utf-8').write(m)

if os.path.exists(PATHS):
    x = open(PATHS, encoding='utf-8').read()
else:
    os.makedirs(os.path.dirname(PATHS), exist_ok=True)
    x = '<?xml version="1.0" encoding="utf-8"?>\n<paths xmlns:android="http://schemas.android.com/apk/res/android">\n</paths>\n'
if '</paths>' not in x:
    sys.exit('</paths> non trovato in ' + PATHS)
for key, entry in FILE_PATHS.items():
    if key not in x:
        x = x.replace('</paths>', '    ' + entry + '\n</paths>')
open(PATHS, 'w', encoding='utf-8').write(x)

g = open(GRADLE, encoding='utf-8').read()
add = ''.join('    ' + d + '\n' for d in DEPS if d.split(':')[1] not in g)
if add:
    g, n = re.subn(r'^dependencies \{\n', 'dependencies {\n' + add, g, count=1, flags=re.M)
    if n != 1:
        sys.exit('dependencies { non trovato in ' + GRADLE)
open(GRADLE, 'w', encoding='utf-8').write(g)
print('Android patch OK')
