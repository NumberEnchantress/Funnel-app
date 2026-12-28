# Funnel: One Thing At A Time for YouTube, on Android

An Android app you use instead of the YouTube app. It is YouTube's own phone site (`m.youtube.com`) with
the engine of the [One Thing At A Time](https://github.com/NumberEnchantress/One-Thing-At-A-Time) Firefox extension built in:

- **Home, Subscriptions and Shorts show one video at a time.** You decide what happens to each with the
  buttons below the page, then the next one appears.
- **Everything drawn on screen is logged**, once per 24 hours per video, in the same Markdown and JSONL
  files as the extension.
- **Recommended videos, end-of-video suggestions, autoplay of the next recommendation, recommendation
  shelves in search and ads in feeds are hidden.**

| Button | What it does | Logged as |
|---|---|---|
| **← Back** | Shows the video before this one again (from extension 1.2.0). Nothing is logged; **Next** then steps forward again, back to where you were. Greyed out when there is nothing earlier on the page; in the Shorts player it presses YouTube's Previous. | — |
| **Next →** | Shows the next video | `skipped` |
| **Later** | Saves it to your YouTube **Watch later** playlist and shows the next one. If YouTube refuses or doesn't answer (or you're signed out), it goes on the app's **Later list** instead, and the log says so. | `deferred` |
| **Queue** | Adds it to **Up next** (the app's own play queue: YouTube's phone site has none) and shows the next one. When a video ends, the first one in Up next plays. | `queued` |
| **↶** (Undo) | Takes back your last Next / Later / Queue on this page (press again for the one before). See below. | `undone` |

- **Undo.** The small **↶** at the end of the buttons takes back the last Next, Later or Queue made on
  the page you're on (greyed out when there is nothing to take back; a long press says what it would undo).
  The video counts as unsorted again and comes back on screen (on Shorts, the player goes back to it when it can), today's
  count drops by one, and an app Later-list or Up next entry that press made goes again. A video saved to
  YouTube's own Watch later stays there, and the message says so. The log keeps both entries: the original
  stays in its file and an `undone` entry, in `undone.phone.md`, says what was taken back and when.

The row under the buttons is always there, one tap each: **◁** (Previous page), today's count, **Logs**, **Watch later**,
**Later list** (with Up next), **↺** (History) and **⚙** (Settings).

- **Previous page.** The **◁** at the bottom left goes back one page, like the back gesture, and the page
  you go back to keeps its scroll position. It is in the same spot on every screen, the Logs, Later, History
  and Settings pages included (there it goes back to where you were). It never closes the app: with nothing
  to go back to it is greyed out. **← Back** (above) steps back through the feed instead, and **↶** (Undo)
  takes back a button press.

Items you already sorted never come back in your feeds, including items sorted in the Firefox extension
if its log folder is synced to the phone (see below).

## Installing

This is a personal app, installed directly (not from the Play Store).

1. Build it (below). `app-debug.apk` installs as **Funnel (test)**; for everyday use, build and sign the
   release version (see *Release signing*).
2. Copy the APK to the phone and open it. Android asks you to allow installs from that app (Files,
   Drive, …) once.
3. Open **Funnel**, choose a log folder when asked (for example `Documents/OTAAT`), and sign in to
   YouTube with the **You** tab. You sign in on Google's own page; the app never sees your password.
4. To open YouTube links in Funnel instead of the YouTube app: Android **Settings → Apps → Funnel →
   Open by default → Add links**, and tick the YouTube addresses. You can also **Share** a video to
   Funnel from any app.

Debug builds install as a separate app, **Funnel (test)**, with their own data, so testing never touches
your real logs.

## Your log files

Same layout and line format as the extension, with the device name in the file names so phone and PC
files can share one folder without ever writing to the same file:

```
OTAAT/
  2026-11/
    2026-11-02/
      seen.md            ← written by Firefox on the PC
      events.jsonl       ← written by Firefox on the PC
      seen.phone.md      ← written by this app
      skipped.phone.md
      deferred.phone.md
      queued.phone.md
      undone.phone.md    ← presses taken back with Undo (extension 1.2.0)
      events.phone.jsonl
```

Undo never removes a line: the original entry stays and an `undone` entry follows it, in `undone.*.md`,
with a note like `undid Next from 2026-11-02 14:03:22`; in the JSONL its record ends with `"undoes":<id>`,
the id of the entry it took back. The app reads these in other devices' files too: an item undone on the PC
can come up on the phone again.

