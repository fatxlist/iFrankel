<p align="center">
  <img src="assets/ifrankel.png" width="128" height="128" alt="iFrankel">
</p>

<h1 align="center">iFrankel</h1>

<p align="center">
  Run <strong>iOS 27.2.1</strong> in an Android app on the <strong>Google Pixel 10</strong>.<br>
  Keep Android installed. No root or flashing required.
</p>

<p align="center">
  <strong><a href="https://github.com/fatxlist/iFrankel/releases/download/beta/iDroid-beta.apk">Download beta APK</a></strong> ·
  <a href="https://github.com/fatxlist/iFrankel/releases/download/beta/iDroid-beta.apk.sha256">SHA-256</a> ·
  <a href="https://github.com/fatxlist/iFrankel/releases/tag/beta">Release notes</a>
</p>

iFrankel is an experimental fork of [iDroid](https://github.com/tiann/iDroid) for the
**base Pixel 10** (`frankel`). It runs ARM64 code directly on Tensor G5 and translates
Metal graphics to Vulkan for the Pixel’s PowerVR GPU. For other phones, see the upstream project.

[Setup](#setup) · [Controls and files](#controls-and-files) · [Troubleshooting](#troubleshooting) · [Build from source](#build-from-source) · [Documentation](#documentation)

## Before you download

| Check | Pixel 10 target |
| --- | --- |
| Free storage | **50 GB** on your phone |
| Firmware download | **11.4 GB** from Apple, or use a matching local IPSW |
| Android | Android 17 (SDK 37) with 4 KiB memory pages |
| Hardware | Tensor G5, 12 GB RAM, PowerVR DXT-48-1536 with Vulkan 1.4 |

The APK contains no Apple firmware. You are responsible for complying with Apple’s license.

## Setup

> [!WARNING]
> **Already using iDroid?** This fork shares the package name `dev.idroid.panel` with
> upstream. Android checks the signing key and version before allowing an update.
> Back up your files before uninstalling. Uninstalling erases the app’s local iOS data.

### Install the APK

Open [iDroid-beta.apk](https://github.com/fatxlist/iFrankel/releases/download/beta/iDroid-beta.apk)
on your Pixel and approve installation. Look for **iDroid** in the app drawer.

<details>
<summary>Verify the download and install from a computer</summary>

Save the APK and its [checksum](https://github.com/fatxlist/iFrankel/releases/download/beta/iDroid-beta.apk.sha256)
in the same directory. Enable USB debugging, connect only your Pixel and run these commands
from the download directory.

```sh
shasum -a 256 -c iDroid-beta.apk.sha256
adb devices
```

Continue only if the checksum reports `OK` and the Pixel’s status is `device`.

```sh
adb install -r iDroid-beta.apk
```

</details>

<details>
<summary>Get a build for a specific commit</summary>

The beta can lag behind `main`. Sign in to GitHub, find the commit in
[APK builds from main](https://github.com/fatxlist/iFrankel/actions/workflows/apk.yml?query=branch%3Amain)
and open a successful run. Download the `iDroid-<short SHA>` artifact before it expires.
The ZIP contains the APK and its own checksum.

</details>

### Start iOS for the first time

1. Open **iDroid**, select **iPhone** and run the device checks.
2. Follow the setup prompts to turn on **Disable child process restrictions** in Android
   Developer options and allow background activity for iDroid.
3. Download **iOS 27.2.1** for iPhone 14 (`iPhone14,7`, build `24B156`) or select
   `iPhone14,7_27.2.1_24B156_Restore.ipsw` on your phone. Interrupted downloads can resume.
4. Wait for iDroid to unpack the firmware and open the iOS Home Screen. The first boot
   can take several minutes. If it stalls, [save the logs](#troubleshooting) before retrying.

## Controls and files

| Task | Steps |
| --- | --- |
| Go to the iOS Home Screen | Press Android Back, or swipe in from the right with **Right-edge back gesture goes Home** enabled. |
| Check internet access | Open a page in Safari. iOS shares Android’s connection even when it shows no service. |
| Adjust speaker volume | Use the Pixel’s volume keys. |
| Install an app from Android | Open an unencrypted `.ipa` or IPA-format `.tipa` with **Install IPA with iDroid**. Encrypted App Store downloads cannot run. |
| Install from iOS Files | Enable **iDroid Assistant** in settings, share the file from Files and confirm installation. |
| Share a folder (experimental) | Choose **Shared Android folder** in settings, grant read access and connect in iDroid Assistant. Downloaded copies stay in iOS. |

### Getting back to Android

Leave iDroid the way you leave any app, with the Android home gesture or the recents button, then long press the iDroid icon on your home screen, open Settings, and scroll to the bottom of the first page. **Shut down all instances** stops the running systems, the GPU host and the background service, then closes the app, and you are back on Android. Apps and data stay where they are.

The Android back button will not do it. On iPhone it sends the iOS home command, which keeps you inside.

Swiping the app away is not the same thing either. iOS keeps running in the background until you shut it down, unless you turn on **Shut down iOS on swipe** under Settings, Navigation and input.

If you want the space back rather than a way out, delete the system instead: Settings, Device, **Delete a system**.

## Troubleshooting

**Startup stalled or the app crashed?** Before starting iOS again, long-press the
iDroid icon and choose **Settings → Share logs**. A new boot replaces the current log.
The ZIP may include only the last 64 KiB of the previous log. Review the ZIP for private information before attaching it to a
[bug report](https://github.com/fatxlist/iFrankel/issues/new). Include the APK
version or commit, your Android build and steps to reproduce the problem.

Check [known issues](KNOWN-ISSUES.md) for current limitations and workarounds.

<details>
<summary>Why does an app pause the first time it opens?</summary>

The PowerVR driver may pause to compile graphics pipelines when you first open a screen.
The pipeline cache lets it reuse that work on later visits. The Pixel display supports up
to 120 Hz, but frame rates vary with the app, GPU load and temperature.

See [Measuring frame rates](gpu/README.md#measuring-frame-rates) for instructions.

</details>

## How it works

Each iOS process runs as a Linux process inside the Android app sandbox.
`ikernel` handles guest system calls, Mach IPC and IOKit, with shared memory
keeping kernel state accessible across processes.

[reims-vgpu](https://github.com/steelbrain/reims-vgpu) and `metal2vulkan` translate
Metal commands to Vulkan. This fork includes [PowerVR patches](gpu/patches/),
a graphics pipeline cache and dedicated workers for display swaps.
The Android app supplies touch input, audio and motion sensor data.

## Build from source

For a local build with hardware rendering, use macOS with Xcode and the iOS SDK.
Set `ANDROID_HOME` and `ANDROID_NDK` for Android SDK Platform 37 and NDK 30.
Install the [build tools](docs/building.md) and [GPU prerequisites](gpu/README.md),
including Go 1.26 or later and the Rust toolchain for `aarch64-linux-android`.

See the [APK workflow](.github/workflows/apk.yml) for the build order and the
guest components used by CI. For local packaging, run `scripts/build-apk.sh` after
building or staging all components. Check its output for missing features before
installing with `adb install -r build/apk/idroid.apk`.

## Documentation

| Document | Contents |
| --- | --- |
| [docs/building.md](docs/building.md) | Building from source, deploying from a computer, and host-side firmware setup |
| [docs/development.md](docs/development.md) | Running tests, `ikernel` options, remote panel/audio tools, and debugging |
| [docs/architecture.md](docs/architecture.md) | System internals, Android app details, host links, and repository layout |
| [gpu/README.md](gpu/README.md) | Hardware rendering, GPU build, tests, and frame-rate benchmarks |
| [docs/gpu/README.md](docs/gpu/README.md) | GPU engineering notes and driver workarounds |
| [KNOWN-ISSUES.md](KNOWN-ISSUES.md) | Known issues and Pixel 10 GPU status |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Licensing rules, DCO sign-off, and clean-room policy |

## Legal

iDroid-frankel, a fork of iDroid, is an independent project, not affiliated with or endorsed by
Apple, Google, or the upstream iDroid project. iOS and iPhone are trademarks of Apple Inc.;
Android is a trademark of Google LLC.

This repository contains no firmware and no code of Apple's. `kernel/gen/` holds names of
system calls and MIG routines taken from the tables in Apple's open-source XNU;
`gpu/bundle/compat/` declares a few calls and records as those sources give them, and names
one class of the firmware's IOGPU framework, for the link.

The Android robot in the boot animation is reproduced or modified from work
created and shared by Google and used according to terms described in the
[Creative Commons 3.0 Attribution License](https://creativecommons.org/licenses/by/3.0/).
The apple is the project's own drawing.

## License

Copyright (C) 2026 the iDroid authors (each commit's author, in the git history).

iDroid-frankel is free software: you can redistribute it and/or modify it under the terms of
the GNU General Public License as published by the Free Software Foundation, either version 3
of the License, or (at your option) any later version ([LICENSE](LICENSE)). It is
distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the
implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. Each source file
names its license on its first line (`SPDX-License-Identifier`).

As section 7(e) of the GPL allows, the license grants no rights under trademark law to the
name "iDroid" or to the project's picture: see [TRADEMARKS.md](TRADEMARKS.md).

Other people's work in the repository and in the app stays under its own license:

- `gpu/patches/` holds changes to `reims-vgpu` and `metal2vulkan`, which are their authors'
  under the GNU GPL (version 2 or later) or LGPL (version 3 or later); the patches, and
  `gpu/bundle/compat/` that the bundle's build uses, carry those licenses
  (`GPL-2.0-or-later OR LGPL-3.0-or-later`). The app carries the two built from their
  sources at the commits `gpu/sources.lock` pins, with these patches.
- `tools/fwprep/aea/` is blacktop's, under the MIT license
  ([its LICENSE](tools/fwprep/aea/LICENSE)).
- `kernel/gen/unicode_names.inc` is data of the Unicode Character Database, under the
  Unicode License V3 ([its text](kernel/gen/UNICODE-LICENSE.txt)).

Contributions are under the license of the files they change, signed off under the
Developer Certificate of Origin: [CONTRIBUTING.md](CONTRIBUTING.md).
