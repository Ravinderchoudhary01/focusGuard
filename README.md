# FocusGuard

Android app that blocks **YouTube Shorts** and **Instagram Reels** while leaving
long YouTube videos, Instagram chats, posts and Stories usable (posts/feed on a
daily time limit). Kotlin + Jetpack Compose, no backend, everything stays on the phone.

## Build and install

1. Install Android Studio (Koala or newer) and open this folder. Let Gradle sync.
2. Plug in your phone (USB debugging on) and press Run, or use Build > Build APK(s).
3. On the phone open FocusGuard and follow "Step 1": Accessibility settings >
   Installed apps > FocusGuard > On.
   - If the switch is greyed out (Android 13+, sideloaded app): Settings > Apps >
     FocusGuard > menu (three dots) > **Allow restricted settings**, then try again.

## What it does

| Feature | How |
|---|---|
| Block Shorts / Reels | Accessibility service sees the Shorts / Reels screen, presses Back (Home if Back doesn't get you out) |
| Feed / posts time limit | Time on the rest of Instagram (default 20 min/day) is counted; at the limit it opens your inbox so chats still work, otherwise goes Home |
| YouTube cap (optional) | Same idea for non-Shorts YouTube, off by default |
| Schedule | Enforce only on chosen days/hours (overnight windows work) |
| Free time | Days and hours (or a whole day, e.g. every Sunday) when everything is switched off: Shorts, Reels, channel filter and limits. Several windows allowed, overnight windows work. Adding one waits 30 s, removing is instant |
| Channel allowlist | Opening a YouTube video from a channel not on your list backs out after ~3 s |
| 30 s pause | Turning anything off, raising a limit or editing the schedule needs a 30-second wait and a confirm |
| Stats | Blocks today, minutes used, streak (days since setup / last limit hit / last pause) |

Normally only view IDs and visible/selected flags are read. With the channel filter on, it
also reads the text visible on YouTube's video screen (to find the channel name). It is held
in memory for that check only, never stored or sent anywhere. Instagram text is never read.

## IMPORTANT: the screen IDs need checking

The IDs in `app/src/main/assets/rules.json` are best guesses. They were **not
tested on a device**, and YouTube/Instagram change them between versions. To tune them:

1. In the app: Advanced > turn on **Debug logging**.
2. Connect the phone, run `adb logcat -s FocusGuard`.
3. Open a Short / Reel and note which IDs appear that don't appear on the normal
   Home screen. Do the same for an Instagram chat (these become `exemptIds`).
4. Edit `rules.json` and rebuild, **or** push an override without rebuilding:
   `adb push rules.json /sdcard/` then copy it into the app's private files:
   `adb shell run-as com.focusguard.app cp /sdcard/rules.json files/rules.json`
   (works on debug builds), then switch the Accessibility service off and on.

Keep `blockIds` specific. Too-broad names (e.g. anything containing "reel") can match
the Shorts shelf on YouTube Home and block the normal feed.

**Channel filter IDs** (`watchIds`, `channelNameIds` in the YouTube entry) are also guesses.
With Debug logging on and the channel filter switched on, open a video and check Logcat:
the line `watchOpen=... channelNames=[...]` should say `true` on a video screen and `false`
on Home, and the list should hold the video's channel name. If `watchOpen` is true on the
Home feed, the filter will wrongly close it: turn the filter off and tighten `watchIds`.
If `channelNames` is empty, the app falls back to searching all visible text for an allowed name.

## Known limits

- Reels opened from inside a chat use the same viewer, so they are blocked too.
- You can still switch the Accessibility service off in system settings; the 30 s pause
  only protects the in-app controls. A PIN lock is the next step.
- **Instagram Lite** (`com.instagram.lite`) is included, but its screen IDs are unverified.
  It is detected two ways: view IDs, and a selected tab labelled "Reels". If it still isn't
  blocked, turn on Debug logging, open Reels in Lite and run `adb logcat -s FocusGuard`:
  the `selectedLabels=[...]` and `ids=[...]` that appear only on the Reels screen go into the
  Lite entry of `rules.json` (`blockSelectedLabels` / `blockIds`). Lite may also be set to a
  language where the tab isn't called "Reels"; add that word to `blockSelectedLabels`.
- Other apps (YouTube Vanced etc.) need their package added to
  `res/xml/accessibility_service_config.xml` and to `rules.json`.
- Channel filter closes videos from other channels, but their thumbnails still appear in
  Home and search. Names must match what YouTube shows (case doesn't matter).
- Autoplay can move to another channel's video without a fresh check in fullscreen; turn
  autoplay off in YouTube. A recommended video from an allowed channel can also make the
  current video look allowed.
- Android only. iOS doesn't allow blocking one screen inside another app.

## Project layout

```
app/src/main/java/com/focusguard/app/
  BlockerService.kt   accessibility service (detection, blocking, time tracking)
  Rules.kt            loads rules.json
  Prefs.kt            settings, schedule check, daily stats
  MainActivity.kt     Compose UI
app/src/main/assets/rules.json
app/src/main/res/xml/accessibility_service_config.xml
```