The device name (`phone`) can be changed in Settings. Every entry is first stored in the app's own
database; the files follow within a couple of seconds, and straight away when you leave the app. With no
folder chosen yet, nothing is lost: everything is written as soon as you choose one.

**Safety rules for your files** (the same as the extension's native writer):

- The app only ever **adds lines to the end** of its own files. It never shortens, replaces or deletes
  anything.
- **No line is ever written twice.** For each file it records the last entry written.
- **No half lines.** Before each write it notes exactly what it is about to append. If the phone dies in
  the middle of a write, the next start finishes that exact write (or, if nothing arrived, writes it
  again), so a line is never cut off or doubled.

**Syncing with the PC.** Point a folder-sync app (Syncthing, FolderSync, …) at the phone's log folder
and the extension's log folder on your computer. Because the phone writes only `*.phone.*` files and Firefox only the plain
ones, the two never collide. With **Settings → Skip items sorted on other devices** on (the default), the
app also reads the other devices' `events.jsonl` files in that folder, so a video you skipped on the PC
doesn't come up on the phone.

**Exporting.** Logs → Markdown / CSV / JSON saves the entries shown through Android's "save as" screen;
**Copy** puts them on the clipboard.

## Good to know

- **Signing in.** YouTube's Home feed is empty when you're signed out, and Watch later needs an account.
  Google sometimes refuses sign-in inside apps; the app presents itself to YouTube like Chrome on the same
  phone to avoid that, but if Google still says *"This browser or app may not be secure"*, tell the
  developer.
- **Ads inside videos are not removed.** Ads in feeds and under videos are hidden (as in the extension);
  removing video ads would mean tampering with YouTube's player, which YouTube actively fights.
- **No gaps where things were hidden.** On Home and Subscriptions the one video is a large card in the
  middle of the screen; under a video, its description takes the place of the recommendations; YouTube's
  "Open App" button (which would only try to open the YouTube app) is gone.
- **Autoplay.** Three layers: YouTube's own autoplay setting is switched off on every page load (in its
  `PREF` cookie, before its player reads it), its autoplay switch is turned off if it ever shows as on, and
  when a video ends YouTube isn't told, so it can't start a recommendation. Playlists you open yourself
  still play through; Up next plays if it has anything. Turning off *Keep autoplay off* in Settings leaves
  YouTube's own choice alone.
- **Background play and picture-in-picture.** Both are on by default and can be switched off in
  **Settings → Playing videos**. With picture-in-picture on, going Home (or to another app) while a video
  plays keeps it playing in a small window; closing that window stops it. With background play on, a video
  keeps playing with the screen off or the app in the background. While a video is playing there is a
  media notification (also on the lock screen) with pause / play, back / forward 10 seconds and a sleep
  timer (the moon: each tap sets 15, 30 or 60 minutes, then off; when it runs out the video stops), and
  headphone and Bluetooth buttons work. How: YouTube's phone site pauses a video when the page is hidden
  (and when the window is as small as a picture-in-picture one, unless you have Premium), so while a
  video plays the app tells the page it is still in full view and full size.
- **Sideways.** Turning the phone sideways on a video shows only the video, over the whole screen, with
  YouTube's own controls; turn it back (or leave the video) to get the page back. A swipe from the edge shows
  the system bars for a moment. **Settings → Playing videos → Full screen when sideways** turns it off.
- **History.** The **↺** button (and the History link on the Logs, Later and Settings pages) lists the
  videos you've played in the app, newest first, with how far you got. A tap plays one again from
  there. The history is kept in the app only (the latest 2,000 videos); it isn't part of the log files, and
  you can remove a video or clear it all.
- **YouTube's terms of service.** The app shows YouTube's own site and hides parts of it, as the browser
  extension does. It's meant for your own personal use.
- **If YouTube changes its site** so that the app can't find a feed, the feed stays hidden for a few
  seconds and then shows normally, with "Couldn't find this feed" in the bar. Everything on screen is
  still logged. **Settings → YouTube → Paused** turns the one-at-a-time feeds off at once.
- Everything stays on the phone. The app talks only to YouTube / Google (for the site and sign-in) and
  the folder you chose. No analytics, no servers of its own.
  The app's own storage isn't backed up and isn't copied to a new phone in a phone-to-phone transfer;
  the log files in the folder you chose are yours to move.

## Development

