# PhoneMat for Android

Turns your Android phone into a Bluetooth timer that csTimer connects to, the same way it connects to a GAN Smart Timer or GAN Halo.

## Build and install (one time, about 15 minutes)

1. Install **Android Studio** (free) from developer.android.com/studio.
2. Unzip this folder. In Android Studio choose **File → Open** and pick the `PhoneMat-Android` folder. Wait for "Gradle sync" to finish. The first time, it downloads what it needs.
3. On your phone, turn on **Developer options** (Settings → About phone → tap *Build number* 7 times), then turn on **USB debugging**.
4. Plug the phone into the computer with USB and allow debugging on the phone.
5. In Android Studio, pick your phone at the top and press the green **Run ▶** button. PhoneMat installs and opens.

To get an installable file instead: **Build → Build App Bundle(s) / APK(s) → Build APK(s)**. The file appears in `app/build/outputs/apk/debug/app-debug.apk`. Copy it to the phone and open it to install (allow "install unknown apps" when asked).

## Connect to csTimer

1. Open PhoneMat, go to Settings (gear icon), and make sure **Connect by** is set to **Bluetooth**.
2. Tap **Not connected** at the top. Allow the *Nearby devices* permission. The button turns amber: *Waiting for csTimer*.
3. On the computer, open csTimer in **Chrome or Edge** → Settings → Timer → *Entering in times with* → **Bluetooth timer**.
4. Pick your phone in the pop-up list and press **Pair**. PhoneMat turns green: *Connected*.
5. Touch and hold the screen, wait for green, let go to start, and touch again to stop. csTimer saves the time.

## Troubleshooting

- **Phone not in csTimer's list:** check that Bluetooth is on on both devices, PhoneMat says *Waiting for csTimer*, and the computer's browser is Chrome or Edge (Firefox and Safari don't support Bluetooth for websites).
- **"Can't act as a Bluetooth timer":** a few older phones can't advertise over Bluetooth Low Energy. Use the Cable option instead.
- **Connected but times don't appear:** in csTimer, switch *Entering in times with* to something else and back to *Bluetooth timer*, then pair again.

## How it works

The app advertises the GAN timer Bluetooth service (`fff0`) and sends GAN-format timer events (hands on, ready, running, stopped with the exact time, reset) on characteristic `fff5`, with the same CRC check csTimer uses. The timer screen is `app/src/main/assets/index.html`, the same page as the PhoneMat web app.
