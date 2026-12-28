# Session Log

## Current State
- [x] Изоляция `Site::TextureBlock` от BDA `VkBuffer`, откат `E3`, защита `Laid::DmaBuf`, компромисс `F4` (`<= 4 MiB` + `MappedOvers 64 MiB`), исключение bufferless `TextureBlock` из D3 BDA-давления, тюнинг `MemAvailable`/`IDLE_EVENTS` (`9faea1c6`, `f0f187b9`, `49c2e39d`)
- [x] Явный переключатель частоты `120 Гц` / `60 Гц`, фикс LTPO-осцилляции `120↔60 Гц` в `MainActivity`/`PanelView` и `FIXED_SOURCE` на 60 Гц (`6cbbb095`)
- [x] Фикс `#3647` в `writes_ordered()`, Android-кап `recommendedMaxWorkingSetSize` до `1 GiB` (`maxBufferLength = 768 MiB`), 5 счётчиков причин рестартов (`2add467e`, `versionCode=2469`) и 120 Гц диагностический прогон (доказано: 100% / `21 955` рестартов в минуту — `feedback_move_beyond`, т.е. render-pass blur)
- [ ] Выяснить причину отказов `CA_DISABLE_COMPUTE_BLUR=0` (467 failed CB на V2 в `docs/baseline.md`) — главный рычаг для разгрузки PowerVR на 120 Гц / Control Center / App Library
- [ ] Разобраться с пиком `2.38 GiB` (`3.04 GiB` held) живых текстур (iOS видит `11.3 GiB` RAM хоста в `ikernel` и игнорирует мягкий `1 GiB` working set)
- [ ] Убрать 5 временных диагностических счётчиков `rt-interrupt-*` перед финальной стабилизацией
- [!] Краш `libsrv_um.so` (`SyncUtilSubmitDataDestroy` `free(-1)`) при открытии Camera HAL под нехваткой RAM — вендорный баг драйвера PowerVR `26.1@6967606`

---

## 2026-12-28 00:16 UTC
- **Сделано:**
  - Коммиты в `iFrankel` (`main`): `9faea1c6` (изоляция `TextureBlock` от BDA, откат `E3`, защита `Laid::DmaBuf`, `F4`), `6cbbb095` (явный выбор `120/60 Гц`, фикс LTPO `120↔60 Гц`, `FIXED_SOURCE` на 60 Гц), `f0f187b9` (исключение bufferless `TextureBlock` из D3 BDA-давления), `49c2e39d` (`MappedOvers 64 MiB`, пороги `MemAvailable`/`IDLE_EVENTS`, метрика `rt-texture-block-bytes-most`, `2 GiB` working-set cap), `2add467e` (фикс `#3647` в `writes_ordered()`, кап `recommendedMaxWorkingSetSize` до `1 GiB`, 5 счётчиков `rt-interrupt-*`).
  - Сборка `apk.yml` `52191851324` (`reuse_ios_cache=true`) и установка на Pixel 10: `dev.idroid.panel` `0.9-1762-g2add467e` (`versionCode=2469`).
  - Замеры: 60 Гц (`49c2e39d`) — `55–61 FPS @ 4.1–5.7 мс`, 0 скачков LTPO; 120 Гц (`2add467e`, холодный кэш) — `50.5 FPS` медиана (`max 87.1`), `0 dropped`, `0 rt-refused-vulkan`, `0 in-pass barriers`, `rt-private-remade-after-frees 14`, `rt-shared-flush-ns 349 мс`; диагностика рестартов показала `rt-interrupt-feedback-move-beyond = 21 955 / 21 955` за 2-ю минуту (`own-pixel-clean = 0`, `own-pixel-owed = 0`, `ordered-beyond = 0`).
- **Решения / идеи / техдолг:**
  - Повторно не трогаем `OpColorAttachmentReadEXT` для `own_pixel` (в Stage 3B давал регрессию GPU в 2.7×, а `own_pixel` рестартов сейчас ровно `0`).
  - Главные рычаги: найти и устранить причину 467 failed CB при `CA_DISABLE_COMPUTE_BLUR=0`, проверить видимую гостю RAM в `ikernel` (`11.3 GiB` против пика `2.38 GiB` живых текстур), затем убрать 5 временных счётчиков `rt-interrupt-*`.
- **Трения / улучшения процесса:**
  - `agy-fast_fast.run_checks` падает с `EACCES` на `/data/data/com.termux/files/usr/bin/sh` — использовать `run_command`.
  - `cargo test -p reims-vgpu-vulkan --lib` падает в предсуществующем `death.rs:2797`; `api_signatures` имеет 17 старых расхождений iFrankel (все 5 новых `interrupt_*` совпали).
  - Переустановка APK сбрасывает кэш шейдеров (`1 523` трансляций) и искажает сравнение 120 Гц прогонов без прогрева.
- **Файлы:** `gpu/patches/metal2vulkan/*`, `gpu/patches/reims-vgpu/*`, `app/src/dev/idroid/panel/Gpu.java`, `app/src/dev/idroid/panel/MainActivity.java`, `app/src/dev/idroid/panel/PanelView.java`, `app/src/dev/idroid/panel/SettingsActivity.java`, `app/jni/display.c`, `app/res/values/strings.xml`, `app/res/values/settings_help.xml`, `app/res/values-ru/strings.xml`, `app/res/values-ru/settings_help.xml`, `tests/host/test_cpu_refresh_limit.py`, `session-log.md`.
