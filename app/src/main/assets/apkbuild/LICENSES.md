# Toolchain component provenance / licenses

All components are redistributable open-source artifacts. Verify against upstream
license texts before shipping a public release; this file records the source URLs
used during preparation.

| Component | Upstream | Source URL | Upstream license |
|---|---|---|---|
| `bin/aapt2` (arm64 ELF, 3,595,544 B) | AOSP aapt2 2.20 / android-16.0.0_r4, packaged by Termux 16.0.0.4-4 | `https://packages.termux.dev/apt/termux-main/pool/main/a/aapt2/aapt2_16.0.0.4-4_aarch64.deb` | Apache-2.0 (AOSP) |
| `lib/libabsl_*.so` (92 files) | Abseil-Cpp 20260817.0 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/a/abseil-cpp/abseil-cpp_20260817.0_aarch64.deb` | Apache-2.0 |
| `lib/libprotobuf.so`, `libutf8_*` | Protocol Buffers 36.2 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/libp/libprotobuf/libprotobuf_2:36.2-1_aarch64.deb` | BSD-3-Clause |
| `lib/libfmt.so` | fmt 12.2.1 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/f/fmt/fmt_1:12.2.1_aarch64.deb` | MIT |
| `lib/libc++_shared.so` | LLVM libc++ 30 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/libc/libc++/libc++_30_aarch64.deb` | Apache-2.0 WITH LLVM-exception |
| `lib/libzopfli.so`, `libzopflipng.so` | Zopfli 1.0.3 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/libz/libzopfli/libzopfli_1.0.3-5_aarch64.deb` | Apache-2.0 |
| `lib/libexpat.so*` | expat 2.11.0 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/libe/libexpat/libexpat_2.11.0_aarch64.deb` | MIT |
| `lib/libpng*.so` | libpng 1.6.59 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/libp/libpng/libpng_1.6.59_aarch64.deb` | libpng license |
| `lib/libz.so*` | zlib 1.4 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/z/zlib/zlib_1.4_aarch64.deb` | zlib license |
| `ecj.jar` (pre-dexed, ECJ 3.18.0) | Eclipse JDT ECJ 1:4.12-5 (Termux) | `https://packages.termux.dev/apt/termux-main/pool/main/e/ecj/ecj_1:4.12-5_all.deb` | EPL-1.0 (verify before distribution) |
| `android.jar` (3.9 MB API stubs, from ECJ package) | Android SDK stubs, repackaged by Termux | same ECJ `.deb` above | Apache-2.0 (AOSP) |
| `d8.dex`, `d8_classes2.dex` | R8/D8 8.10.9-dev from Android SDK build-tools 36.0.0 (`lib/d8.jar`, 17,998,582 B) converted locally with D8 `--lib android.jar --min-api 26` | Local SDK `C:\Users\MECHREVO\AppData\Local\Android\Sdk\build-tools\36.0.0` | Apache-2.0 |
| `apksigner.dex` | apksigner from build-tools 36.0.0 (`lib/apksigner.jar`, 1,100,545 B) converted locally | same SDK path | Apache-2.0 |
| `framework-res.apk` | `resources.arsc` extracted from SDK platform android-35 `android.jar` and re-zipped with DEFLATE | `D:\dsh plus\android\.android-sdk\platforms\android-35\android.jar` | Apache-2.0 (AOSP) |
| `zipadd.dex` | Purpose-built 2,980 B Java utility (source in report) compiled with javac + D8 | purpose-built | Apache-2.0-equivalent (owns code) |
| `debug.p12` | Generated with `keytool -storetype PKCS12`, alias `androiddebugkey`, password `android` | purpose-built | n/a (development key — replace in production) |

Termux package index used for discovery:
`https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages.gz`
