# Gorilla Recorder

Android screen recorder with a square front-camera overlay and microphone-only audio.

## Implemented
- Kotlin + Jetpack Compose interface.
- Android 8.0+ minimum SDK (API 26).
- Android MediaProjection screen capture.
- H.264 video + AAC microphone audio in an MP4 container.
- Square front-camera preview in a floating overlay, positioned at the top center. The camera image is center-cropped while preserving its aspect ratio (no stretched faces).
- Android foreground service for capture while the user is in a game.
- Automatically opens Standoff 2 after capture permission is granted and recording service starts.
- Requests landscape orientation before creating the screen-capture surface for Standoff 2.
- Android 10+ saves recordings to **Movies/GorillaRecorder** in the gallery.
- Capture output is scaled to a maximum 1920-pixel long edge and encoded at 30 FPS.

## First launch permissions
The app requests:
1. Microphone access.
2. Camera access.
3. Display-over-other-apps access for the floating FaceCam.
4. Android screen-capture consent.

The recorder requests landscape when Start is tapped. If Standoff 2 is installed, it opens automatically after the screen-capture prompt; the service waits briefly before creating the encoder so the game can settle in landscape. On Android 14 and newer, choose **Entire screen** in the system capture picker so the floating FaceCam overlay can appear in the recording. If the user selects only one app window, Android may exclude the floating camera window.

## Build
Open the repository in Android Studio and sync Gradle. Run the `app` configuration or build with `assembleDebug`.

GitHub Actions runs an Android debug build on pushes and pull requests.

## Device testing still required
A successful cloud build does not replace testing on the target Samsung device. Verify camera permission behavior, full-screen capture selection, microphone routing, rotation, stop/start reliability, and the final MP4 playback on the phone.
