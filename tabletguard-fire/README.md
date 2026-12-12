# TabletGuard Fire — for Amazon Fire HD 8 (10th generation)

This is the same app as TabletGuard, adapted for **Fire OS 7**, which is based on
Android 9 and has no Google Play. It does three things:

1. **Shows a web page full-screen**, such as a Home Assistant dashboard.
2. **Keeps the battery between 20% and 80%** by switching a **smart plug** on and off
   through a webhook. It also cuts the power if the battery gets hotter than 42 °C.
3. **Watches whether someone is looking at it.** It uses the front camera and on-device
   face detection: a face must be found, turned toward the screen, with at least one eye
   open. If nobody looks for 60 seconds, the screen goes black. When someone looks at it
   or touches it, the screen wakes.

Long-press the status chip in the bottom-right corner to open **Settings**.

### Changes from the Samsung version

| | Samsung version | Fire version |
|---|---|---|
| Charge limit built into the tablet | Yes (Battery protection, 80%) | **No.** Fire OS has none, so the smart plug is the only way |
| Make it the Home app | Possible | **Blocked by Fire OS.** The app **starts itself after every reboot** instead |
| Lock screen | Normal | The app **shows over the lock screen** and dismisses it if no PIN is set |
| Wi-Fi when the screen is dark | Normal | **Kept awake** (Fire OS turns Wi-Fi down aggressively) |
| Face check rate | About 2 per second | **About 1 per second** (the slower CPU and 2-3 GB of RAM) |
| Face detection | ML Kit, bundled | Same. The face model is built into the app, so it **doesn't need Google Play** |

The two apps have different package names, so you can install both on one computer or
tablet without conflict. The two Fire tablets can each run the Fire version.

## Install on each Fire HD 8

1. On the tablet, open **Silk** (the browser) and download the latest APK from:
   `https://github.com/wilsonaifuture/Homeassistant/releases/download/tabletguard-fire/TabletGuardFire.apk`
