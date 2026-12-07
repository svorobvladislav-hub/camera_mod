# UltraCam 50X v3.0 ULTRA (186 MB 6-Model Flagship Offline AI)

Максимальная офлайн-версия камеры для Android (Kotlin + Camera2 API + **6 встроенных ONNX-моделей общей массой ~186 МБ**). Никаких облаков, подписок и лимитов — всё вшивается в APK при сборке и работает на железе телефона.

## Что вшито внутрь APK (~186 МБ)
1. **`swinir_denoise.onnx` (~45 МБ)** — Vision Transformer **SwinIR-M** (чистит цифровой шум и «акварель» на зуме и в темноте до апскейла).
2. **`ultrasharp_4x.onnx` (67 МБ)** — легендарный **4x-UltraSharp FP32** (эталонная прорисовка текстур и деталей на 5x–50x).
3. **`realesrgan_x2plus.onnx` (67.2 МБ)** — полноценный **Real-ESRGAN x2plus RRDBNet** (идеальная чёткость 1x–4.9x для фото, лиц и текста).
4. **`exposure_under.onnx` + `exposure_over.onnx` (4.8 МБ)** — нейросетевое выравнивание теней и пересветов.
5. **`clear_reality_4x.onnx` (1.7 МБ)** — сверхбыстрый **FAST-режим** (переключатель `AI: ULTRA / FAST` прямо на экране камеры).

## Сборка APK бесплатно через GitHub Actions
1. Загрузи все файлы архива в репозиторий на GitHub.
2. Открой вкладку **Actions** → **Build UltraCam50X ULTRA APK (186MB Flagship Offline AI)**.
3. Скачай готовый `UltraCam50X-ULTRA-186MB-APK` из **Artifacts** и установи на телефон.
