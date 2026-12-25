# LensStudio AI (Android)

Kotlin / View-based photo enhancement app, package `com.lensstudio.ai`.

- On-device processing only: exposure, contrast, vibrance and warmth grading, an edge-aware
  smoothing pass, unsharp-mask sharpening, and an optional 2x upscale. No model, no network calls.
- Before/after split view, six scene presets, manual fine-tune sliders, JPEG/PNG export to
  `Pictures/LensStudio`, share sheet, local history.

## Build

Signed release builds run on GitHub Actions (`.github/workflows/build-apk.yml`), which reads
`versionCode`/`versionName` from the built APK, runs emulator checks on API 30 and API 34, and
publishes the APK on the tag `v{versionName}-{versionCode}`. Published tags are never overwritten.

Locally: `gradle assembleDebug`.

The release keystore is not in this repo. It lives in the private repo `9nndr/lensstudio-ai-signing`
and in this repo's Actions secrets (`KEYSTORE_B64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`).
Every future build must use it or updates will not install over an existing install.

## Note on "AI"

The enhancement is a local image-processing pipeline, not a machine-learning model. The optional
custom API URL in Settings is stored but not used by any code path yet.
