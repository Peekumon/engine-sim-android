# Engine Sim for Android

An experimental Android port of [engine-sim](https://github.com/ange-yaghi/engine-sim) by Ange Yaghi, a real-time combustion engine simulator that generates engine sound.

## Features

- Real-time engine simulation with audio (Oboe)
- Tachometer, speedometer, gear indicator and animated pistons
- Gas, brake and clutch pedals, 5 gears, ignition and starter
- Custom inline engines (1–6 cylinders) from a JSON file

## Install

1. Open **Actions → Android APK** and pick the latest successful run.
2. Download **engine-sim-apk** under **Artifacts** and unzip it.
3. Install `app-debug.apk` on an arm64 device running Android 7.0 or newer.

Uninstall any older build first, as each CI build may be signed with a different key.

## How to drive

1. Turn on **IGN**, then hold **START** until the engine fires.
2. Hold the **clutch** fully down and tap **GEAR +**.
3. Release the clutch gradually while applying gas.

Slide higher on a pedal to press it harder.

## Custom engines

Tap **LOAD** and choose a JSON file. All fields are required, and out-of-range values are clamped.

```json
{
  "cylinders": 6,
  "bore_mm": 84,
  "stroke_mm": 89.6,
  "rod_mm": 135,
  "redline": 7500,
  "chamber_cc": 47,
  "flywheel_kg": 7
}
```

| Field | Range |
|---|---|
| `cylinders` | 1–6 |
| `bore_mm` | 50–110 |
| `stroke_mm` | 40–110 |
| `rod_mm` | 90–200 (at least 1.4 × stroke) |
| `redline` | 3000–10000 |
| `chamber_cc` | 20–100 |
| `flywheel_kg` | 2–30 |

Some combinations inside these ranges may not run well.

## Build from source

You need JDK 17 and the Android SDK, NDK and CMake.

```bash
cd android
./gradlew assembleDebug
```

The APK is written to `android/app/build/outputs/apk/debug/`.

## Limitations

- The original `.mr` engine scripts are not supported.
- Only inline engines are available.
- The interface is much simpler than the desktop version.

## Credits

The simulator and [constraint solver](https://github.com/ange-yaghi/simple-2d-constraint-solver) are by Ange Yaghi. See `LICENSE` for terms. This port is unofficial.