The engine is the extension's own code, unchanged: `extension/` holds the extension files the app uses
(see `extension/README.md`), and `tools/bundle.js` builds the app's injected script and pages from them
plus the app's `js/` and `web/`. A fix to the extension reaches the app by copying the files over and
running the bundler.

```bash
npm install                     # test tools (jsdom)
npm run bundle                  # rebuild app/src/main/assets from extension/, js/ and web/
npm test                        # injected-script tests (jsdom) + Java-vs-JS log format check (needs a JDK)
./gradlew assembleDebug         # → app/build/outputs/apk/debug/app-debug.apk  ("Funnel (test)")
./gradlew assembleRelease       # → needs a signing key (see below)
```

Needs Node 20+, JDK 17+ (`JAVA_HOME`) and the Android SDK (`local.properties` → `sdk.dir`, or `ANDROID_HOME`).

Layout:

```
  app/src/main/java/com/otaat/funnel/
    MainActivity.java   YouTube screen: WebView + document-start injection + native button bar
    PagesActivity.java  Logs / Later / Settings pages (the extension's pages, served from assets)
    Bridge.java         messages from the pages (the extension's background messages)
    Store.java          SQLite store (port of extension/background/db.js)
    FileSink.java       log files in the chosen folder: append-only, journalled
    Format.java         Markdown / JSONL lines (port of extension/shared/format.js, checked byte for byte)
    Urls.java           which links stay in the app; YouTube links → phone site
    App.java            settings, the single I/O thread, scheduling file writes
  js/          shim.js (browser API → app), ui.js (bar → native), youtube-app.js (Up next, autoplay)
  web/         the app's Settings page and the shims for the extension's pages
  tools/       bundle.js · cdp.js (DevTools on a test device) · frames.js (frame-by-frame check) · FormatCheck.java
  tests/       inject.test.js · format.test.js · backup.test.js · fixtures/ (YouTube phone markup)
  extension/   the One Thing At A Time extension files the app is built from
```

**Checking on a device or emulator** (debug builds allow DevTools):

```bash
adb forward tcp:9222 localabstract:webview_devtools_remote_$(adb shell pidof com.otaat.funnel.debug)
node tools/cdp.js "document.documentElement.getAttribute('otaat-q')"
node tools/cdp.js --file tools/frames.js     # counts visible feed items on every frame while it opens, goes back, …
```

`frames.js` must report `framesWithMoreThanOneFeedItem: 0`.

**Release signing.** Create a key once, somewhere outside the repository, and keep a backup: updates
must be signed with the same key, or the phone refuses them and the app has to be uninstalled (losing its
data, though not your log files).

```bash
keytool -genkeypair -v -keystore funnel-release.jks -alias funnel -keyalg RSA -keysize 4096 -validity 36500
```

Then put a `keystore.properties` next to `settings.gradle` (it is ignored by git):

```properties
storeFile=C:/path/to/funnel-release.jks
keyAlias=funnel
```

and build with the password in the environment, so it is never written to a file:

```bash
export FUNNEL_STORE_PASSWORD='…'          # and FUNNEL_KEY_PASSWORD if the key's password differs
./gradlew assembleRelease                  # → app/build/outputs/apk/release/app-release.apk
```

Without `keystore.properties`, `assembleRelease` makes `app-release-unsigned.apk`, which can be signed by
hand with `apksigner sign --ks funnel-release.jks …`.

## Status (first version, 2 November 2026)

Checked on an Android 16 emulator against the live `m.youtube.com` (signed out: Home, a channel's videos tab
with that surface switched on, Shorts):

- **One item at a time:** 0 frames with more than one feed item visible, out of about 5,000 recorded frame
  by frame while opening a video, going back and forward, opening Shorts and switching YouTube's bottom
  tabs; and 0 frames with two Shorts visible over 1,125 frames of Next / Later presses on Shorts.
- **Logs:** written in the extension's exact format (the Java writer is compared byte for byte with
  `format.js` in the tests); six force-kills in the middle of use left the files with no repeated, missing
  or half lines, matching the app's database.
- **Not yet checked:** anything that needs a signed-in account (Subscriptions, Home recommendations,
  Watch later accepting a video), a real phone, and a real power cut (the database and files are written
  with full disk syncs for that case).
- YouTube's phone site sometimes moves back one Short by itself a moment after Next. The app logs what was
  actually on screen, so a button pressed just then applies to the Short you were shown again (the bar
  says *Already sorted before*).
