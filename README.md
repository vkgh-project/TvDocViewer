# TV Doc Viewer (Android 14 / 4K TV)

A lightweight, 100% offline Android TV document viewer for **PPTX, PDF, Markdown (.md), and HTML (.html/.htm)** files.

## Features
- **100% Offline:** No internet permission, no ads, no external CDNs.
- **PDF:** Native Android `PdfRenderer` with crisp 4K rendering, zoom/pan, and page navigation.
- **PPTX:** Native Kotlin OOXML (`ZipInputStream` + `XmlPullParser`) parser rendered in a 16:9 full-screen slide stage.
- **Markdown:** Bundled offline parser with dark/light theme, adjustable font size, tables, and code blocks.
- **HTML:** Local `WebView` with smooth D-pad scrolling and text zoom.
- **TV Remote Controls:**
  - **D-Pad Left / Right:** Previous / Next slide (PPTX) or page (PDF), or pan when PDF is zoomed.
  - **D-Pad Up / Down:** Smooth scroll (Markdown / HTML) or pan (zoomed PDF).
  - **Center / OK / Space / Menu:** Toggle HUD overlay (zoom, fit, theme, page/slide counter).
  - **Back:** Close HUD or return to Home.

## Build Instructions
1. Open this folder in **Android Studio** (JDK 17, Android SDK 34).
2. Let Gradle sync, then build the debug APK:
   - From Android Studio: **Build → Build Bundle(s) / APK(s) → Build APK(s)**
   - Or via terminal (once Android SDK & JDK 17 are installed):
     ```bash
     ./gradlew assembleDebug
     ```
3. The APK will be at `app/build/outputs/apk/debug/app-debug.apk`.

## Sideload onto Android 14 TV
- **Via ADB:**
  ```bash
  adb connect <TV_IP_ADDRESS>:5555
  adb install -r app/build/outputs/apk/debug/app-debug.apk
  ```
- **Or via File Manager:** Transfer `app-debug.apk` to your TV (e.g. with *Send Files to TV* or *LocalSend*) and install it using *X-plore File Manager* (enable *Install unknown apps* in Android 14 Settings).
