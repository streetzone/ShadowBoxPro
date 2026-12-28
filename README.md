# ShadowBox Pro — Android Paper Shadow Lamp Maker

100% offline Android app to convert **any photo** (color or black & white) into a **printable multi-sheet paper shadow box lamp** with:

- **Photo → B&W Cutout Modes**: Silhouette, High-Contrast Portrait, and Sketch Outline
- **Target Shadow Area Size**: Choose `30×30 cm` to `200×200 cm` table/floor projection
- **Multi-Page Poster Tiling**: `1`, `2`, `4`, `8`, or `16` sheets (`A4`, `A3`, `Letter`, `Legal`)
- **Exact Light Distance Calculator**: LED height from table, wall center distance & top rim clearance
- **On-Paper Guidance on Every Sheet**: Cutting/folding legend, LED height line, step-by-step instructions, alignment crosshairs, and a `50 mm` scale check ruler
- **Native Android Export**: Print / Save PDF, download high-res PNG/SVG to `Downloads/ShadowBoxPro`, and 1-tap Share to WhatsApp/print shop

## Build APK Automatically with GitHub Actions

1. Create a new GitHub repo (e.g. `ShadowBoxPro`).
2. Push this folder to `main`.
3. Open **Actions → Build ShadowBox Pro APK** and download the `ShadowBoxPro-debug-apk` artifact after ~90 seconds.

### Termux Quick Push (HTTPS)

```bash
unzip -o ~/storage/downloads/ShadowBoxPro_Android.zip -d ~/ && cd ~/ShadowBoxPro && git init -b main && git add . && git commit -m "Initial ShadowBox Pro APK" && git remote add origin https://github.com/YOUR_USERNAME/ShadowBoxPro.git && git push -u origin main
```

(If Termux asks for login or gives `403`, run `pkg install gh -y && gh auth login` first.)
