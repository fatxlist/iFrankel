# TODO

Актуальная очередь задач по `iFrankel` (Pixel 10 / Tensor G5 / PowerVR DXT-48-1536, `26.1@6967606`).
Выполненные пункты вынесены в [docs/archive/todo-done.md](docs/archive/todo-done.md). История сессий — [session-log.md](session-log.md).

## В работе / Следующие шаги

### Этап 0 — Достоверные замеры и телеметрия (P0)
- [ ] **A/B `FramePace` на `versionCode=3077` (`a8609520`)**: `--frame-pace-max 1` vs `2` vs `3` (default) в `--profile active --duration 35 --sf-latency`, затем закрепить оптимальный лимит.
- [ ] **Непрерывный контрольный прогон `3077`**: `warmup` (вкл. шаги 15–16 Camera + визуальный аудит), `full --passes --sf-latency`, плюс живая проверка камеры (`1080p60` превью/запись, `30 → 60 → 30`, `0.6× / 1× / 5× / Front`, фото со вспышкой, `ffprobe` MOV; после прогона решить по переносу `#5801` и `#5905`).
- [ ] Проверить `test.yml` `53293844972` (`a8609520`) и причины падений `53287494364` / `53281647293` / `53273005578` / `53217096944` (`local`: `app container link_fallback`, `jetsam/memstat`; `guest-build`: `tests/guest/setattrlist.c`).
- [ ] **Оставшиеся P1-замеры (после `3077`):** при необходимости короткий 15–20 с `--trace-draws` срез на Камере/CC/Settings (`0` restarts, `rt-inline-discard-rej-vertex 6 012–6 019`, `rej-pass 60–227`).
- [ ] *(Опционально)* Провести тёплый контрольный замер `@3x` (`QUALITY`/`BALANCED`) с непрерывной записью Perfetto FrameTimeline.

### Этап 2 — GPU, Compute Blur и эффекты (P0)
- [ ] Перепроверить отказ PowerVR `rt-refused-vulkan` (`50` на `2525 3×`, `0` на `2527`/`2529`/`2530 3×`) на полном CC/Safari сценарии (`973438d804f6ff4c.metallib #17 sparserendering_xhlrb_diffuse`, `VK_ERROR_UNKNOWN`).

### Этап 3 — Память GPU и стабильность (P0)
- [ ] *(Опционально)* Циклический стресс-тест памяти с Camera/Safari и (при необходимости по пробам `N3`) opt-in `IDROID_PROBE_IOSURFACE` / `IDROID_PROBE_SBR`.

### Этап 4 — Микрофризы, CPU/IPC и длительная стабильность (P1/P2)
- [ ] Провести 20-минутный тепловой прогон на актуальном `main` (`a8609520`, `versionCode=3077`).

## Заблокировано / Известные ограничения
- [!] Краш `libsrv_um.so` (`SyncUtilSubmitDataDestroy` → `free(-1)`) при открытии Camera HAL на фоне низкой `MemAvailable` (~405 MiB) — вендорный баг драйвера PowerVR `26.1@6967606`.

## Закрыто в текущей серии (`3070 → 3076`)
- [x] **Бенчмарк и SurfaceFlinger (`c5fc0938`, `1ff93c1c`):** исправлен поиск `iDroid panel#<id>`, `interval_s=0.2`, LTPO fallback, вывод обоих отчётов при `--compare`, `logcat -T <since>`, `camera_gdc_test.go`.
- [x] **Кэш шейдеров, `MADV_POPULATE_WRITE` и GPU IPC (`3070`):** `rt-cache-lookup-ns 208.6→1.36 мс`, `rt-render-content-make-ns 430.9→5.82 мс`, `rt-surface-pages-answer-ns 51.1→4.75 мс`, `fills 159.2→6.95 мс`, `pipeline cache hit-rate 100%`.
- [x] **Регрессия `during-frees` / OOM от `#6026` (`df4e53d3` → `d2977986` → `e97d3a34` `LazyPlaces`):** `rt-submissions-during-frees 3 280→26` d60 (`958.5→18.0` на 1 000 presents, `-98.1%`), `OOM 1→0`, `private pool 384 МиБ` (`-57.1%` к `3064`).
- [x] **Диагностика `FramePace` (`active-3076-*`) и `--frame-pace-max N` (`a8609520`, `versionCode=3077`):** `--log frames` + A/B `--no-frame-pace` подтвердили узкое место `later=3` и рост `unlatched` без пейсинга; добавлен управляемый лимит очереди.

## Отложено / Заменено (`[~]`)
- [~] Живая проверка `versionCode=2841` (`8563664e`) и `3070` (`f43c87ea`) на Pixel 10 — заменена проверкой `versionCode=3077` (`a8609520`).
- [~] Переключение камер и задержка превью — `05faee4a` (`0.6×`/`1×`/`5×`/Front, hot handoff, NEON `CameraYuv.pack`) подтверждён рабочим; правки задержки и 16:9 60 fps (`0a49824d`, `7a2ff985`, `89a66d1e`) + `High60`→`1080p60` / sync FPS / отложенный `pack()` (`f43c87ea`) уже в `versionCode=3070` — ждут живой утренней проверки (см. Этап 0). `Back Dual Wide Camera` (`BWPreviewStitcherNode`) осознанно не включаем.
- [~] **Боттлнек №1 (`baseline-3054`):** `rt-shared-reach-reads-bytes` (`+3.41 GB / 60 s`) проверен (`1d617415` → `ec01b5fb`): `rt-shared-flush-ns` занимает лишь `223.5 ms / 60 s` (`0.37%` wall), а `mprotect`-watch на горячих Shared-буферах региона ухудшает FPS; `#5948` не берём до появления отдельного доказанного выигрыша.
- [~] **`rt-over-copy-bytes-pitch`** (`31–42 MB / 60 s`, 100% в `Private`) — аудит `Gemini Neon (High)`: всего `30–58` копий/мин (`< 5 ms GPU / 60 s`), 97% батчей дают `dma-buf`-копии; сейчас не приоритет.
- [~] Разобрать оставшиеся `rt-shared-flushes` (`2530`) — обновлено цифрами `baseline-3054` выше (`+3.45 GB / 60 s`, `+3.41 GB` reach reads).
- [~] Расширить `pass.rs:1111 discardable()` на `Private DontCare` — пропущено (0 случаев за 60 с трассы, все `--` attachments оказались `Memoryless` `P`).
- [~] Оценить оставшиеся `rt-inline-discard-rej-pass` (`2530`) — обновлено цифрами `baseline-3054` выше (`16` restarts, `13 088` vertex-reject, `5 587` pass-reject); единый бенчмарк готов (`tools/bench_pixel10.py`).
