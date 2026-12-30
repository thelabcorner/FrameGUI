# ImageFrameSvgStream — animated SVG streaming for ImageFrame

A small, crash-agnostic Paper add-on library that streams caller-supplied
frames — static SVG, CSS-free **SMIL-animated** SVG, or plain
`BufferedImage`s — onto ImageFrame animated maps, with per-tile fake-map
dedup, once-per-player delivery through ImageFrame's
`AnimatedFakeMapManager`, act/segment-adaptive pacing, placement helpers,
and built-in measured performance stats.

It was extracted from the [Crash](https://github.com/thelabcorner/Crash) casino plugin so the streaming
engine (SVG/SMIL rendering, fast palette mapper, segment store, fake-map
delivery, pacing) can be reused by any plugin; Crash is now a thin adapter
that only publishes game snapshots and renders presentation frames.

## Requirements & installation

| Component | Version |
|---|---|
| Paper | 26.3+ (spot-checked on 26.4.1-94-beta) |
| Java | 25 |
| ImageFrame | `com.loohp:ImageFrame:2026.1.7.0` — **hard dependency** |

The add-on declares ImageFrame with `required: true` +
`join-classpath: true` in its `paper-plugin.yml`. That is deliberate: when
ImageFrame is absent Paper refuses to load this plugin with a clear
`UnknownDependencyException: [ImageFrame]` message instead of letting it
half-work. Consumers that must survive its absence (Crash does) should
soft-depend on `ImageFrameSvgStream` and reach it through a
reflection-only bridge — see "Consuming from another plugin" below.

Drop `imageframe-svg-stream-1.0.0-all.jar` (Batik 1.19 shaded/relocated
inside) next to `ImageFrame.jar` in `plugins/`. ImageFrame code itself is
never shaded.

## Build

```bash
./gradlew shadowJar   # build/libs/imageframe-svg-stream-1.0.0-all.jar
./gradlew test        # 13 library tests
```

Paper API (`26.3.build.278-stable`) and Java toolchain (25) pins live at the
top of `build.gradle.kts`; they were kept identical to the Crash integration
this library was extracted from (runtime spot-checked on Paper 26.4.1).

## Quick start

```java
import com.thelabcorner.svgstream.api.*;
import org.bukkit.Bukkit;
import org.bukkit.block.BlockFace;

// Obtain the API (registered on the Bukkit ServicesManager).
SvgStreamApi api = Bukkit.getServicesManager()
        .getRegistration(SvgStreamApi.class).getProvider();
// Equivalent: SvgStreamPlugin.getInstance().getApi()

StreamHandle stream = api.open(StreamConfig.of("MyWall", 4, 3)); // 512x384

// Pull model: invoked on the producer thread at generation-fps pace.
// Return null to repeat/clamp the latest frame.
stream.setSource(nowMs -> renderFrame(nowMs));
// ...or push model: stream.pushFrame(frame); // newest wins, at pace

stream.beginSegment("round-220-climb", 12);   // content discontinuity
stream.start();
stream.setupWall().thenRun(() ->
        stream.placeAt(backingBlock, BlockFace.SOUTH)); // rotation 0, fixed

stream.setClickHandler(click -> { /* managed frames are click-protected */ });
StreamStats s = stream.stats(); // requested vs delivered fps, counters, costs
```

Lifecycle: `setSource`/`pushFrame` feed frames → `start()` begins the
single producer thread → `beginSegment(id, fps)` at discontinuities
(clears the store, resets playback, resyncs viewers; no-op if unchanged) →
`pause()`/`resume()`/`stop()` control production. Playback itself always
runs in ImageFrame's `AnimatedFakeMapManager`, swapping fake map ids in
placed item frames at server-tick rate.

## API surface

| Type | Purpose |
|---|---|
| `SvgStreamApi` | Entry point: `open(StreamConfig)`, `open(name, tilesX, tilesY)` |
| `StreamHandle` | One live stream: source/push feeding, segment control, lifecycle, `setupWall()`, `adoptExisting(index, mapIds)`, `placeAt(...)`, `getDisplay()`, `setClickHandler(...)`, `deleteWall()`, `giveMaps(player)`, `fillFrames(frames, rotation)`, `stats()` |
| `StreamConfig` | Immutable config record (below) |
| `FrameSource` | Pull-model provider: `BufferedImage render(long nowMs)` (producer thread; thread-safe publication is the caller's job) |
| `StreamDisplay` | Persisted placement definition returned by `placeAt` |
| `StreamClick` | Managed-frame click event delivered to the click handler |
| `StreamStats` | Measured counters for tuning (below) |

### StreamConfig

| Field | Default (`of(name,x,y)`) | Clamp | Notes |
|---|---|---|---|
| `name` | — | non-blank required | ImageFrame map name |
| `tilesX`, `tilesY` | — | 1–16 each | Wall size in 128×128 map tiles |
| `generationFps` | 12 | 1–20 | Producer content rate (playback swaps at tick rate regardless) |
| `maxSegmentFrames` | 300 | 16–5000 | Retained frames per segment (ring bound) |
| `fixedFrames` | `true` | — | Placed frames are fixed (players cannot rotate them) |
| `persistentFrames` | `true` | — | Placements survive restarts (`false` = STEMCraft-style runtime-only displays) |

## How frames flow

1. **Producer** (one async thread per stream): pulls/pushes the newest
   frame at `generationFps` pace (`FramePacer`). Wakeups that arrive too
   early are coalesced — the newest frame wins and the skip is counted in
   `stats.droppedFrames`; frames are never queued unboundedly.
2. **Segment slice + tile dedup**: the combined frame is sliced across
   tiles; per tile, source pixels are compared against the previous frame
   *before* palette conversion — unchanged tiles reuse the previous fake
   map id and cost no conversion. Changed tiles go through the exact
   cached `PaletteMapper` (bit-identical to Bukkit's redmean
   nearest-color, indices 4–247; 100% index agreement with
   `MapPalette.imageToBytes` in tests).
3. **Segment store**: bounded ring of appended frames with per-tile fake
   ids and refcounts for eviction.
4. **Delivery**: ImageFrame's animated service sends each distinct fake map
   **once per player** (per-player sent tracking, cleaned up on quit) and
   swaps fake ids in item frames at tick rate with tiny fake-item packets
   instead of resending 16 KB tiles. Playback clamps to the latest frame
   if the producer falls behind.

Zero main-thread work: rendering, conversion, and IO all happen on the
producer/setup threads. The setup executor (`SvgStream-Setup`) is single
threaded; `giveMaps`/`fillFrames` schedule their main-thread parts
internally.

## SVG rendering (`SvgScene`)

- **Static SVG**: rasterized with Batik; static scenes are raster-cached
  (rasterize once, reuse) — this is what makes high-fps walls cheap.
- **Animated SVG**: SMIL animations are evaluated over time via a dynamic
  Batik `BridgeContext` (reflective `setDocument`/`tick` calls are cached;
  the context is resynced when the document changes). Verified by tests
  rendering the same animated template at multiple timestamps.
- **Engine choice**: Batik **1.19**, pinned and shaded/relocated into this
  jar. It was chosen over alternatives because SMIL evaluation is proven
  working; a prototype gate evaluated other engines against it.
- **Fidelity limits (documented, enforced)**:
  - **CSS keyframe animations are not supported** by Batik — author
    animation with SMIL (`<animate>`, `<animateTransform>`, …).
  - Documents with `DOCTYPE`/`ENTITY` declarations or external `href`s
    are rejected (XXE hardening); no scripts, no external resources.
  - Text uses server-available fonts (Batik font resolution).

## Placement & interaction safety

`placeAt(backingBlock, facing)` places or repairs the display's item
frames: existing frames at the expected positions are reused and
normalized (correct map, **rotation 0**, fixed per config); missing frames
are spawned facing `facing`, tagged, and filled. The backing block is the
display's bottom-left block as seen from the front.

> **Warning — the scrambled-wall failure mode:** vanilla item frames rotate
> their contents on every interact. Repeatedly clicking wall frames by
> hand therefore rotates individual tiles and scrambles the image (this
> exact defect was found in client screenshots of the predecessor
> implementation). Managed placements are protected (`fixedFrames` +
> click cancellation via `StreamClickListener`), but if a frame is broken
> or replaced outside management, **re-run `placeAt` to repair** instead of
> interacting with frames manually. `deleteWall()` removes placed frames
> and the underlying ImageFrame map.

## Performance

All wall work is off the main thread; the budgets below are enforced by
perf-budget unit tests (`PipelinePerfTest`, `PaletteMapperTest`,
`FramePacerTest`, plus Crash's `WallFrameRendererTest` for the
presentation layer). Development-machine measurements:

| Stage | Cost |
|---|---|
| Pre-extraction baseline, direct Bukkit palette path (historical dev-machine measurement — see note below) | ~117.7 ms/frame palette conversion @512×384 |
| Cached/static-scene append (unchanged tiles skipped) | ~0.9–1.2 ms/frame |
| Dynamic full pipeline (render + slice + convert + append) | ~6 ms/frame @512×384, ~10 ms @768×576 |
| Full-SVG-per-frame rasterization (`SVG_FULL` style) | ~130–215 ms/frame — avoid above ~5 fps |

Note on the baseline row: the ~117.7 ms palette figure is a historical
development-machine measurement from the pre-`PaletteMapper` path and was
never committed as an artifact. Traceable committed baselines (initial
2.2 ms / 137 ms @512×384 at `ba454a0`, the optimized in-Crash append
pipeline at `220362c`/`2a0e9be`, and the frames-d live-capture swaps) are
compiled with exact sources in the Crash repo's
`docs/smoke-evidence/baseline-pre-extraction.txt`
(https://github.com/thelabcorner/Crash/blob/master/docs/smoke-evidence/baseline-pre-extraction.txt).

Live-capture economics (Crash 4×3 wall, 12 fps generation, one framed
viewer, 170 s): 14,784 map packets total, 5,202 fake-id swaps observed,
5,214 distinct fake maps delivered across tiles — i.e. roughly 87
map packets/second for a single viewer, versus the ~144 full-tile resends
per second (12 tiles × 12 fps) a naive push pipeline would need.

### Where the FPS ceiling actually is

1. **Generation rate (the usual ceiling):** perceived content fps equals
   `generationFps` (default 12, clamped 1–20). The producer coalesces
   rather than queues, so falling behind costs dropped/coalesced wakeups
   (`stats.droppedFrames`), never unbounded latency or memory.
2. **Playback swapping is never the bottleneck:** ImageFrame swaps fake
   ids at server-tick rate (20/s) with ~100-byte packets — above any
   allowed generation rate.
3. **Compute ceiling:** ~1000 ms / frame-cost ≈ 160 fps at 6 ms — far
   above the 20 fps generation clamp, so CPU does not limit smoothness
   when the backdrop is cached. With per-frame full-SVG rasterization the
   ceiling collapses to ~5 fps; that mode is for fidelity experiments,
   not live walls.
4. **Bandwidth scales with viewers × distinct changed tiles**, but each
   distinct fake map is sent only once per player, so server CPU is
   viewer-count independent.

Tune with `stream.stats()`: `requestedFps` vs `deliveredFps` (trailing-2s
append rate) tells you if the producer or the source is the limit;
`generatedFrames`/`appendedFrames`/`droppedFrames` show coalescing;
`segmentFrames` shows ring saturation; `lastAppendMs` is the last append
cost (render excluded).

## Consuming from another plugin

Depend on the API types at compile time (`compileOnly` on this project) —
but note Paper's isolated classloaders: if your plugin must also *enable*
when this add-on is absent, do not reference `SvgStreamApi` directly from
always-loaded classes. JVM verification eagerly loads referenced types
and fails class verification even behind `getPlugin(...) != null` checks
(observed in smoke testing). Reach the API reflectively (as Crash's
`WallBootstrap` does) or split the bridge into a lazily-loaded class.
Declare `<dependency name="ImageFrameSvgStream" required="false"/>` in your
`paper-plugin.yml` so you are ordered after it when present.

## Tests

13 library tests: static SVG rendering, SMIL animation at multiple
timestamps, segment slicing across tiles, palette agreement with Bukkit
(100%), segment-store dedup/ring eviction, `FramePacer` accounting,
`StreamDisplay` lifecycle (place/fill/delete semantics), and pipeline
perf budgets. The hard-dependency failure mode (absent ImageFrame) is
verified at runtime: Paper refuses the load and consumers degrade
gracefully (see the Crash smoke evidence).
