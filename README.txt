Gesture Control
- Shake hard 3 times -> flashlight on/off
- Tap back once      -> screenshot
- Tap back twice     -> play / pause music

Build (GitHub, no Android Studio needed): upload this project to a GitHub repo,
open the Actions tab, run "Build APK", then download "app-debug" from Artifacts.
Build (Android Studio): open this folder, let Gradle sync (accept any upgrade prompt),
then Build > Build APK(s) or press Run with your phone connected.

Setup on phone: uninstall any old version > install the APK > open app > Start >
"Enable screenshot permission" > turn on Gesture Control.
Set battery usage to Unrestricted so Samsung doesn't stop it in the background.

Tune sensitivity in GestureService.kt:
- SHAKE_MIN: higher = harder shake needed (default 16)
- TAP_MIN: lower = more sensitive taps (default 5)