# Third-party notices

Tellygram itself is licensed under GPL-3.0 (see [LICENSE](LICENSE)). The
following third-party components are used or bundled by the app; each keeps
its own licence and copyright.

| Component | Licence | Source |
|---|---|---|
| AndroidX / Jetpack Compose / Media3 | Apache-2.0 | https://cs.android.com/androidx/platform/frameworks/support |
| Kotlin, kotlinx.coroutines | Apache-2.0 | https://github.com/JetBrains/kotlin |
| Coil | Apache-2.0 | https://github.com/coil-kt/coil |
| ZXing core | Apache-2.0 | https://github.com/zxing/zxing |
| TDLib (`libtd`, `libtdjni.so`, bundled OpenSSL and C++ runtime libraries) | Boost Software License 1.0 (TDLib); upstream licences for the bundled libraries | https://github.com/tdlib/td , https://github.com/TGX-Android/tdlib |
| **NextLib** (`nextlib-media3ext`) | **GPL-3.0** | https://github.com/anilbeesetti/nextlib |
| FFmpeg libraries bundled by NextLib | LGPL-2.1-or-later | https://github.com/FFmpeg/FFmpeg , https://github.com/anilbeesetti/nextlib |
| libc++_shared.so | Apache-2.0 with LLVM exception | https://github.com/llvm/llvm-project |

NextLib and its FFmpeg/native libraries are distributed under their own
licences; the corresponding source is available at the upstream projects
linked above. License files and notices shipped inside the AARs are retained
by the build.
