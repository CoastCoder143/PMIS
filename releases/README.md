# Releases

No compiled APK or binary releases have been produced yet.

Once JDK 17 and the Android SDK are installed on the build machine, build the debug APK via:

```powershell
cd android
.\gradlew.bat test assembleDebug
```

Built APKs will appear under `android/app/build/outputs/apk/debug/` and verified signed/tagged releases may be archived here (excluding private keystores).
