# Treadmill Test

Connects to a paired Pafers-type treadmill over classic Bluetooth and shows what it reports.
Ready, then Start on the console, starts the belt after 3 seconds. Speed +/- up to 11 mph. STOP pauses the belt. Preset speeds 1-10, incline 0-15 (manual and in interval programmes), workout display, runner names with a run history for each runner, mile time stamps and a run summary pop-up, the 8 original FitConsole programmes, time and distance goals, GPX routes that set the incline and show a runner on the course outline, three screens, optional Bluetooth LE heart rate monitor (display only), a no-data warning, and an interval programme. No incline commands.

Build: `gradle assembleDebug` (JDK 17, Android SDK 34), or open the folder in Android Studio.
APK: `app/build/outputs/apk/debug/app-debug.apk`


## Folders
On Android 10 and newer the app creates `Documents/TreadmillTest/GPX`, `Logs` and `Garmin` the first time it runs. Logs and runner logs are saved to `Logs`, Garmin `.tcx` files to `Garmin`, and the Routes file chooser opens in `GPX`. On older Android versions the app asks where to save each file.
