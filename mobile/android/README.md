# Falcon Scale for Android

The phone app for Falcon Scale Station. While the phone is on the office
Wi-Fi it keeps a link to a PC with the station open (rust/src-tauri/src/phones.rs
has the protocol) and:

- buzzes and sounds its own truck alert the moment a truck pulls onto the
  scale (the weight goes over the amount set in the app), with the camera's
  picture in the notification;
- shows the weight and the camera live when opened.

Off the Wi-Fi it does nothing and says so: alerts are for the office network
only. One missed while briefly off the Wi-Fi comes when the phone is back
(within five minutes); one older than two minutes is listed but does not ring.

## How the alert stands out

The truck alert's buzz and sound are played by the app (Alarm.kt), not by the
notification, so each phone picks its own pattern and sound, and it repeats
until the phone is looked at (at most a minute). By default it follows the
ringer: sound and buzz with the ringer on, buzz only on vibrate, nothing on
silent. "Ring even on silent" plays it as an alarm instead, through silent
mode and Do Not Disturb.

## Pairing

On the PC: Settings → Phones → "Let phones connect" → Save → "Add a phone".
In the app: "Scan the PC's QR code", or type the PC's address and the code.
Pair with two or more PCs and the phone carries on through another when one
is closed.

## Building

    ./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
    ./gradlew testDebugUnitTest    # the link, pairing and camera stream, against a fake PC

Needs JDK 17 and the Android SDK (`sdk.dir` in local.properties, or
ANDROID_HOME). A release build is signed from keystore.properties (storeFile,
storePassword, keyAlias, keyPassword; never committed) or the ANDROID_KEYSTORE_*
environment variables.
