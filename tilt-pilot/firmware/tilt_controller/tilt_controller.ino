/*
  Tilt Pilot controller firmware
  Board : ESP32 (Arduino core) or STM32 (STM32duino core), e.g. Nucleo / Blue Pill / Black Pill
  Sensor: MPU6050 (GY-521 module) on I2C, address 0x68 (AD0 to GND) or 0x69 (AD0 to 3.3V)

  Output: one line per reading over USB serial, 115200 baud, about 50 times a second:
          pitch,roll\n      (degrees, e.g. "12.3,-4.5")
  The Tilt Pilot web page reads exactly this format.

  No extra libraries needed: talks to the MPU6050 registers directly with Wire.

  Wiring (MPU6050 -> board):
    VCC -> 3.3V    GND -> GND
    SDA -> ESP32 GPIO21 | STM32 Nucleo D14 (PB9) | Blue/Black Pill PB7
    SCL -> ESP32 GPIO22 | STM32 Nucleo D15 (PB8) | Blue/Black Pill PB6
*/
#include <Wire.h>
#include <math.h>

const uint8_t MPU_ADDR   = 0x68;   // change to 0x69 if AD0 is tied high
const uint32_t PERIOD_MS = 20;     // 50 Hz
const float ALPHA        = 0.96f;  // complementary filter: trust in gyro (0..1)

float pitch = 0, roll = 0;
float gyroBiasX = 0, gyroBiasY = 0;
uint32_t lastMicros = 0;

void writeReg(uint8_t reg, uint8_t val) {
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(reg);
  Wire.write(val);
  Wire.endTransmission();
}

bool readRaw(int16_t &ax, int16_t &ay, int16_t &az, int16_t &gx, int16_t &gy, int16_t &gz) {
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x3B);                       // ACCEL_XOUT_H
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom((int)MPU_ADDR, 14) != 14) return false;
  uint8_t b[14];
  for (int i = 0; i < 14; i++) b[i] = Wire.read();
  ax = (b[0] << 8) | b[1];
  ay = (b[2] << 8) | b[3];
  az = (b[4] << 8) | b[5];
  // b[6..7] = temperature
  gx = (b[8] << 8) | b[9];
  gy = (b[10] << 8) | b[11];
  gz = (b[12] << 8) | b[13];
  return true;
}

void accelAngles(int16_t ax, int16_t ay, int16_t az, float &p, float &r) {
  // degrees; pitch = nose up/down, roll = bank left/right
  p = atan2f(-(float)ax, sqrtf((float)ay * ay + (float)az * az)) * 180.0f / PI;
  r = atan2f((float)ay, (float)az) * 180.0f / PI;
}

void setup() {
  Serial.begin(115200);
#if defined(ESP32)
  Wire.begin(21, 22);
#else
  Wire.begin();          // STM32duino defaults: Nucleo D14/D15, Blue/Black Pill PB7/PB6
#endif
  Wire.setClock(400000);

  writeReg(0x6B, 0x00);   // PWR_MGMT_1: wake up
  writeReg(0x1A, 0x03);   // CONFIG: digital low-pass ~44 Hz (less jitter)
  writeReg(0x1B, 0x00);   // GYRO_CONFIG: +-250 deg/s  -> 131 LSB per deg/s
  writeReg(0x1C, 0x00);   // ACCEL_CONFIG: +-2 g
  delay(100);

  // Gyro bias: keep the board still for ~1 second after power-up.
  int16_t ax, ay, az, gx, gy, gz;
  long sx = 0, sy = 0; int n = 0;
  for (int i = 0; i < 200; i++) {
    if (readRaw(ax, ay, az, gx, gy, gz)) { sx += gx; sy += gy; n++; }
    delay(5);
  }
  if (n == 0) {
    while (true) { Serial.println("# MPU6050 not found - check wiring and address"); delay(1000); }
  }
  gyroBiasX = (float)sx / n;
  gyroBiasY = (float)sy / n;

  readRaw(ax, ay, az, gx, gy, gz);
  accelAngles(ax, ay, az, pitch, roll);
  lastMicros = micros();
  Serial.println("# Tilt Pilot controller ready");
}

void loop() {
  static uint32_t lastSend = 0;
  int16_t ax, ay, az, gx, gy, gz;
  if (!readRaw(ax, ay, az, gx, gy, gz)) return;

  uint32_t now = micros();
  float dt = (now - lastMicros) / 1e6f;
  lastMicros = now;

  float ap, ar;
  accelAngles(ax, ay, az, ap, ar);
  float rateRoll  = (gx - gyroBiasX) / 131.0f;   // deg/s around X
  float ratePitch = (gy - gyroBiasY) / 131.0f;   // deg/s around Y

  // Complementary filter: gyro for fast moves, accelerometer to stop drift
  roll  = ALPHA * (roll  + rateRoll  * dt) + (1 - ALPHA) * ar;
  pitch = ALPHA * (pitch + ratePitch * dt) + (1 - ALPHA) * ap;

  if (millis() - lastSend >= PERIOD_MS) {
    lastSend = millis();
    Serial.print(pitch, 1);
    Serial.print(',');
    Serial.println(roll, 1);
  }
  delay(2);
}
