# LensStudio AI — Architecture (`replica-architect`)

- **Package:** `com.lensstudio.ai` (`minSdk = 24`, `targetSdk = 35`, Kotlin)
- **Zero paid backend required:** Runs completely offline on-device using pure Kotlin bitmap processing (`ImageEnhancer.kt`).
- **Modules:**
  - `StudioTheme.kt` — Exact `#101110` / `#191b18` / `#d3f36b` palette + Arabic RTL / English strings.
  - `ImageEnhancer.kt` — On-device DSP pipeline (edge-preserving denoise, unsharp-mask sharpen, auto-levels contrast, vibrance, warmth, exposure, 2x upscale, 5 scene presets).
  - `BeforeAfterView.kt` — Custom high-FPS Canvas view with draggable vertical split handle, `BEFORE` & `AI ENHANCED` badges, pinch/fit scaling, and smooth clipping.
  - `HistoryStore.kt` — JSON persistence for recent enhanced images and user preferences (language, optional custom AI API endpoint).
  - `MainActivity.kt` — Studio Home, Enhance Editor, Fine-Tune BottomSheet, Export/Save/Share sheet, History sheet, and Settings sheet.
- **CI Build:** `.github/workflows/build-apk.yml` compiles `LensStudioAI-debug.apk` on GitHub Actions.
