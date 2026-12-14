# Skullcane (Android Studio project)

## Build and run
1. Install Android Studio: https://developer.android.com/studio
2. File > Open, choose this Skullcane folder, wait for the Gradle sync to finish
   (the first sync downloads Gradle and the Android SDK pieces, so it needs internet).
   If Android Studio offers to upgrade the Android Gradle plugin, you can accept or ignore it.
3. Plug in your phone (USB debugging on) or start an emulator, then press the green Run button.
4. To make an APK: Build > Build Bundle(s) / APK(s) > Build APK(s).

## Where things are
- app/src/main/assets/www/index.html   your Skullcane page (replace this file to update the app)
- app/src/main/assets/adblock/hosts.txt   ad and tracker domains (add one domain per line)
- BrowserActivity.kt   the in-app browser: shield, redirect/pop-up prompts, external-browser menu
- MainActivity.kt      hosts your HTML and sends every outside link to the in-app browser
- Hls.kt / HlsService.kt   saves plain (unencrypted) HLS streams
- Dash.kt                  reads DASH (.mpd) manifests and saves them through the same engine as HLS (video + audio, merged to .mp4)
- Downloads.kt / DownloadsActivity.kt   downloads are stored inside the app and listed under "Downloads"

## Latest changes
- Video list: numbered, with file size and length, so you can tell videos apart. Tap one for
  Download / Preview (play in app) / Send to 1DM+. Preview is the sure way to know which is episode 1 or 2.
- Download asks for a name first (for example "Episode 1"), so files are not saved as random codes.
- Downloads: long-press to select one or many (Select all, Rename, Share, Delete). Single tap also has Rename.
- Player: -10s / +10s buttons, double-tap left or right side to jump 10s, seek bar, play/pause.

- Downloads run one at a time. Start another and it joins a queue and starts by itself when the
  current one finishes. The Downloads screen shows the running file with a progress bar, percent and
  MB so far, plus what is waiting (Cancel / Clear queue buttons).
- Long-press select now has Save (copies the files to the phone's Downloads/Skullcane folder).

- "AdultZone" is now called **Favourites** everywhere (your saved links are kept).
- **Video Downloader** is now a section like Favourites: a source picker, Manage Video Downloader Links
  (add, edit, delete, choose default), and a default SnapWC link. Both sections keep the same password.

## Notes
- Saved Favourites links, the Favourites password and playlists from the old HTML-to-APK app
  do not carry over. This app has its own storage.
- Shield is per site. Tap the shield in the browser bar to turn it off for that site, tap again to turn it back on.

## Build
The Gradle wrapper (Gradle 8.7) is included: `./gradlew assembleDebug`
