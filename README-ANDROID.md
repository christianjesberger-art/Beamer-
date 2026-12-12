# Beamer Mapping – Android

This branch packages the responsive mapping interface as an Android WebView app.

## Build
GitHub Actions builds a debug APK on pushes to `android-app-start` or when manually started from the Actions tab. The APK is published as the workflow artifact **BeamerMapping-debug**.

## Included
- The repository-root `index.html` is copied into the APK during the Gradle build.
- Immersive full-screen WebView and touch input.
- Image/video selection through Android's document picker.
- Optional Android playback capture on Android 10+; Android asks the user to approve audio capture.
- Project settings are stored in WebView local storage.

The existing `main` branch remains unchanged. This is the first Android implementation and still needs a real-device test, especially for playback capture and the phone-to-projector connection.
