# Vid265 upstream engine research

Research date: 2026-12-14

## Goal

Keep Vid265 as a focused Android video downloader for media the user is authorized to save. The app must not bypass DRM or other access controls. The intended core is:

1. In-app browser and stream observation.
2. Identification of direct media, HLS, and DASH manifests.
3. DASH representation inspection with an HEVC/H.265 preference.
4. Background downloads, progress, retry/resume, and audio/video muxing where needed.

## Repositories reviewed

### Sleeve — strongest technical reference

- Repository: https://github.com/Burry071/sleeve
- License: GPL-3.0 (verify the exact license and notices for the revision being reused).
- Relevant documented components: in-app Sniff & Grab WebView, detected-stream ranking, direct HTTP segmented downloader, HLS/DASH processing through N_m3u8DL-RE, yt-dlp integration, FFmpeg muxing, checkpoint/resume.
- Important: this is a large multi-engine app, not a small drop-in library. Do not copy the whole application into Vid265. Select and audit individual components and their dependency trees.

### Klip — smaller Android reference

- Repository: https://github.com/Avapage/Klip
- License: GPL-3.0-only for Klip's own code.
- Relevant documented components: WebView browser, detection of some direct media/HLS/DASH URLs, yt-dlp integration, FFmpeg, download queue and foreground progress.
- Important: its README states that not every site or media format is supported. Its dependencies have separate licenses and notices.

### VideoGrabDownloader — lightweight detection reference

- Repository: https://github.com/DaniyalTamaz/VideoGrabDownloader
- Useful documented ideas: WebView request observation, direct-file detection, HLS playlist recognition, and DASH manifest recognition.
- Limitation: its README says its first version detects DASH but does not merge separate DASH audio/video tracks. Confirm its current license before reusing any code.

## Vid265 baseline inspected

The current Vid265 Gradle file uses AndroidX WebKit and Media3 HLS/DASH playback libraries. Its existing BrowserActivity.kt contains WebView setup and media-detection UI. HlsService.kt manages foreground notifications and dispatches stream jobs to the existing download layer.

The current Gradle dependencies do not show yt-dlp, N_m3u8DL-RE, or a dedicated general-purpose DASH download/mux engine. This is a likely capability gap, but adding a dependency alone will not wire it into the browser's detection and download flow.

## Recommended integration approach

1. Keep Vid265's small browser/downloader UI; do not import another app's home screen, unrelated features, or branding.
2. Audit Sleeve's stream classifier, detected-stream model, DASH/HLS handoff, and download-resume implementation as candidate components.
3. Compare those with Vid265's existing BrowserActivity, HlsService, Downloads, and DASH parser/selector before changing code.
4. Add only the minimum compatible engine and required runtime assets. Confirm Android ABI, min SDK, Gradle/JDK requirements, binary size, and offline build reproducibility.
5. Preserve the non-DRM boundary: reject protected/encrypted streams rather than attempting to defeat protection.
6. Before distributing a build, include the exact upstream source, GPL-3.0 license text, copyright notices, dependency license inventory, and corresponding source for the distributed build. Check every bundled dependency's own terms; do not assume all dependencies use GPL-3.0.

## Status

This document records the source review and integration decision. It does not claim that Sleeve, Klip, or their engines have been integrated or that Vid265's download capability has changed. A code integration must be followed by a successful CI build and device testing with media the tester is authorized to download.