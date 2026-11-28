# Third-party licenses and attribution

This project bundles or derives from the following third-party works.

## DeepSeek Harness (MIT)

- Source: https://github.com/deepseek-ai/deepseek-harness
- License: MIT, Copyright (c) 2026 DeepSeek (see `LICENSE`).
- The web client, WebWorker runtime, and VFS image under `app/src/main/assets/` are
  built from this upstream source at tag `0.2.2-rc.5` (commit hash `d520262a`).

## Shizuku — ADB protocol stack (Apache 2.0)

- Source: https://github.com/RikkaApps/Shizuku
- License: Apache License 2.0.
- Files under `app/src/main/java/ai/deepseek/dsh/android/host/adb/` (AdbProtocol,
  AdbMessage, AdbClient, AdbKey, AdbMdns, PairingContext) are a minimal reimplementation
  of the relevant ADB/wireless-pairing protocol logic.
- Full attribution and the list of local modifications are in
  `app/src/main/java/ai/deepseek/dsh/android/host/adb/ATTRIBUTION.txt`.
- The `libadb.so` native libraries (arm64-v8a, armeabi-v7a, x86, x86_64) under
  `app/src/main/jniLibs/` are built from Shizuku sources and remain Apache 2.0.

## Community plugins

Community plugins installed at runtime (e.g. `dsh-connect-workbuddy`, `dsh-pet`,
`billion-context`) are **not** redistributed in this repository. They are fetched from
their respective npm/GitHub sources at install time and keep their own licenses.

## Screenshots

`shots/` contains screenshots of this Android port and may be used to promote the project.
