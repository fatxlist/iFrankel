# Session Log

## Current State
- [x] Изоляция `Site::TextureBlock` от BDA `VkBuffer`, откат `E3`, защита `Laid::DmaBuf`, `F4`, `MappedOvers 64 MiB`, `MemAvailable`/`IDLE_EVENTS` (`9faea1c6`, `f0f187b9`, `49c2e39d`), переключатель `120/60 Гц` (`6cbbb095`), фикс `#3647` + `1 GiB` working-set cap + 5 счётчиков `rt-interrupt-*` (`2add467e`)
- [x] Диагностика 4 флагов `CA_DISABLE_*_COMPUTE*` и V2 на PowerVR `26.1@6967606` (0 failed CB, 0 артефактов; `COMPUTE_DOWNSAMPLE_BLUR=0` замедляет CC на +46.4% из-за 24 `Render↔Compute` переключений → оставить все 4 флага `=1`)
- [x] A/B `GlassPerf` (`scale=0.25`: +45% AppLib, −30.6% tex RAM), `390 pt @2` (+100% CC, +70% AppLib, −84.4% tex RAM), `Direct Display` × `Adaptive Phase` (`swap-to-pic med` `37.9 → 11.7 мс`), аудит `R1170x2628/LS` (628/995 сбрасывают scissor на `fixed_frag_lph_cph`) и пика `4.16 GiB` (`Places` 64 MiB + `hw.memsize` 11.3 GiB / `task_limit_bytes` 5.65 GiB)
- [x] Коммит `033f5851`: учёт применённых кадров в `app/jni/display.c`, включение `IDROID_DISPLAY_DIRECT=1` и `--adaptive-phase` (Android 13+) по умолчанию + `--no-adaptive-phase`, профиль `Native Performance` в `PhoneDisplay`/`SettingsActivity` (en/ru) + `PhoneDisplayTest`; CI `apk.yml` (`52281521046`) `success`, установка и smoke-тест на Pixel 10 (`direct app link`, `--adaptive-phase`, `120.0 Hz`, `0 dropped`, 0 крашей)
- [ ] Проверить кап `hw.memsize` / `task_limit_bytes()` (`mig.cpp:906`) и размер блока `Places` (`64 MiB`) + циклический стресс-тест памяти (Home → App Library → Control Center → Camera → Safari → Lock/Unlock)
- [ ] Оптимизировать `RimTouch` (`HOLD_MS = 150` в `RimTouch.java`) и перевести жест App Switcher в `PanelView.java` на `Choreographer`
- [ ] Провести прогретый 120 Гц контрольный замер `main` (`033f5851`) с FrameTimeline / SurfaceFlinger и проверить переключение `Performance profile` в UI (плюс статус `test.yml` `52281504396`)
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

