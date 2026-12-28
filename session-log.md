# Session Log

## Current State
- [x] Изоляция `Site::TextureBlock` от BDA `VkBuffer`, откат `E3`, защита `Laid::DmaBuf`, `F4`, `MappedOvers 64 MiB`, `MemAvailable`/`IDLE_EVENTS` (`9faea1c6`, `f0f187b9`, `49c2e39d`), переключатель `120/60 Гц` (`6cbbb095`), фикс `#3647` + `1 GiB` working-set cap + 5 счётчиков `rt-interrupt-*` (`2add467e`)
- [x] Диагностика 4 флагов `CA_DISABLE_*_COMPUTE*` и V2 на PowerVR `26.1@6967606` (0 failed CB, 0 артефактов; `COMPUTE_DOWNSAMPLE_BLUR=0` замедляет CC на +46.4% из-за 24 `Render↔Compute` переключений → оставить все 4 флага `=1`)
- [x] A/B `GlassPerf` (`scale=0.25`: +45% AppLib, −30.6% tex RAM), `390 pt @2` (+100% CC, +70% AppLib, −84.4% tex RAM), `Direct Display` × `Adaptive Phase` (`swap-to-pic med` `37.9 → 11.7 мс`), аудит `R1170x2628/LS` (628/995 сбрасывают scissor на `fixed_frag_lph_cph`) и пика `4.16 GiB` (`Places` 64 MiB + `hw.memsize` 11.3 GiB / `task_limit_bytes` 5.65 GiB)
- [x] Коммит `033f5851`: учёт применённых кадров в `app/jni/display.c`, включение `IDROID_DISPLAY_DIRECT=1` и `--adaptive-phase` (Android 13+) по умолчанию + `--no-adaptive-phase`, профиль `Native Performance` в `PhoneDisplay`/`SettingsActivity` (en/ru) + `PhoneDisplayTest`; CI `apk.yml` (`52281521046`) `success`, установка и smoke-тест на Pixel 10 (`direct app link`, `--adaptive-phase`, `120.0 Hz`, `0 dropped`, 0 крашей)
- [x] Выборочный порт апстрима `9d90019b..18620fa0` (19 коммитов без правок `guest/`): приватные GPU ops `0x1000..0x1002`, `#5405`, `#5478`, `#5483`+`#5488`, `#5504`, `#5522`, `#5395` (3-кластерный `home_cores.h`), `#5485`, `#5431` (+ru), `#5469`, `#5474`, `#5426`, `#5433`, `#5482`, PR `#5497`/`#5496`/`#5519`/`#5500`/`#5498`/`#5450`, CI-заглушки `18620fa0`; `apk.yml` `52290363545` (`versionCode=2508`), `test.yml` `52295323628` (все Linux/host/Android джобы зелёные)
- [x] Прогретый 120 Гц замер `versionCode=2508` на Pixel 10 (`780x1752@2 + scale=0.25`): active мед `86.5 FPS` (`max 121.0`), `swap-to-pic` `7.7–8.1 мс`, `0 dropped`, HWC `DEVICE->DEVICE` (`#5483`), `3 083` файла кэша / `93.4%` hits (`#5504`), `cpu_topo: 8 CPUs (1 prime, 5 mid-P, 2 E)` (`#5395`), `0` крашей, скриншоты чистые
- [x] Серия P0/техдолг `65e5209a..26d0a7de`: Android-кап гостевой памяти `4 GiB` (`task_limit_bytes=2 GiB`, `65e5209a`), `RimTouch` `HOLD_MS=80` / `RIM_MM=3.5f` + `appSwitcher()` на `Choreographer` + `FramePace` `500 ms` (`48078b61`), телеметрия `display path` / `hid` (`b41d5f64`, `-Werror` фикс `b64772e8`), удаление 5 счётчиков `rt-interrupt-*` + синхронизация `api_signatures.tsv` (`05f8fef3`), вынос IPC/`mmap`/`vm::release` из-под `g_local_lock` в `kernel/iosurface.cpp` (`7dd493fc`), lock-free fast path в `FrameHint::notify_resume()` (`26d0a7de`); `apk.yml` `52358354254` (`versionCode=2517`), `test.yml` `52358352213` (все Linux/host/Android джобы зелёные)
- [x] Perfetto/ADPF профилирование (`uid 10409`: `gpu-host`/`guest` на `uclamp_min=719–720/722`, `GPU_LOAD_UP=0`, `1 030` Binder tx/10 с) и тёплые прогоны `versionCode=2517` на Pixel 10 (`@2x`: мед `88.1 FPS`, пик `119.0`, `swap-to-pic 7.2 мс`, `256 MiB` held, `0 dropped`, `0 fallbacks`, `rt-presents 3 103`; `@3x`: мед `67.2 FPS`, пик `101.0`, `1 680 / 2 048 MiB` против `3 581 / 4 160 MiB` до капа, `0` крашей, скриншоты чистые)
- [ ] Провести 20-минутный тепловой прогон на актуальном `main` (`26d0a7de`)
- [ ] *(Опционально)* Донастроить `@3x` память (кап `< 4 GiB` или `Places`) и `R1170x2628/LS` scissor в Control Center + приоритизация холодной предкомпиляции SpringBoard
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

