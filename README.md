# LumiaMoonCam (Android Camera2 API)

Minimalist Nokia Lumia / Metro-styled Android camera app (Kotlin + Jetpack Compose + Camera2 API) built for handheld low-light multi-frame stacking, **FITS** linear master export, and a live **Realism ↔ Dream** slider that lifts moonlit scenes toward bright daylight.

## Core Equations Implemented (`ExposurePhysics.kt`)

1. **1/3 Max Shutter Speed (Handheld Safe)**
   $$t_{\text{frame}} = \min\!\left(\frac{t_{\text{hw\_max}}}{3},\; t_{\text{handheld}}\right)$$
   where $t_{\text{hw\_max}}$ is read directly from `SENSOR_INFO_EXPOSURE_TIME_RANGE` and $t_{\text{handheld}}$ accounts for 35mm-equivalent focal length and optical stabilization (`LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION`).

2. **Scene Brightness & Daylight Lift**
   $$\text{EV}_{100} = \log_2\!\left(\frac{N^2}{t}\right) - \log_2\!\left(\frac{\text{ISO}}{100}\right) + \log_2\!\left(\frac{Y_{\text{med}}}{0.18}\right)$$
   $$\Delta\text{EV} = \text{EV}_{\text{target}}(d) - \text{EV}_{100}, \qquad G_{\text{lift}} = 2^{\Delta\text{EV}}$$
   As the **Realism ↔ Dream** slider $d \in [0, 1]$ rises, $\text{EV}_{\text{target}}$ sweeps from `4.5` (realistic night recovery) to `11.5` (sunny-day appearance under moonlight).

3. **Noise Reduction & Handheld Sample Count**
   $$\text{SNR}_1 = \frac{S}{\sqrt{S + \sigma_r^2}}, \qquad \text{SNR}_N = \sqrt{N}\,\text{SNR}_1$$
   $$N = \left\lceil \left(\frac{\text{SNR}_{\text{goal}}(d)}{\text{SNR}_1}\right)^2 (1 + \alpha_{\text{align}}) \right\rceil$$
   Clamped to `4..48` frames for practical handheld capture.

## Image Pipeline (`ImageStacker.kt` + `FitsWriter.kt`)

- Captures a burst of JPEGs via Camera2 (`CONTROL_AE_MODE_OFF` with manual `t_frame` / ISO on `FULL` and `LEVEL_3` devices, automatic `+2 EV` AE fallback on `LIMITED` / `LEGACY` phones).
- Linearizes sRGB frames ($c^{2.2}$), aligns each frame to the reference using subsampled SAD block matching, and combines with Huber-like outlier weighting to reject motion ghosting.
- Optionally writes the linear 3-plane **16-bit FITS** master (`Pictures/LumiaMoonCam` for `.jpg`, `Documents/LumiaMoonCam` for `.fit`) compatible with Siril, DeepSkyStacker, ASTAP, and Python `astropy`.
- Develops the final JPEG with a blend of **Reinhard** (realism) and **`asinh` logarithmic stretch** (dream), daylight white-balance shift, and subtle dreamy bloom.

## Build the APK via GitHub Actions (No Local SDK Needed)

1. Unzip `LumiaMoonCam.zip` and push the folder contents to a new GitHub repository.
2. Open the **Actions** tab — `.github/workflows/build-apk.yml` automatically builds using **JDK 17 + Gradle 8.7**.
3. Download **`LumiaMoonCam-debug-apk`** (`app-debug.apk`) and install it on your Android phone.
