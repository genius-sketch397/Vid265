# Vid265 — Android video downloader

Vid265 is a focused video-downloader app built from selected browser and download components of the Moviehub Android project.

## App workflow
- Opens a built-in browser for navigating websites.
- Detects supported video files and media streams automatically while pages are used.
- Presents detected media in the floating Download button.
- Supports DASH manifest inspection with HEVC/H.265 video-track selection.
- Includes a download manager for active, queued, and completed downloads.

## Test site
The current launch page is https://movieboxhd.net/ for testing. It is not intended to restrict browsing to that website.

## Build
Open this project in Android Studio and run:

```bash
./gradlew assembleDebug
```

The debug APK is produced under `app/build/outputs/apk/debug/`.

## Important
- DASH downloads are limited to supported, non-DRM HEVC/H.265 representations.
- Protected or DRM-restricted streams are not bypassed.
- The original Moviehub repository is separate and is not modified by this project.