## 2026-12-28 17:07 UTC
- **Сделано:**
  - Выборочный порт апстрима `tiann/iDroid` — 19 DCO-коммитов `9d90019b..18620fa0` (без изменений в `guest/`): перенос форковых `kSurfaceDma*` в приватный диапазон `0x1000..0x1002` (`9d90019b`), `#5405` (`4c3360ef`), `#5483`+`#5488` (`baa02696`), экспорт `gpu/patches/` для `#5405`/`#5478`/`#5483`/`#5504`/`#5522` (`ae316efe`), `#5395` поверх 3-кластерного `home_cores.h` (`1a9a07e7`), `#5485` (`af46e8e5`), `#5431` + ru (`7cf5e4a0`), `#5469` (`32001be2`), `#5474` (`8431c3ae`), `#5426` (`81cbfc3f`), `#5433` (`7661db9a`), `#5482` (`f77a0f84`), PR `#5497`/`#5496`/`#5519`/`#5500`/`#5498`/`#5450`, фикс 3 заглушек тестов в CI (`18620fa0`).
  - CI и установка: `apk.yml` `52290363545` (`reuse_ios_cache=true`, `iDroid-32d0a63c.apk`, `versionCode=2508`) `success` и установлен на Pixel 10; `test.yml` `52295323628` (`18620fa0`) — зелёные `plan`, `build-ikernel`, `build-host`, `local`, `guest-kept`, `checks`, `fwprep`, `scripts` (`guest-build` упал только из-за несовпадения эталонных XNU-записей на `macos-15`).
  - Прогретый 120 Гц замер на Pixel 10 (`780x1752@2 + scale=0.25 + direct app link + --adaptive-phase`, `20.0 → 22.9 °C`): active Phase B+C **86.5 FPS** мед (`59.2–121.0`), весь прогон **65.0 FPS** мед, `swap-to-pic` **7.7–8.1 мс** (`longest max 61.4 мс` без паузы `screencap`), **0 dropped / 0 waits for release**, `DEVICE->DEVICE` HWC overlay (`#5483`), кэш пайплайнов `9 → 3 083` файлов (`38.6 MiB`, `226/242 = 93.4%` hits, `#5504`), `cpu_topo: 8 CPUs (1 prime, 5 mid-P, 2 E)` (`#5395`), `rt-over-copies 407` (`14.1 MiB`), `rt-private-pool-bytes-most-at-take 384 MiB`, `0` предупреждений stall (`#5498`), `0` крашей (`FATAL`/`SIGSEGV`/`SIGABRT`/`failed CB`/`VK_ERROR`/`libsrv_um`), скриншоты Home и CC без артефактов.
- **Решения / идеи / техдолг:**
  - Пропущены `#5456` (зависимость от macOS `#5360`), `#5446` (уже в `HEAD` через `#4848`), PR `#5437` (конфликт с 120/60 Гц + `PerfProfile`), `guest/` и не-Pixel-10 PR.
  - `guest/` не трогали ради быстрого Linux-only `reuse_ios_cache=true`; форковые GPU-операции `kSurfaceDma*` закреплены в `0x1000..0x1002` вне `docs/contracts/numbers.toml`.
  - Следующие P0: кап `hw.memsize` / `task_limit_bytes()` и размер блока `Places` (`64 MiB`) + стресс-тест памяти, затем `RimTouch` / `Choreographer` / `FramePace` и телеметрия `AHB` / HID-очереди.
- **Трения / улучшения процесса:**
  - `files/ikernel.args` читается построчно по одному аргументу (`Kernel.lines()`), поэтому `--panel-port 27042` в одной строке вызвало `usage: ikernel` на первой попытке.
  - Коллизия номеров GPU-операций `23..25` с апстримом `#5405`/`#5483` (вынесены в `0x1000..0x1002`).
  - 3 устаревшие заглушки в `tests/host/*` (`FolderStream`, `displayFailure`, `trap::copy_out`) обнаружились только в CI `test.yml`.
- **Файлы:** `kernel/gpu_link.h`, `kernel/home_cores.h`, `kernel/signals.cpp`, `gpu/patches/metal2vulkan/*`, `gpu/patches/reims-vgpu/*`, `app/jni/display.c`, `app/src/dev/idroid/panel/*`, `app/res/values-ru/repair_permissions.xml`, `tests/host/*`, `session-log.md`, `TODO.md`.