2. Open the downloaded file (Silk's download list or the **Files** app). If asked, allow
   "install unknown apps" for Silk or Files, then tap **Install**.
3. **Open the app once** after installing and allow **Camera**. Android does not deliver
   boot events to an app that has never been opened, so without this it will not start itself
   after a reboot.

**Updating:** from version 1.2 on, every build is signed with the same fixed key. A new APK
installs **over the top** of the old one and keeps your settings, and the app reopens by
itself right after the upgrade. Moving from **1.1** is the one exception: 1.1 used a different
key, so **uninstall it once** first (settings will reset to the defaults).

The key itself is kept out of this public repo. The build reads it from two GitHub Actions
secrets, `TABLETGUARD_KEYSTORE_B64` (the .jks file in base64) and `TABLETGUARD_KEYSTORE_PASSWORD`
(alias `tabletguard`). Without them the build still works but uses a random debug key.

Alternative for developers: enable Developer Options and **ADB** (Settings, Device Options,
About Fire Tablet, tap **Serial Number** 7 times), then run
`adb install -r TabletGuardFire.apk` from a computer.

## Recommended Fire settings

- **Lock screen passcode:** Settings → Security & Privacy → Lock Screen Passcode → **Off**.
  Without a PIN, the app can skip the lock screen after a reboot.
- **Turn off ads on the lock screen (special offers):** this is optional, done on Amazon's
  website under *Manage Your Content and Devices → Devices*. Amazon charges a small fee.
- Settings → Display → **Sleep: Never**. The app keeps the screen on anyway, but this setting is a backup.
- **Auto-updates:** turn off Fire OS auto-updates if you can, so a reboot doesn't happen
  in the middle of the day. The app restarts itself after a reboot in any case.

## Smart plug (Home Assistant example)

In the app's settings, enter:

- ON URL: `http://10.127.1.248/api/webhook/fire1_charge_on`
- OFF URL: `http://10.127.1.248/api/webhook/fire1_charge_off`

(Home Assistant is on port 80 here, so no `:8123`.) The app's default is `fire2_…`, which is
the kitchen tablet. Use `fire1_…` and `fire2_…` so each tablet controls its own plug:

```yaml
- alias: Fire 1 charge ON
  trigger: { platform: webhook, webhook_id: fire1_charge_on, local_only: true }
  action: { service: switch.turn_on, target: { entity_id: switch.fire1_plug } }

- alias: Fire 1 charge OFF
  trigger: { platform: webhook, webhook_id: fire1_charge_off, local_only: true }
  action: { service: switch.turn_off, target: { entity_id: switch.fire1_plug } }
```

Any other service that accepts an HTTP POST also works, such as Shelly, Tasmota,
Node-RED or IFTTT. Each call sends this body: `{"action":"on|off","battery":NN}`.

## Tablet status in Home Assistant

In settings, **Webhook for tablet status** defaults to
`http://10.127.1.248/api/webhook/fire2_status` (empty = off). The app POSTs JSON like
`{"battery":72,"charging":true,"temperature":31.5,"plug_error":false,"night":false,"screen_on":true,"page_error":false,"version":"1.2.105"}`.
Add this to `configuration.yaml` to get sensors:

```yaml
template:
  - triggers:
      - trigger: webhook
        webhook_id: fire2_status
        allowed_methods: [POST]
        local_only: true
    sensor:
      - name: Kitchen tablet battery
        unique_id: kitchen_tablet_battery
        state: "{{ trigger.json.battery }}"
        unit_of_measurement: "%"
        device_class: battery
      - name: Kitchen tablet temperature
        unique_id: kitchen_tablet_temperature
        state: "{{ trigger.json.temperature }}"
        unit_of_measurement: "°C"
        device_class: temperature
    binary_sensor:
      - name: Kitchen tablet charging
        unique_id: kitchen_tablet_charging
        state: "{{ trigger.json.charging }}"
        device_class: battery_charging
      - name: Kitchen tablet plug error
        unique_id: kitchen_tablet_plug_error
        state: "{{ trigger.json.plug_error }}"
        device_class: problem
      - name: Kitchen tablet online
        unique_id: kitchen_tablet_online
        state: "true"
        device_class: connectivity
        auto_off: "00:15:00"
```

## Changes in 1.2

- Fixed signing key and an increasing version number, so updates install over the old app.
- The app reopens itself right after an upgrade (and after boot).
- The dashboard reloads when Home Assistant returns an HTTP 5xx error, when the network comes
  back, and from a 5-minute watchdog. The status chip shows "HA unreachable - retrying".
- The web page is paused and resumed with the app, and freed when the app closes.
- Repeated web renderer crashes no longer cause a restart loop (a 60 second pause after 3 crashes).
- Camera: lower analysis resolution (less CPU and heat), clean shutdown, and a visible
  "Camera error" message instead of a silent failure.
- Charge control: only HTTP 2xx counts as success, failed webhooks are retried after 60 seconds,
  and the chip shows "plug ERR" while the plug cannot be reached.
- Settings: shows the installed version and refuses a dashboard URL that is not http(s).
- Night mode (default 23:00 to 06:00): the camera is switched off to save battery and the
  screen stays dark. A touch still wakes it for the usual idle time. The chip shows "Night mode".
- The tablet reports its status to Home Assistant (battery, charging, temperature, plug error,
  night, screen on, page error, version) every 5 minutes and when the battery % changes.
- Emergency alerts: when a listed entity turns on (default
  `binary_sensor.basement_water_leak`), the screen wakes, even at night, and a red alarm
  overlay with sound shows until you tap it. While alert entities are set, the dashboard is
  not paused when the screen is dark, which uses more battery.

## Limits

- This isn't true gaze tracking. The app knows that someone is facing the screen with
  their eyes open, but not where on the screen they're looking.
- The Fire HD 8 front camera is 2 MP and weak in low light. Face detection works best in a
  lit room, so use touch to wake it in the dark.
- If the tablet has a PIN, Fire OS will still ask for it after a reboot. The app then
  appears once the tablet is unlocked.
- The app is a normal app, so pressing **Home** leaves it. Open it again from its icon.
  Fire OS doesn't allow full app lockdown without a device-management (MDM) service.
