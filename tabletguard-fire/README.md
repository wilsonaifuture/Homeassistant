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

1. **Turn on developer mode:** go to Settings → Device Options → About Fire Tablet and tap
   **Serial Number** 7 times.
2. Go to Settings → Device Options → **Developer Options** and turn on **Enable ADB**.
3. Connect the tablet to your computer by USB-C, then tap **Allow** for USB debugging on the tablet.
4. In **Android Studio**, open this `TabletGuardFire` folder. Choose the Fire tablet in the
   device list and press **Run ▶**.
   The other option is **Build → Build APK(s)**. Then on the computer, run:
   `adb install app/build/outputs/apk/debug/app-debug.apk`
   (Or copy the APK to the tablet, open it with **Files**, and allow "unknown apps" for Files.)
5. When the app asks for **Camera** permission, allow it.
6. Repeat for the second tablet.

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

- ON URL: `http://<HA-IP>:8123/api/webhook/fire1_charge_on`
- OFF URL: `http://<HA-IP>:8123/api/webhook/fire1_charge_off`

Use `fire2_…` for the second tablet so each tablet controls its own plug:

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

## Limits

- This isn't true gaze tracking. The app knows that someone is facing the screen with
  their eyes open, but not where on the screen they're looking.
- The Fire HD 8 front camera is 2 MP and weak in low light. Face detection works best in a
  lit room, so use touch to wake it in the dark.
- If the tablet has a PIN, Fire OS will still ask for it after a reboot. The app then
  appears once the tablet is unlocked.
- The app is a normal app, so pressing **Home** leaves it. Open it again from its icon.
  Fire OS doesn't allow full app lockdown without a device-management (MDM) service.