## 2026-12-28 20:54 UTC
- **Сделано:**
  - Коммиты `65e5209a..26d0a7de` (7 DCO-коммитов, запушены в `origin/main`):
    - `65e5209a` — Android-кап гостевой памяти `4 GiB` (`hw.memsize` / `_COMM_PAGE_MEMORY_SIZE` / `HOST_BASIC_INFO` → `4 GiB`, `task_limit_bytes()` → `2 GiB` вместо `5.65 GiB`) + тесты в `commpagetest.cpp`.
    - `48078b61` — `RimTouch.HOLD_MS` `150 → 80 мс`, `PanelView.RIM_MM` `5f → 3.5f`, `appSwitcher()` переведён на `Choreographer.FrameCallback`, `FramePace` `kIdleResetNs = 500 ms` + тесты в `framepacetest.cpp`.
    - `b41d5f64` + `b64772e8` — телеметрия смены пути презентации (`gpu-host direct` vs `cpu panel-link fallback`) и переполнений HID-очереди в `kernel/iokit.cpp` + `(void)fb;` для `-Werror` в `test_gpu_unconfirmed_swap.py`.
    - `05f8fef3` — удалены 5 временных диагностических счётчиков `rt-interrupt-*` из `metal2vulkan` (`cad36ab`) и `reims-vgpu` (`5f31010`), синхронизирован `api_signatures.tsv` (`3/3 PASS`), экспортированы `gpu/patches/` (`136` / `73` патчей).
    - `7dd493fc` — вынос `gpu::surface_dma_fd()`, `gpu::surface_ram()`, `open()`/`ftruncate()`, `vm::allocate()`, `mmap()` и `vm::release()` из-под `g_local_lock` в `kernel/iosurface.cpp`.
    - `26d0a7de` — lock-free fast path в `FrameHint::notify_resume()` (`std::atomic<int64_t> last_report_at_`).
  - Perfetto/ADPF профилирование на Pixel 10 (`idroid-adpf-active.pftrace`, `27 MiB`): сессии `gpu-host` и `guest` держатся на `uclamp_min = 719–720 / 722`, `GPU_LOAD_UP = 0.0`, `gpu_duration = 0`, `1 030` Binder tx/10 с от `dev.idroid.panel`.
  - CI и замеры на Pixel 10 (`versionCode=2517`, `apk.yml` `52358354254` `success`, `test.yml` `52358352213` — все Linux/host/Android/scripts/fwprep джобы зелёные):
    - `@2x` (`780x1752@2 + scale=0.25 + 120 Гц`, `32.6→29.9 °C`): мед **`88.1 FPS`** (пик **`119.0`**), `swap-to-pic 7.2 мс`, `rt-presents 3 103`, `155.9 / 256.0 MiB`, `0 dropped`, `0 fallbacks`, `DEVICE->DEVICE`, `0` крашей.
    - `@3x` (`1170x2628@3 + scale=0.25 + 120 Гц`, `29.9→28.3 °C`): мед **`67.2 FPS`** (пик **`101.0`**), `swap-to-pic 22.2 мс`, `rt-presents 1 989`, `1 680 / 2 048 MiB` (`rt-textures-most = 922`, раньше `b41d5f64` было `501.5 / 640.0 MiB` и до капа `3 581 / 4 160 MiB`), `jetsam` штатно сбросил фоновые постеры/виджеты, `MemAvailable 2 444 MiB`, `0 dropped`, `0 fallbacks`, `0` крашей, `rt-interrupt-*` отсутствуют, скриншот чистый.
- **Решения / идеи / техдолг:**
  - `PRIVATE_ALLOCATION_LEN = 64 MiB` оставлен ради `eec4f06` для 3× HDR/blur.
  - На `@3x` в тяжёлом прогоне кэш текстур всё же вырос до `~2.0 GiB` held (прямо в потолок `task_limit_bytes`); при желании в следующей сессии можно проверить более жёсткий Android-кап (`3 GiB` / `2.5 GiB`) или причину `rt-textures-most = 922`.
  - В открытых задачах остались: 20-минутный тепловой прогон, опциональная донастройка `@3x` / `R1170x2628/LS` scissor и холодной предкомпиляции SpringBoard.
- **Трения / улучшения процесса:**
  - `test_gpu_unconfirmed_swap.py` / `test_gpu_refused_swap.py` собирают куски `iokit.cpp` с `-Werror` и пустой `logf()` → добавлено в `SKILL.md` §1.
  - Устарело примечание в `SKILL.md` §1 про 17 unblessed записей `api_signatures` → обновлено на `3/3 PASS` + `--bless`.
  - Прямой `simpleperf record -p <child_pid>` запрещён SELinux без root, а `perfetto` требует конфиги в `/data/misc/perfetto-configs/` → добавлено в `SKILL.md` §4.
- **Файлы:** `kernel/commpage.h`, `kernel/commpage.cpp`, `kernel/bsd_sysctl.cpp`, `kernel/mig.cpp`, `kernel/frame_pace.h`, `kernel/iokit.cpp`, `kernel/iosurface.cpp`, `gpu/host/frame_hint.hpp`, `gpu/patches/*`, `app/src/dev/idroid/panel/RimTouch.java`, `app/src/dev/idroid/panel/PanelView.java`, `tests/host/commpagetest.cpp`, `tests/host/framepacetest.cpp`, `session-log.md`, `TODO.md`, `.agents/skills/ifrankel-pixel10/SKILL.md`.
