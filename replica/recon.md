# LensAI (`lensai.pro`) — Clean-Room Recon Map

**Source:** Public website https://lensai.pro and its public stylesheet `/static/css/site.css`
**Target Platform:** Android (Kotlin, `minSdk = 24`, `targetSdk = 35`)
**Workflow:** `Jakeschincariol/replica-skill` (`recon -> architect -> design -> build -> diff`)

## Screen Inventory

| ID | Screen | Trigger | Purpose | Key Components |
| --- | --- | --- | --- | --- |
| S01 | Studio Home | App launch | Pick photo from gallery/camera, view recent enhanced history, quick scene chips | Brand header (`LensStudio AI`), hero before/after demo card, Pick Photo & Camera buttons, recent history strip |
| S02 | Enhance Editor | After picking photo | Interactive Before/After split slider, one-tap AI Auto Enhance, 5 scene presets (Landscape, Architecture, Product, Portrait, Night), 2x Upscale | `BeforeAfterView` draggable split slider, `BEFORE` / `AI ENHANCED` badges, preset chips, Enhance CTA button |
| S03 | Manual Fine-Tune Sheet | Sliders tab | Fine-tune Sharpness, Denoise, Contrast, Exposure, Vibrance, Warmth, Clarity in real time | Rounded bottom sheet with lime-accent sliders, Reset button, instant preview |
| S04 | Export & Save Sheet | Save button | Choose format (JPEG/PNG), quality (80/90/100%), resolution (1x / 2x), save to Pictures/LensStudio, Share | Quality chips, format toggle, Save to Gallery, Share sheet |
| S05 | History Sheet | History tab | Browse locally saved enhanced images with timestamp, reopen or delete | Recycler/list cards, empty state, delete action |
| S06 | Settings & API Sheet | Gear button | Switch language (Arabic RTL / English), optional custom AI backend endpoint (BYO key), storage clear | Dark studio cards, toggles, custom endpoint URL input |

## User Flows

- **F01 One-tap enhance:** `S01 -> Pick Photo -> S02 -> AI Enhance -> drag split slider -> S04 Save`
- **F02 Camera capture enhance:** `S01 -> Camera -> S02 -> choose Night/Portrait preset -> S04 Share`
- **F03 Fine-tune:** `S02 -> Sliders -> adjust Sharpness/Denoise/Color -> Apply -> S04 Save`

## Out of Scope / Clean-Room Decisions

- **Paid server-side quota & promo codes (`200 ₽ / 2 USDT`, `50 PRO`)**: Replaced with **unlimited free on-device processing** so the user owns the app with zero recurring fees.
- **Proprietary server AI model**: Replaced with a fast pure-Kotlin on-device DSP pipeline (unsharp mask sharpening, bilateral-style noise smoothing, auto-levels contrast, vibrance/warmth grading, 2x bicubic upscale), plus an optional BYO-endpoint setting for future cloud AI integration.
