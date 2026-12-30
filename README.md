# AWE — Android Wallpaper Enhancement

An open-source Android project for creating spatial wallpapers from ordinary photos using on-device depth estimation, depth-aware rendering and motion-based parallax.

## Current milestone: photo-to-depth prototype

- Import a photo through Android's system photo picker.
- Generate a relative-depth map locally with MiDaS v2.1 Small and TensorFlow Lite.
- Preview the original photo and generated depth map.
- Save the depth map in the app's app-specific external storage.

Inference runs only when a photo is processed, not continuously in the wallpaper service.

## Build

GitHub Actions downloads the model during the build and produces a debug APK. Open **Actions → Build AWE Android APK → latest successful run → Artifacts**.

For a local build, place the MIT-licensed MiDaS v2.1 Small Lite model at `app/src/main/assets/midas_small.tflite`, then run `gradle assembleDebug`.

## Model notes

MiDaS predicts relative inverse depth, not real-world distance. The prototype uses a 256 × 256 model input. The model is downloaded from Intel's public Kaggle model listing during CI, rather than committed as a large binary.

## Roadmap

1. Photo import and depth-map generation.
2. Depth cleanup, edge-aware refinement and foreground/background handling.
3. Spatial renderer with perspective displacement and background hole filling.
4. Motion input with sensor capability detection and touch fallback.
5. Android live wallpaper service and battery/performance tuning.

The Samsung Galaxy A05 is the first target device. Performance claims will be made only after real-device testing.