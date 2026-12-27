# SVG & CSS Support Matrix

English | [简体中文](SVG_SUPPORT_zh.md)

Baseline: [W3C SVG 2 Candidate Recommendation](https://www.w3.org/TR/SVG2/) and referenced CSS, SMIL 3 / SVG Animations, Motion Path 1, Filter Effects, Masking, Compositing, and XML specs. Legacy SVG 1.1, SVG Tiny 1.2, and draft extensions are noted explicitly.

- **Supported** — conforms to the spec within no-script rendering & declarative animation bounds.
- **Partial** — common cases supported; limits listed in Notes.

## 1. Document Structure, XML & Modes

| Area | Status | Notes |
| --- | --- | --- |
| SVG / SVGZ & XML | Supported | UTF-8/UTF-16, SVGZ (`Default` only), unnamespaced root `<svg>`, `xml:base`, bounded internal `<!ENTITY>` & `ID` `<!ATTLIST>` (no external entities). `<script>` and `on*` attributes ignored in `Default`; `on*` rejected in `Readme`. |
| Structural elements | Supported | `<svg>`, `<g>`, `<defs>`, `<symbol>`, `<use>` (shadow inheritance, IDs inside unknown SVG containers, and `<use>` event retargeting), `<a>` (`linkRegions` / `hitTest`), `<title>` / `<desc>` (exposed on `ParsedSvgDocument`), `<metadata>`. |
| Conditional processing | Supported | `<switch>`, `requiredFeatures` (SVG 1.1 static + `SVG-static` + `Animation`, Tiny 1.2 static), `requiredExtensions` (XHTML), `requiredFormats`, `requiredFonts`, `systemLanguage`. |
| Views & overrides | Supported | `<view>`, `#id`, `#svgView(...)`, `xpointer(id(...))`, plus `SvgRenderOptions` overrides (`viewBox`, `preserveAspectRatio`, `targetId`, `renderDpi`, `sampleTimeMillis`, `cssVariables`, `interactionState`). |
| `SvgInput.Readme` | Supported | Sanitized subset allowing bounded local-only declarative SMIL animations constrained by a strict attribute allowlist and work budgets (clock/syncbase timing only; no event triggers or mutating `href`/`style`/`on*`/external `url()`), while rejecting SVGZ, `<!DOCTYPE>`, PIs, `on*`, `style`/`<style>`, `<image>`, `<foreignObject>`, and ignoring external callbacks, `additionalCss`, `cssVariables`, and `interactionState`. |

## 2. CSS Cascade, Selectors, Values & Color

| Area | Status | Notes |
| --- | --- | --- |
| Cascade & variables | Supported | CSS Cascade 4–5 (UA/presentation/author/inline/SMIL/CSS animations/`!important`/transitions, `@layer`, wide keywords including `revert-layer`), `--*` / `var()` with root `cssVariables` injection, cycle & budget guards. |
| Selectors & nesting | Supported | Selectors 4 (`:is`, `:where`, `:not`, `:has`, `:nth-*` incl. `of S`, `:lang`, `:link`/`:any-link`, `:target`, `:scope`, `:dir`, `:hover`, `:active`, `::first-letter`) and bounded CSS Nesting 1. |
| At-rules & media | Supported | `@media` (MQ 4–5 range syntax, `prefers-color-scheme`, static features), `@supports`, `@import`, `@namespace`, `@layer`, `@keyframes` / `@-webkit-keyframes`, `@font-face` (`tech(...)`), `@color-profile`. |
| Values & math | Supported | CSS Values 4 math (`calc`, `min`/`max`/`clamp`, `abs`/`sign`/`round`/`mod`/`rem`, `pow`/`sqrt`/`hypot`/`log`/`exp`, trig/inverse trig, constants) plus absolute, viewport, and font-relative units. |
| Color & ICC | Supported | CSS Color 4–5 (hex, named, `currentColor`, `rgb`/`hsl`/`hwb`/`lab`/`lch`/`oklab`/`oklch`, `color()` spaces, `color-mix()`, `light-dark()`, system colors), ICC v2/v4 profiles, CMYK JPEG, embedded profile stripping on override. |

## 3. Geometry, Transforms & Painting

| Area | Status | Notes |
| --- | --- | --- |
| Shapes, paths & viewports | Supported | All basic shapes, `<path>` (elliptical arcs + SVG Paths draft `B/b` bearings), `viewBox`, `preserveAspectRatio` (incl. `defer`), Tiny 1.2 `viewport-fill` / `viewport-fill-opacity`. |
| Transforms & Motion Path | Supported | CSS Transforms 1–2 (2D, 3D projection, individual `translate`/`rotate`/`scale`, `transform-origin`, `transform-box`, `calc()`/`%`) and CSS Motion Path 1 (`offset` shorthand, `offset-path` with `path()`/basic shapes/`ray()`/`url(#id)`, `offset-distance`, `offset-rotate`, `offset-anchor`, `offset-position`). |
| Paint servers, stroke & markers | Supported | `<linearGradient>`, `<radialGradient>` (`fr`, tangent-outside, `linearRGB`), `<pattern>` (bounded tile cache), Tiny 1.2 `<solidColor>`, `paint-order`, `context-fill`/`context-stroke`, `pathLength`, `non-scaling-stroke`, `miter-clip`/`arcs`, `<marker>` (`auto-start-reverse`). |
| Embedded `<image>` | Supported | PNG, JPEG, GIF, WebP, AVIF, nested SVG (isolated static mode); `object-fit`/`object-position`, `image-rendering`. |

## 4. Clipping, Masking, Filters & Compositing

| Area | Status | Notes |
| --- | --- | --- |
| Clipping & masking | Supported | `<clipPath>`, CSS `clip-path` shapes (`inset`/`circle`/`ellipse`/`polygon`/`rect`/`xywh`/`path`/`shape`), legacy `clip: rect(...)`, `<mask>` (`alpha` & `luminance`), layered `mask-*`, CSS gradient masks, `mask-border`. |
| Filter Effects 1 | Supported | All 17 SVG filter primitives (`BackgroundImage`/`BackgroundAlpha`/`FillPaint`/`StrokePaint`) and all 10 CSS `filter` functions. Eligible filters accelerate via GPU/Skia with automatic CPU fallback (`softwareFiltering = true` forces CPU). |
| Compositing & blending | Supported | All 16 `mix-blend-mode` modes, `isolation`, `opacity`, `color-interpolation="linearRGB"` tracked compositing. |

## 5. Text, Fonts & `<foreignObject>`

| Area | Status | Notes |
| --- | --- | --- |
| Text layout & BiDi | Supported | `<text>`, `<tspan>`, `<textPath>` (`startOffset`, `side`, `method="stretch"`), `<tref>`, `<altGlyph>`, per-glyph positioning/`rotate`, `textLength`/`lengthAdjust`, `inline-size` wrapping, Tiny 1.2 `<textArea>`/`<tbreak>`, BiDi (`plaintext`/isolates), vertical `writing-mode`/`text-orientation`, baselines. |
| White space & wrapping | Supported | CSS Text 3–4 (`white-space`, `tab-size`, `text-transform`, `word-break`, `overflow-wrap`, `line-break`, CJK kinsoku), `text-overflow: clip \| ellipsis`. |
| Fonts & decorations | Supported | System fonts, `SvgFontResolver`, `@font-face` (TTF/OTF/TTC/WOFF, platform-dependent WOFF2), SVG `<font>`, variable axes + `font-variation-settings` / `font-optical-sizing`, `font-synthesis`, OpenType features (`font-feature-settings`, `font-variant` `caps`/`ligatures`/`numeric`/`position`/`east-asian`), `font-size-adjust`, `font-stretch`/`font-width`, `text-rendering` (`optimizeSpeed` disables AA), `text-decoration-*`/`text-underline-offset` (painted with element `fill`/`stroke` per SVG 2 §11.11). |
| `<foreignObject>` XHTML | Partial | Static block/inline, floats, tables, Flexbox, CSS Grid, `position` + `z-index`, `border-radius`, `box-shadow`, `outline`, backgrounds, `<img>`/`<svg>`. Simplified multi-level stacking contexts. |

## 6. Declarative Animation & Interaction

| Area | Status | Notes |
| --- | --- | --- |
| SMIL / SVG Animations | Supported | `<animate>`, `<animateTransform>`, `<animateMotion>` (with `<mpath>`, `rotate="auto\|auto-reverse\|<angle>"`), `<animateColor>`, `<set>`. SMIL 3 clock values, multi-interval `begin`/`end`, bounded DAG syncbase (`id.begin`/`id.end`), event timing (`click`, `mouseover`, `mouseout`, `mousedown`, `mouseup`), `repeatCount`/`repeatDur`, `min`/`max`, `restart`, `fill="remove\|freeze"`, `calcMode="discrete\|linear\|paced\|spline"` (`keyTimes`/`keySplines`/`keyPoints`), `additive`/`accumulate`, Sandwich ordering, and isomorphic path `d` morphing. |
| CSS Animations 1 | Supported | `@keyframes` / `@-webkit-keyframes`, `animation` shorthand and all 8 `animation-*` longhands, `cubic-bezier(...)` & `steps(n, jump-*)`, `direction`, `fill-mode`, `play-state`, multiple comma-separated animations, transform-list & 2D matrix decomposition interpolation, CSS `filter` interpolation, colors, lengths/`calc()`, `offset-distance`, path `d`, and `stroke-dasharray`. |
| CSS Transitions 1 | Supported | `transition` shorthand and `transition-property`/`duration`/`timing-function`/`delay`, interrupted transition retargeting with §3.1 reversing shortening factor, running on `SvgAnimationController`'s independent interaction clock (transitions complete even while the timeline is paused). |
| Hit-testing & pointer state | Supported | Exact geometry fill & stroke-outline hit-testing via `ParsedSvgDocument.hitTest` / `hitTestResult` honoring SVG 2 §15.6 `pointer-events` values, viewport `overflow` clipping, `non-scaling-stroke`, paint order (`z-index`), `<use>` retargeting, `:hover` / `:active`, and Compose `SvgAnimationController`, `AnimatedSvgPainter`, and `Modifier.svgPointerInteraction`. (`<clipPath>`/`<mask>`/`stroke-dasharray` gaps are not subtracted; `<text>`/`<image>`/`<foreignObject>` hit-test against their layout boxes.) |

## 7. Out of Scope

- Scripting (`<script>`), JS event handlers (`on*`), and live DOM APIs.
- Keyboard focus/form pseudo-classes (`:focus`/`:visited`) and interactive HTML form controls inside `<foreignObject>`.
- Media elements (`<audio>`, `<video>`, `<canvas>`) and implicit network/file I/O.

## 8. Architecture & Backends

- **Shared core (`commonMain`)**: XML/SVGZ parser, CSS engine, SMIL & CSS animation/transition engines, Motion Path 1 arc-length sampler, exact `pointer-events` hit-tester, geometry, transforms, filter IR & CPU 16-bit reference engine, masking, text/`<foreignObject>` layout, `SvgAnimationController`, `SvgPainter` / `AnimatedSvgPainter`, and direct Compose `Canvas`/`DrawScope` vector drawing.
- **Skiko (`skikoMain`)**: Desktop, Apple, and Web targets; caches bounded `Skia Picture` display lists per render options and target size for direct drawing, and accelerates all 10 CSS filter functions plus 16 of 17 SVG filter primitives (all except `feImage`, including `linearRGB` pipelines and SkSL shaders for turbulence, displacement, convolution, lighting, component transfer, and tiling) via Skia `ImageFilter` + SkSL `RuntimeEffect`, falling back to CPU otherwise.
- **Android (`androidMain`, `minSdk 29`)**: Hardware-safe Canvas matrix stack, `RenderNode` display-list caching on hardware canvases, scaled `Region`-backed path hit-testing, `TextShaper` (API 31+, API 29–30 fallback), and two-tier GPU filtering via `RenderEffect` (API 31+) and AGSL `RuntimeShader` (API 33+, combining zero-offscreen single-pass chains with a `HardwareBuffer`-backed multi-input/subregion AGSL executor covering 16 of 17 SVG filter primitives and `linearRGB`, all except `feImage`), falling back to CPU otherwise.
