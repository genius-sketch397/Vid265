# Skullcane Lab: H.265 / DASH test app

A separate app (it installs next to Skullcane, nothing is shared) for testing one thing: saving
"High efficiency (DASH/H.265)" videos. It explains each step so a failure shows where it happened.

## How to use

Easiest way: press **Capture link from a page**, open the page that plays the video, let it play, then
tap **Captured links** and pick the video link. The Lab copies the link, the Referer, the user agent,
the cookies and every header the browser sent, so the download asks for the file exactly as the page did.
Press **Download** right away (signed links go stale within minutes).

1. Copy the video link (the one Skullcane captured) and press **Paste**, or Share the link to "Skullcane Lab".
2. Press **Analyze**: shows what the link really is (DASH manifest, mp4, or a web page), the tracks
   and codecs inside, and whether it has sound.
3. Press **Download**: fetches the video and the sound at the same time (the connections are shared between them),
   then merges them into one mp4 while showing the merge percentage and the time left, and tells you what Android sees.
4. **Play result** plays it in the app and logs which decoder the phone used, or the exact error code.
   **Play link** tries to stream the raw link directly (a second opinion).
5. **Share log** / **Copy log**: send the log so the exact failure can be fixed.

**Check access** asks for the link several different ways (3 seconds apart) and fills in the settings
that work. A 429 means "slow down": wait a few minutes, use few connections (default 4) and press
Analyze once before Download.

If the server answers 403 or sends a web page, fill **Referer** (the page address the link came from)
and **Cookie**, then try again. If a file is video-only, paste the sound link in **Audio link**.

Files are saved in: Android/data/com.skullcane.lab/files/lab/

## Signed links go stale

Links such as `...mp4?sign=...&t=1797389306` are made for one visit and stop working after a few minutes
(some servers then answer 429 or 403). The log shows how old the link is. Capture a fresh link and press
Analyze/Download straight away.

## Sites that need a custom header

Some players send a secret header with every request (for example `x-mb-token`). The browser first asks
permission for it (a "preflight"), then sends the real request with the header. **Capture link from a page**
ignores the preflight, reads the headers the page's own scripts set, and the Lab replays them for the manifest
and for every video part. Token values are never printed in the log, only their length.
