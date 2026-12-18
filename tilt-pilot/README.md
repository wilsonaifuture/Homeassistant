# Tilt Pilot

A small 3D space game you steer by tilting a controller. Tilt left/right to bank, forward/back to dive/climb.
Shoot asteroids, collect energy cells to recharge the shield.

```
[MPU6050 motion sensor] --I2C--> [ESP32 or STM32] --USB serial "pitch,roll"--> [Chrome: index.html game]
```

## Files

| File | What it is |
|---|---|
| `index.html` | The whole game: one file, no install. Keyboard, mouse/touch drag, phone tilt or USB board. |
| `firmware/tilt_controller/tilt_controller.ino` | Board sketch: reads the MPU6050, filters it, prints `pitch,roll` 50×/s at 115200 baud. |

## Step 1: play with keyboard (no hardware)

Open `index.html` in Chrome or Edge. Click **Launch**.
Arrow keys / WASD steer, Space fires (auto-fire is on by default), P pauses, C calibrates.

## Step 2: hardware shopping list

- Your **ESP32** dev board (or any STM32 board: Nucleo-F401RE/F411RE, Black Pill, Blue Pill)
- **MPU6050 / GY-521** module (about US$2–4)
- 4 jumper wires, a USB **data** cable (some cables are charge-only)

Wiring:

| MPU6050 | ESP32 | STM32 Nucleo | Blue / Black Pill |
|---|---|---|---|
| VCC | 3.3V | 3.3V | 3.3V |
| GND | GND | GND | GND |
| SDA | GPIO21 | D14 (PB9) | PB7 |
| SCL | GPIO22 | D15 (PB8) | PB6 |

## Step 3: flash the board (Arduino IDE)

1. Install Arduino IDE 2.
2. Add the board package:
   - ESP32: Boards Manager → search **esp32** (by Espressif) → Install.
   - STM32: Preferences → Additional URLs → `https://github.com/stm32duino/BoardManagerFiles/raw/main/package_stmicroelectronics_index.json`, then Boards Manager → **STM32 MCU based boards** → Install.
3. Open `firmware/tilt_controller/tilt_controller.ino`, pick your board and port, click Upload.
   (Blue Pill needs an ST-Link or a USB bootloader; Nucleo and Black Pill upload over USB.)
4. **Keep the board still for 1 second after power-up** (gyro calibration).
5. Open Serial Monitor at 115200. You should see lines like `3.2,-1.4` that change when you tilt.
   If you see `# MPU6050 not found`, check wiring, and try address `0x69` at the top of the sketch.
6. **Close Serial Monitor** (only one program can use the port at a time).

## Step 4: play with the board

1. Serve the folder locally so Chrome allows USB access:
   `cd tilt-pilot && python3 -m http.server 8000`, then open <http://localhost:8000> in Chrome or Edge.
2. Click **Connect board (USB)**, pick the port (CP210x / CH340 / STLink / USB serial).
3. Hold the board level, click **Calibrate**, then **Launch**.

## Phone tilt instead of a board

The page must be on HTTPS for phones to share motion. Put it on GitHub Pages (or any HTTPS host),
open it on the phone, tap **Use phone tilt**, hold level, tap **Calibrate**.

## Tuning the feel

- **Max tilt**: degrees of tilt for full steering. Lower = more twitchy.
- **Dead zone**: small wobble near level is ignored.
- **Smoothing**: higher = steadier but laggier. Start at 60%, try 40–75%.
- **Invert pitch**: flight-sim style (pull back to climb).
- If left/right is backwards, swap the sign of `roll` in the sketch, or mount the sensor the other way.

## Ideas for next steps

- Add a button on the board (GPIO → `pitch,roll,fire`) for manual firing.
- Wireless: ESP32 Bluetooth LE or WebSocket over Wi-Fi.
- Use the gyro Z axis as yaw for a barrel roll.