## 2026-12-28 11:18 UTC
- **Сделано:**
  - Диагностика 4 флагов `CA_DISABLE_*_COMPUTE*` и V2 на PowerVR DXT-48-1536 (`26.1@6967606`) через `tools/panel.py` + `gpu-host --trace`: `0` failed CB / `0` `rt-refused-*` / `0` артефактов на всех 4 флагах и V2; `CA_DISABLE_COMPUTE_DOWNSAMPLE_BLUR=0` обнуляет `rt-interrupt-feedback-move-beyond` (`4 048 → 0`), но даёт 24 `Render↔Compute` переключения на кадр CC и замедляет кадры Control Center на +46.4% (`59.9 → 87.7 мс`, max `83.5 → 115.1 мс`).
  - Раздельные A/B-прогоны: `GlassPerf` (`scale=0.25`: +45% AppLib, −22.7% GPU, −30.6% tex RAM; `blur=12`/`glass=light` ~0%), `390 pt @2` (`780x1752@2`: +100% CC, +70% AppLib, `swap-to-pic med` −77%, −84.4% tex RAM `2620/3008 → 408/512 MiB`), `Direct Display` × `Adaptive Phase` (`swap-to-pic med` `37.9 → 16.6 мс`, вместе `11.7 мс`, `max CB` `92.5 → 75.6 мс`, `stp max` `466.9 → 287.0 мс`).
  - Аудит `R1170x2628/LS` (`628/995` начинаются с узкого scissor `6.0%` и сбрасываются на неклипированных `fixed_frag_lph_cph` draws; `80` уже сужены `discardable()`) и пика памяти `4.16 GiB` held (`3 581 MiB` live): `MemoryClass::Private.block_len()` = `64 MiB` (`Places`), `ikernel` отдаёт `hw.memsize = 11.3 GiB` и `task_limit_bytes ≈ 5.65 GiB`, поэтому CoreAnimation игнорирует мягкий `recommendedMaxWorkingSetSize = 1 GiB`.
  - Коммит `033f5851` (rebase поверх `8d068a84..a7d6eb37`, 9 файлов, DCO `-s`): фикс счётчика применённых кадров (`app/jni/display.c`), `IDROID_DISPLAY_DIRECT=1` и `--adaptive-phase` (Android 13+) по умолчанию + `--no-adaptive-phase`, профиль `Native Performance` (`PhoneDisplay.PerfProfile`, `SettingsActivity`, `phone_display.xml` en/ru, `PhoneDisplayTest`).
  - CI `apk.yml` run `52281521046` (`reuse_ios_cache=true`): `success` за `2m52s` (дубликат `push` `52281504604` отменён; `test.yml` `52281504396` оставался в `queued`). Установка `iDroid-033f5851.apk` и smoke-тест на Pixel 10: чистые дефолты, `direct app link`, `--adaptive-phase`, `live refresh 120.0 Hz`, `59/59` кадров с `0 dropped`, `0` крашей и `device-lost`/`rt-refused`/`fatal`/`panic`.
- **Решения / идеи / техдолг:**
  - Оставить все 4 флага `CA_DISABLE_*_COMPUTE*=1` в `Gpu.java`; не сужать `renderArea` в `pass.rs` для неклипированных `fixed_frag_lph_cph` draws и не сливать проходы мимо RAW-зависимых `R256x256/CS`.
  - `Direct Display` и `--adaptive-phase` включены по умолчанию; добавлен переключаемый профиль `Performance profile` (`Quality` / `Balanced` / `Performance` 2×+`scale=0.25` / `Custom`).
  - Следующие цели: кап `hw.memsize`/`task_limit_bytes()` и размер блока `Places` (`64 MiB`) + стресс-тест памяти, `RimTouch` (`HOLD_MS = 150`) и `Choreographer` для жеста App Switcher, прогретый 120 Гц контрольный замер `033f5851` и удаление 5 временных счётчиков `rt-interrupt-*`.
- **Трения / улучшения процесса:**
  - Android edge `input swipe` конфликтовал с системными жестами → перешли на `tools/panel.py` + `--panel-port 27042`.
  - Локальные Java-тесты падали с `AccessDeniedException` на `/data/data/com.termux/files/usr/tmp` без `-Djava.io.tmpdir="$PREFIX/tmp/..."`.
  - Обход `/proc/<pid>/cmdline` всех дочерних `libikernel.so` переполнял вывод `android_shizuku_exec`. Предложено зафиксировать эти 3 правила в `.agents/skills/ifrankel-pixel10/SKILL.md` (без правок без подтверждения).
- **Файлы:** `app/jni/display.c`, `app/src/dev/idroid/panel/Gpu.java`, `app/src/dev/idroid/panel/BootStats.java`, `app/src/dev/idroid/panel/PhoneDisplay.java`, `app/src/dev/idroid/panel/SettingsActivity.java`, `app/res/values/phone_display.xml`, `app/res/values-ru/phone_display.xml`, `kernel/main.cpp`, `tests/android/PhoneDisplayTest.java`, `session-log.md`, `TODO.md`.
