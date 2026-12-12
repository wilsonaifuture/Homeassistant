# TabletGuard

A small kiosk app for a Samsung (or any Android 8+) tablet that:

1. **Shows a web page full-screen**, such as a Home Assistant dashboard.
2. **Keeps the battery between 20% and 80%.** When the battery reaches 80% (or gets
   hotter than 42 °C), it calls a webhook that turns a **smart plug** off. At 20% it
   turns the plug back on.
3. **Watches whether someone is looking at it.** It uses the front camera and on-device
   ML Kit face detection: a face must be found, turned toward the screen, with at least
   one eye open. If nobody looks for 60 seconds, the screen goes black and the backlight
   drops to its lowest setting. When someone looks at it or touches it, the screen wakes.

Long-press the status chip in the top-right corner to open **Settings**.

## Build & install

1. Install **Android Studio** (it includes the Android SDK).
2. Choose **File → Open** and select this `TabletGuard` folder. Wait for the Gradle sync to finish.
3. On the tablet, turn on **Developer options**: go to Settings → About tablet →
   Software information and tap **Build number** 7 times. Then go to Developer options
   and turn on **USB debugging**.
4. Plug the tablet into your computer, select it in the device dropdown, and press **Run ▶**.
   The other option is **Build → Build APK(s)** and copying the APK file to the tablet.
5. When the app asks for **Camera** permission, allow it.

## Why a smart plug?

Android doesn't let normal apps stop charging. Only the system, root access or Samsung
KNOX can do that. The app tells a plug to cut the power instead.

> **Easiest option first:** most Samsung tablets on One UI 6 or newer have
> **Settings → Battery → Battery protection → Maximum (stop at 80%)**. Older versions call it
> **Protect battery (85%)**. If that's enough for you, leave the webhook fields empty.
> Even then, the app still shows the battery level and temperature, and still blacks out
> the screen when nobody is looking.

### Example: Home Assistant

In the app's settings, enter:

- ON URL: `http://<HA-IP>:8123/api/webhook/tablet_charge_on`
- OFF URL: `http://<HA-IP>:8123/api/webhook/tablet_charge_off`

Then add these automations in Home Assistant. Replace `switch.tablet_plug` with your plug's entity ID:

```yaml
- alias: Tablet charge ON
  trigger: { platform: webhook, webhook_id: tablet_charge_on, local_only: true }
  action: { service: switch.turn_on, target: { entity_id: switch.tablet_plug } }

- alias: Tablet charge OFF
  trigger: { platform: webhook, webhook_id: tablet_charge_off, local_only: true }
  action: { service: switch.turn_off, target: { entity_id: switch.tablet_plug } }
```

Any other service that accepts an HTTP POST also works, such as IFTTT, Node-RED, or a
Shelly or Tasmota plug's own URL. Each call sends this body: `{"action":"on|off","battery":NN}`.

## Make it a real kiosk (optional)

- **Make it the Home screen:** uncomment the `HOME` lines in `AndroidManifest.xml`, then
  choose TabletGuard as the default Home app. The Home button will then always return to it.
- **Pin it:** go to Settings → Security → Pin app, then open TabletGuard → Recent apps →
  tap its icon → Pin.

## Limits (be aware)

- This isn't true gaze tracking. The app knows that someone is facing the screen with
  their eyes open, but not where on the screen they're looking.
- Face detection needs some light. In a dark room the black screen won't light up a face,
  so use touch to wake it, or leave a small lamp on.
- The camera runs while the app is open (about 2 frames analysed per second). This uses
  some power, but the tablet is usually on the charger anyway.
- In Samsung battery settings, set TabletGuard to **Unrestricted**. Otherwise Samsung's
  battery optimisation may close it.

