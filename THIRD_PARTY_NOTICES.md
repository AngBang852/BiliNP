# Third-party notices

BiliNP itself is distributed under the MIT License in [LICENSE](LICENSE). The
following third-party components are built into, linked by, or used to test the
project. Their own licenses continue to apply.

| Component | Version / revision | License | Evidence / notes |
| --- | --- | --- | --- |
| LSPlant | upstream `40cb19489f4bc2fae19907d7f924d6f58869e0a1` + BiliNP Android 16 overlay | LGPL-3.0 | License text: [licenses/LSPlant-LGPL-3.0.txt](licenses/LSPlant-LGPL-3.0.txt). Modified sources: [patches/lsplant-master](patches/lsplant-master/); build helper: [tools/build_lsplant.ps1](tools/build_lsplant.ps1). |
| Dobby | upstream `5dfc8546954ce3b3198132ab13fddb89ee92cdd7` / prebuilt 1.2 | Apache-2.0 | License text: [licenses/Dobby-Apache-2.0.txt](licenses/Dobby-Apache-2.0.txt). |
| xz-embedded | upstream `ae63ae3a36ed01724674e8f3d750dc47bf125410` | permissive ISC-style | License text: [licenses/xz-embedded-COPYING.txt](licenses/xz-embedded-COPYING.txt). |
| AndroidX Core / Material Components / Media3 / Graphics Shapes | versions declared in app/build.gradle.kts | Apache-2.0 | Upstream artifacts. |
| Kotlin standard library / kotlinx.coroutines | versions resolved by Gradle | Apache-2.0 | Upstream artifacts. |
| Gson | version resolved by Gradle | Apache-2.0 | Upstream artifact. |
| libxposed API / interface / service | 102.0.0 | Upstream license not re-verified in this change | Bundled JARs in app/libs; see upstream project for license terms. |
| ARSCLib | 1.4.0 | Upstream license not re-verified in this change | Resolved from Maven. |
| DexKit | 2.2.0 | Upstream license not re-verified in this change | Resolved from Maven; bundles libdexkit.so for four ABIs. |
| apksig-only.jar | Android SDK build-tools derived, exact version not recorded | Apache-2.0 (upstream Android SDK) | Local JAR in app/libs; provenance should be recorded by the release owner. |
| JUnit 4 / Hamcrest | 4.13.2 / 1.3 | Eclipse Public License 1.0 / BSD-style | Test-only JARs in app/libs; their JARs embed license files. |

Notes for redistributors:

- LSPlant is LGPL-3.0, not MIT. Keep its license notice, the modified source,
  and the scripts needed to rebuild `liblsplant.so` available. Verify relinking
  obligations for the combined Zygisk/patch binaries with legal counsel before
  distributing release artifacts.
- This file records license evidence found in the workspace; it is not a legal
  opinion. Components marked "not re-verified" must be checked against their
  upstream license texts before a public release.
