# Engine Sim for Android

An experimental Android port of [engine-sim](https://github.com/ange-yaghi/engine-sim) by Ange Yaghi, a real-time combustion engine simulator that generates engine sound.

## Features

- Real-time engine simulation with audio (Oboe)
- Tachometer, speedometer, gear indicator and animated pistons
- Gas, brake and clutch pedals, ignition and starter
- Custom engines from .mr files just like the original

## Rotary Engines
- As the original engine-sim became closed source before the implementation of rotary engines, I couldn't get my hands on the code.
- The game has rotary engine support even with custom engines import.
- The visuals and mainly the sounds needs some finishing touches.

## How to drive

1. Turn on **IGN**, then hold **START** until the engine fires.
2. Hold the **clutch** fully down and tap **GEAR +**.
3. Release the clutch gradually while applying gas.

Slide higher on a pedal to press it harder.

## Custom engines

Tap **MENU** and choose a mr file. All fields are required, and out-of-range values are clamped.

## Build from source

You need JDK 17 and the Android SDK, NDK and CMake.

```bash
cd android
./gradlew assembleDebug
```

The APK is written to `android/app/build/outputs/apk/debug/`.

## Limitations
- The interface is much simpler than the desktop version.
- Might get laggier on some phones as cylinder count goes up.
- Not a complete port as some feature are still to be implemented.

## Credits

Ported with the help of Claude Sonnet 5.6.
The simulator and [constraint solver](https://github.com/ange-yaghi/simple-2d-constraint-solver) are by Ange Yaghi. See `LICENSE` for terms. This port is unofficial.
