# Gorilla Recorder

Android screen recorder with a square front-camera facecam overlay.

## Initial configuration
- Kotlin + Jetpack Compose
- Android 8.0+ (minimum SDK 26)
- Target SDK 35
- Default recording target: 1080p / 60 FPS (device capability permitting)
- Audio: microphone only; internal/game audio is not captured
- FaceCam: square, centered near the top of the recording

## Build
Open this repository in Android Studio and let Gradle sync. Build the `app` configuration.

## Current status
This is the initial project scaffold. Screen capture, camera compositing, microphone encoding, foreground-service lifecycle, and MP4 muxing still need implementation and device testing. The UI must not claim recording has started until the capture pipeline confirms it.
