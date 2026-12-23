# TeachVoice

Android app that sends your voice from the microphone to a paired Bluetooth speaker, with one big ON / OFF button. Made for teaching: clear 48 kHz sound, voice boost, noise reduction, and it keeps working with the screen off.

## Get the APK from GitHub (no Android Studio needed)

1. Create a **new** GitHub repository (separate from RideCam).
2. Upload everything in this folder. Browsers skip hidden folders when you drag files, so add the workflow by hand: **Add file, Create new file**, type `.github/workflows/build.yml` as the name, and paste the contents of that file from this folder.
3. Open the **Actions** tab. The *Build APK* workflow runs on every push (or press **Run workflow**).
4. When it finishes (3 to 5 minutes), open the run and download **TeachVoice-debug-apk** from **Artifacts**. Unzip it to get `app-debug.apk`.
5. Copy it to the phone and install it (allow "Install unknown apps" when asked).

## Using the app

1. In Android **Settings, Bluetooth**, pair the speaker once. (The app has a button that opens this screen.)
2. Switch the speaker on and open TeachVoice. The speaker's name appears in the list.
3. Tap the big button. It turns **green: VOICE ON**. Talk, and your voice comes out of the speaker. Tap again to turn it **OFF**.
4. The level bar shows how loud the microphone hears you. Keep it in the middle, not at the far right.

Settings:
- **Voice boost** 1.0x to 4.0x. Loud peaks are softened, so the sound does not crackle. It can be changed while speaking.
- **Noise reduction** and **Auto volume** are used by the phone's own audio engine, if the phone has them. Change them before starting.

## For the best sound

- Use a headset or clip-on microphone plugged into the phone (USB-C or 3.5 mm). The app picks it automatically and shows "Headset or USB microphone". The phone's own microphone is used otherwise.
- A Bluetooth headset microphone is never used. It sounds like a phone call.
- The sound goes to the speaker over the Bluetooth music channel (A2DP), the best quality Android offers.
- Keep the microphone away from the speaker, or you will hear a squeal. Place the speaker facing the class and stand behind it.
- Bluetooth adds a delay of about a third of a second. It is normal, and it does not matter when the speaker is across the room.
- Set the speaker's volume with its own knob and the phone's media volume.

## Safety behaviour

- If the speaker disconnects, the voice stops at once, so it never plays on the phone's own speaker.
- The app only sends your voice. It does not record or store anything.

## If the sound stops when the screen turns off

Some phones (including Oppo) stop apps in the background. In Settings, Battery, App battery management (the name varies), set TeachVoice to **Unrestricted** or **Allow background activity**.

Requirements: Android 10 (API 29) or newer. The build uses JDK 17, Gradle 8.7, Android Gradle Plugin 8.5.2, and Kotlin 1.9.24.
