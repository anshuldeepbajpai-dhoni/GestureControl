Gesture Control
- Shake twice      -> flashlight on/off
- Tap back once    -> play / pause music
- Tap back twice   -> screenshot

Build: open this folder in Android Studio, let Gradle sync (accept any upgrade prompt),
then Build > Build APK(s) or press Run with your phone connected.
Setup on phone: open app > Start > "Enable screenshot permission" > turn on Gesture Control.
Tune sensitivity in GestureService.kt (SHAKE_MIN, TAP_MIN).
