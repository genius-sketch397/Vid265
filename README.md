# Vid265

A standalone Android test app focused on downloading **VOD DASH streams that contain H.265 / HEVC video**.

## Scope
- Accepts a direct DASH MPD URL.
- Checks the MPD for H.265/HEVC video representations.
- Selects an H.265/HEVC representation; it does not silently fall back to H.264.
- Downloads DASH initialization/media segments and a separate audio representation when present.
- Attempts to mux the downloaded tracks into an MP4 where Android supports the codecs.
- Rejects live and DRM-protected streams.

## Build
GitHub Actions builds a debug APK on each push. The APK is published as the `Vid265-debug-apk` workflow artifact.

## Current limitations
This is an experimental test app. DASH manifests vary, some servers require session cookies or additional headers, and Android's MP4 muxer may not support every HEVC/audio profile. A manifest being detected does not guarantee that every stream can be downloaded or muxed successfully.

Use it only with media you have permission to download.
