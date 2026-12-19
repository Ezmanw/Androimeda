# Androimeda

Run a full Android 16 inside your Android phone.

Androimeda boots an Android userspace (an arm64 [redroid](https://github.com/remote-android/redroid-doc) image)
in its own Linux namespaces on your phone's **own kernel**. Nothing is emulated and there is no hypervisor:
guest code runs directly on the CPU.

## Requirements

- arm64 phone, Android 12+ host (built for Android 16)
- **Root** via Magisk, KernelSU or APatch
- A kernel with **binderfs** (`CONFIG_ANDROID_BINDERFS`). The app checks this on launch.

## Features

- Android 16 / 15 / 14 / 13 guests. One system image is shared by every instance of a version, and each instance gets its own `/data`.
- Guest screen = host safe area, so nothing is cropped and nothing sits under the camera cutout.
  Native density and full panel refresh rate.
- Hardware H.264 decode straight to a SurfaceView, low-latency audio, multi-touch, hardware keyboard,
  mouse scroll, two-way clipboard. The host back gesture goes to the guest.
- Material 3 Expressive UI with dynamic color (your wallpaper palette) and shared-element transitions.

## How it works

| Piece | File |
|---|---|
| Root runtime: namespaces, binderfs, veth networking with NAT | `app/src/main/assets/androimeda.sh` |
| OCI image pull (Docker Hub, arm64, sha256-verified) | `engine/ImagePuller.kt` |
| Display/input/audio over the guest's adbd using the scrcpy 3.3.1 server | `engine/scrcpy/` |
| Instances and state | `data/Instances.kt` |
| UI | `ui/` |

Each guest gets `10.88.N.2` on a veth pair. Runtime files live in `/data/adb/androimeda`.

## Not yet implemented

- **Sensor, camera and vibration passthrough.** The guest image has no HALs for these. They need custom
  guest HALs that receive data from the host app.
- **GPU acceleration.** Phones don't expose a DRM render node, so guests render with SwiftShader (on the CPU).
  2D apps are fine, but 3D is slow.
- **Magisk inside the guest.** Guests are userdebug builds, so `adb root` works inside them, but Magisk itself isn't installed.
- Not yet tested on a device.

## Build

```
./gradlew assembleRelease
```
