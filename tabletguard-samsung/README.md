# TabletGuard Samsung (v1.2) — for the Galaxy Tab A8 (SM-X200)

A kiosk app for a Samsung tablet (built for the Tab A8 on Android 14 / One UI 6; any Android 8+
tablet works). It does three things:

1. **Shows a web page full-screen**, such as a Home Assistant dashboard.
2. **Keeps the battery between 20% and 80%** by switching a **smart plug** on and off
   through a webhook. It also cuts the power if the battery gets hotter than 42 °C
   (except at 5% or below, when charging always wins).
3. **Watches whether someone is looking at it.** It uses the front camera and on-device
   ML Kit face detection: a face must be found, turned toward the screen, with at least one
   eye open. If nobody looks for 60 seconds, the screen goes black and the backlight drops to
   its lowest setting. When someone looks at it or touches it, the screen wakes.

Long-press the status chip in the bottom-right corner to open **Settings**.

## Features in 1.2

- **Home app kiosk:** TabletGuard can be the default Home app, so it starts after every
  reboot and the Home button returns to it. A **BOOT_COMPLETED** receiver is a backup start.
- **Swipe between dashboard pages:** swipe left or right to go to the next or previous view of
  the current dashboard (subviews and hidden views are skipped; it wraps around). Only a long,
  mostly sideways swipe counts, so taps on icons never change page. Turn it off in Settings.
- **Full screen** hides the HA sidebar and top bar (HA kiosk mode); **Page zoom %** makes the page bigger or smaller.
- **Shows over the lock screen** and turns the screen on (and dismisses the lock screen if
  there is no PIN).
- **Wi-Fi lock** while the app is open, so the dashboard and the plug webhook keep working
  while the screen is dark.
- The dashboard reloads when Home Assistant returns an HTTP 5xx error or the page fails to load,
  when the network comes back, and from a 5-minute watchdog. The chip shows "HA unreachable - retrying".
- Video (doorbell live view) starts without a tap. The web page is paused and resumed with the
  app and freed when the app closes. Repeated web renderer crashes cause a 60 second pause, not a loop.
- Camera: 640x480 frames, about 2 analyses per second (about 3 per second while dark; only someone looking at it wakes it),
  clean shutdown, and a visible "Camera error" message instead of a silent failure.
- Charge control: only HTTP 2xx counts as success, failures are retried after 60 seconds, stale
  answers are ignored, and the chip shows "plug ERR" while the plug cannot be reached.
- Settings: shows the installed version, refuses a dashboard URL that is not http(s), and refuses
  an OFF % that is not at least 5 above the ON % (a Toast explains; nothing is saved).
- Settings buttons: **Battery settings** and **Exit kiosk (open Home settings)**.
- Fixed signing key and an increasing version number, so a new APK installs over the old one.

## Install

1. On the tablet, open **Chrome** or **Samsung Internet** and download the latest APK:
   `https://github.com/wilsonaifuture/Homeassistant/releases/download/tabletguard-samsung/TabletGuardSamsung.apk`
2. Open the downloaded file (from the browser's downloads or **My Files**). If asked, allow
   **Install unknown apps** for that browser or My Files, then tap **Install**.
3. **Open the app once** and allow **Camera**. Android does not deliver boot events to an app
   that has never been opened.

**Updating:** every build is signed with the same fixed key, so a new APK installs **over the
top** of the old one and keeps your settings. Moving from an older build signed with a different
key needs one **uninstall** first (settings reset to the defaults).

The key is kept out of this public repo. The build reads it from the GitHub Actions secrets
`TABLETGUARD_KEYSTORE_B64` (the .jks file in base64) and `TABLETGUARD_KEYSTORE_PASSWORD`
(alias `tabletguard`). Without them the build still works but uses a random debug key.

For developers: open this folder in Android Studio and press Run, or use
`adb install -r TabletGuardSamsung.apk`.

## Set TabletGuard as the default Home app

1. Press the Home button (or go to **Settings → Apps → Choose default apps → Home app**).
2. Choose **TabletGuard**. (Android may also ask the first time you press Home: pick TabletGuard and **Always**.)

Now it starts after every reboot and the Home button always returns to it.

**To leave the kiosk:** long-press the status chip → **Settings** → **Exit kiosk (open Home
settings)**, then pick **One UI Home** again.

## Recommended Samsung settings

- **Battery protection:** Settings → Battery → **Battery protection** → **Maximum 80%**. This
  is the tablet's own backup limit. If it is enough for you, leave the webhook fields empty.
  (Note: if the tablet holds at 80%, the plug rarely needs to cut power.)
- **App battery:** Settings → Apps → TabletGuard → Battery → **Unrestricted**
  (the **Battery settings** button in the app's settings opens this page). Otherwise One UI's
  battery optimisation may close the app.
- **Screen timeout:** Settings → Display → Screen timeout → **30 minutes** (the longest). The app
  keeps the screen on anyway, but this is a backup.
- **Lock screen:** set it to **None** or **Swipe** so the app can come straight back after a reboot.
  With a PIN, the app appears once the tablet is unlocked.
- Optional: Settings → Security → **Pin app** to stop accidental exits.

## Smart plug (Home Assistant example)

The app's defaults already point at Home Assistant on port 80 (no `:8123`):

- Dashboard: `http://10.127.1.248/`
- ON URL: `http://10.127.1.248/api/webhook/samsung_charge_on`
- OFF URL: `http://10.127.1.248/api/webhook/samsung_charge_off`

Add these automations in Home Assistant. Replace `switch.samsung_plug` with your plug's entity ID:

```yaml
- alias: Samsung tablet charge ON
  trigger: { platform: webhook, webhook_id: samsung_charge_on, local_only: true }
  action: { service: switch.turn_on, target: { entity_id: switch.samsung_plug } }

- alias: Samsung tablet charge OFF
  trigger: { platform: webhook, webhook_id: samsung_charge_off, local_only: true }
  action: { service: switch.turn_off, target: { entity_id: switch.samsung_plug } }
```

Any other service that accepts an HTTP POST also works, such as Shelly, Tasmota, Node-RED or
IFTTT. Each call sends this body: `{"action":"on|off","battery":NN}`.

## Limits

- This isn't true gaze tracking. The app knows that someone is facing the screen with their
  eyes open, but not where on the screen they're looking.
- Face detection needs some light. In a dark room the black screen won't light up a face,
  so use touch to wake it, or leave a small lamp on.
- The camera runs while the app is open. This uses some power, but the tablet is usually on the
  charger anyway.
- Android does not let normal apps stop charging. Only the plug (or Samsung's own Battery
  protection) can do that.
- Without device-management (MDM / Knox) the user can still leave the kiosk via Recents or by
  changing the default Home app. That is by design here.
- Android 14 may refuse to start an app from the boot receiver while the tablet is locked; being
  the Home app is the reliable way.
