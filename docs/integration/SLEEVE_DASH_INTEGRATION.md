# Sleeve integration notes

This branch integrates selected downloader components from Sleeve into Vid265. It does not copy Sleeve's full application.

## Existing Vid265 path

- Browser detection is in `BrowserActivity`.
- Detected stream downloads are handed to `HlsService`.
- `Hls.download()` dispatches DASH manifests to the existing `Dash.download()` implementation.
- The current download queue and progress UI are owned by `Downloads` and `HlsState`.

## Sleeve components reviewed

Source archive: `sleeve-main.zip` (Sleeve source snapshot dated 2026-12-12).

Selected components:
- `Nm3u8TransferEngine.kt`: DASH/HLS manifest handoff, process lifecycle, progress parsing, track-selection arguments, output-container selection, cancellation, and fallback decisions.
- `GhostHttpTransferEngine.kt`: direct progressive HTTP transfer path; not the primary DASH/H.265 component.
- `GhostSegmentedBridge.kt` and `sleeve_engine.py`: segmented HTTP engine bridge; useful for a later direct-transfer investigation, but not a replacement for the DASH manifest engine.
- `libnm3u8dlre.so`: native N_m3u8DL-RE runtime supplied for Android ABIs in Sleeve's `jniLibs`.

## Integration approach

1. Keep Vid265's browser, detection UI, queue, and download manager.
2. Add the N_m3u8DL-RE DASH/HLS transfer route behind the existing `HlsService` interface.
3. Preserve the current DASH implementation as a fallback until the new route passes tests.
4. Map engine progress and errors into `HlsState`; map cancellation to the running engine process.
5. Confirm ABI packaging and native-library loading on supported Android devices.
6. Test non-DRM DASH streams with H.264 and HEVC/H.265, including separate audio tracks and muxed output.

## Important compatibility note

Sleeve's engine classes are not drop-in files: they depend on Sleeve-specific application, task, settings, process, and GhostEngine types. They must be adapted to Vid265's existing interfaces rather than copied unchanged.

The native runtime is a binary artifact and must be added with its original license and provenance intact. This documentation commit does not claim that the binary has been integrated or that the new engine is operational.

## Licensing

Sleeve is distributed under GPL-3.0-or-later in the supplied source snapshot. Retain the applicable GPL license and attribution notices for any adapted or copied Sleeve code. Review the separate third-party notices for bundled dependencies before redistribution.
