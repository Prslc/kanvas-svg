# KanvasSVG

English | [简体中文](README_zh.md)

KanvasSVG is a Kotlin Multiplatform SVG/SVGZ renderer for Compose, supporting `ImageBitmap` rasterization, direct vector drawing onto Compose `Canvas` / `DrawScope` / `SvgPainter`, and no-script declarative animation & interaction (SMIL, CSS `@keyframes`, Motion Path 1, `:hover`/`:active`, CSS `transition`, and SVG 2 `pointer-events` hit-testing).

Built for untrusted or caller-supplied graphics, parsing, animation evaluation, and rendering enforce explicit byte, DOM complexity, recursion, work, and pixel budgets without executing `<script>` or performing any network or filesystem I/O.

## Targets

| Target | Source set | Backend |
| --- | --- | --- |
| Android (`minSdk 29`) | `androidMain` | Android Canvas, `TextShaper` (API 31+), `RenderEffect` / AGSL (API 31+/33+) |
| Desktop JVM (JDK 21) | `desktopMain` | Skiko (Skia / HarfBuzz / ICU / SkSL) |
| iOS & macOS | `appleMain` | Skiko (shared `skikoMain`) |
| Web (`js`, `wasmJs`) | `webMain` | Skiko (browser; call after Compose graphics init) |

## Quick Start

### One-shot rasterization

```kotlin
import io.github.yukonga.kanvassvg.*

when (val result = renderSvgImageResult(svgBytes)) {
    is SvgResult.Success -> {
        val raster = result.value // bitmap, width, height, linkRegions, hitTest(x, y)
    }
    is SvgResult.Failure -> {
        // result.reason: SvgFailureReason, result.message: String?
    }
}
```

Nullable and `String` overloads (`renderSvgImage`, `parseSvgDocument`, `ParsedSvgDocument.render`, `draw`, `measureLayoutSize`, `measureElementBounds`, `hitTest`) and `SvgResult` helpers (`getOrThrow`, `map`, `onSuccess`, `onFailure`, `getOrElse`) are also available.

### Parse once, reuse across renders or draw directly on GPU

```kotlin
val doc = parseSvgDocumentResult(svgBytes).getOrNull() ?: return
// Inspection: doc.intrinsicWidth, doc.intrinsicHeight, doc.viewBox, doc.title, doc.viewIds,
// doc.elementIds, doc.isAnimated, doc.animationDurationMillis, doc.isInteractive,
// doc.measureLayoutSize(), doc.measureElementBounds("hero"), doc.hitTest(x, y)

// 1) Rasterize to ImageBitmap at any timestamp or with root CSS custom properties
val dark = doc.renderResult(SvgRenderOptions {
    viewport = SvgSize(360, 240)
    darkMode = true
    currentColor = Color.White
    sampleTimeMillis = 500L
    cssVariables = mapOf("--accent" to "#38bdf8")
    targetId = "hero"
})

// 2) Static Compose Painter (reuses GPU display-list cache, supports alpha & ColorFilter tint)
val painter = rememberSvgPainter(doc, SvgRenderOptions { currentColor = Color.White })
// Image(painter = painter, contentDescription = doc.title)

// 3) Or draw vectors & eligible filters directly onto Compose's GPU Canvas (no output bitmap)
Canvas(modifier = Modifier.size(240.dp)) {
    drawSvg(doc)
}
```

### Declarative animation & pointer interaction

```kotlin
val doc = remember(svgBytes) { parseSvgDocument(svgBytes) } ?: return
val controller = rememberSvgAnimationController(doc, autoPlay = true, loop = true)
val painter = rememberAnimatedSvgPainter(controller)

Image(
    painter = painter,
    contentDescription = doc.title,
    contentScale = ContentScale.Fit,
    modifier = Modifier
        .size(360.dp, 220.dp)
        .svgPointerInteraction(controller, contentScale = ContentScale.Fit),
)
// Control playback imperatively: controller.play(), controller.pause(), controller.seekTo(500L), controller.speed = 2f
```

`rememberSvgAnimationController` / `AnimatedSvgPainter` subscribe the draw phase to `controller.revision` without recomposing the caller and stop requesting Compose frames automatically whenever `controller.needsFrames` is false (static SVGs, paused timelines without active CSS transitions, or finished finite animations).

Set `SvgRenderOptions { softwareFiltering = true }` to force deterministic CPU software filtering, configure `displayListCachePolicy` (`Auto` / `Always` / `Disabled`), and call `doc.clearCache()` to release cached GPU display lists explicitly.

### External resources

In `SvgInput.Default` mode, callers inject approved assets via `SvgRenderOptions`:

- `imageResolver` — raster images (`png`/`jpeg`/`gif`/`webp`/`avif`), external SVGs, ICC profiles, and `@font-face` web fonts.
- `fontResolver` — OpenType/TrueType font bytes by family, weight (`1..1000`), and italic flag.
- `styleSheetLoader` — external CSS referenced by `<?xml-stylesheet?>`, `<link>`, or `@import`.
- `additionalCss` — extra author-level CSS appended to the root document.
- `cssVariables` — typed root-level `--*` CSS custom properties injected at the document root.

Per SVG 2 secure static mode, SVGs embedded via `<image>` never inherit the parent document's external resolvers.

## Input Modes & Default Limits

- `SvgInput.Default` (default) — full no-script SVG/SVGZ support: CSS stylesheets/selectors/variables, SMIL (`<animate*>`/`<set>`/`<mpath>`), CSS `@keyframes` & Motion Path 1, `:hover`/`:active`, CSS `transition`, SMIL pointer events, embedded images, filters, fonts, and static `<foreignObject>` XHTML subset. `<script>` and `on*` event attributes are ignored.
- `SvgInput.Readme` — strict sandboxed subset for README/registry assets: allows bounded, local-only declarative SMIL animations constrained by a strict attribute allowlist and work budgets (clock/syncbase timing only; no event triggers, no mutating `href`/`style`/`on*`/external `url()`), while rejecting SVGZ, `<!DOCTYPE>`, processing instructions, `on*` attributes, `style`/`<style>`, `<image>`, and `<foreignObject>`, and ignoring external callbacks, `additionalCss`, `cssVariables`, and `interactionState`.

| Option | Default | Scope |
| --- | --- | --- |
| `SvgParseOptions.maxBytes` | `2 MiB` | Encoded input, inflated SVGZ/XML, entity expansion, external resources |
| `SvgParseOptions.maxElements` / `maxDepth` | `2048` / `24` | Parsed DOM element count and XML nesting depth |
| `SvgRenderOptions.maxLayoutSide` / `maxRasterSide` | `4096` / `2048` | Max CSS layout side and max bitmap longest side (px) |
| `SvgRenderOptions.maxRasterScale` / `renderDpi` | `2f` / `96f` | Max raster density multiplier and physical unit DPI |

## Documentation & Tests

- Full W3C SVG 2 / CSS / SMIL capability matrix & backend details: [docs/SVG_SUPPORT.md](docs/SVG_SUPPORT.md)
- Modules: `:kanvas-svg` (core library), `:example` / `:example:android` (playground app), `tools/` (reference suite audit)

```sh
./gradlew :kanvas-svg:desktopTest
./gradlew :kanvas-svg:svgReferenceAudit -PsvgReferenceRoot=<suite-root> -PsvgReferencePlan=<plan.tsv>
```

## License

Apache License 2.0 — see [LICENSE](LICENSE).
