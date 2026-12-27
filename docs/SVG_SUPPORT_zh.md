# SVG 与 CSS 能力支持矩阵

[English](SVG_SUPPORT.md) | 简体中文

以 [W3C SVG 2 候选推荐规范](https://www.w3.org/TR/SVG2/) 及其引用的 CSS、SMIL 3 / SVG Animations、Motion Path 1、Filter Effects、Masking、Compositing 与 XML 模块为基准；兼容的 SVG 1.1、SVG Tiny 1.2 与草案扩展均在备注中标明。

- **支持** — 在无脚本渲染与声明式动画边界内按规范实现。
- **部分支持** — 覆盖常见场景，具体限制见备注。

## 1. 文档结构、XML 与模式

| 范围 | 状态 | 说明 |
| --- | --- | --- |
| SVG / SVGZ 与 XML | 支持 | UTF-8/UTF-16、SVGZ（仅 `Default`）、无命名空间根 `<svg>`、`xml:base`、有界内部 `<!ENTITY>` 与 `ID` `<!ATTLIST>`（拒绝外部实体）。`<script>` 与 `on*` 属性在 `Default` 忽略，`on*` 在 `Readme` 拒绝。 |
| 结构元素 | 支持 | `<svg>`、`<g>`、`<defs>`、`<symbol>`、`<use>`（阴影树继承、引用未知 SVG 容器内 ID 及 `<use>` 事件重定向）、`<a>`（`linkRegions`/`hitTest`）、`<title>`/`<desc>`（暴露于 `ParsedSvgDocument`）、`<metadata>`。 |
| 条件处理 | 支持 | `<switch>`、`requiredFeatures`（SVG 1.1 静态集含 `SVG-static`、`Animation` 及 Tiny 1.2 静态集）、`requiredExtensions`（XHTML）、`requiredFormats`、`requiredFonts`、`systemLanguage`。 |
| 视图与覆盖 | 支持 | `<view>`、`#id`、`#svgView(...)`、`xpointer(id(...))`，以及 `SvgRenderOptions` 类型化覆盖（`viewBox`、`preserveAspectRatio`、`targetId`、`renderDpi`、`sampleTimeMillis`、`cssVariables`、`interactionState`）。 |
| `SvgInput.Readme` | 支持 | 受限沙箱子集：允许受严格本地 `#id` 引用、属性白名单与工作量预算约束的声明式 SMIL 动画（仅时钟/同步基准定时，禁止事件触发及修改 `href`/`style`/`on*`/非本地 `url()`），同时拒绝 SVGZ、`<!DOCTYPE>`、处理指令、`on*`、`style`/`<style>`、`<image>`、`<foreignObject>`，并忽略外部回调、`additionalCss`、`cssVariables` 与 `interactionState`。 |

## 2. CSS 级联、选择器、值与色彩

| 范围 | 状态 | 说明 |
| --- | --- | --- |
| 级联与变量 | 支持 | CSS Cascade 4–5（UA/表现属性/作者/内联/SMIL/CSS 动画/`!important`/过渡优先级、`@layer`、含 `revert-layer` 的宽关键字）、`--*`/`var()`（支持根级 `cssVariables` 注入、循环检测与工作量预算）。 |
| 选择器与嵌套 | 支持 | Selectors 4（`:is`/`:where`/`:not`/`:has`、含 `of S` 的 `:nth-*`、`:lang`、`:link`/`:any-link`、`:target`、`:scope`、`:dir`、`:hover`、`:active`、`::first-letter`）及有界 CSS Nesting 1。 |
| At 规则与媒体查询 | 支持 | `@media`（MQ 4–5 范围语法、`prefers-color-scheme`、静态特性）、`@supports`、`@import`、`@namespace`、`@layer`、`@keyframes`/`@-webkit-keyframes`、`@font-face`（含 `tech(...)`）、`@color-profile`。 |
| 值与数学函数 | 支持 | CSS Values 4 数学函数（`calc`/`min`/`max`/`clamp`、取整/幂指/三角与反三角、常数）及绝对、视口与字体相对单位。 |
| 色彩与 ICC | 支持 | CSS Color 4–5（十六进制、命名色、`currentColor`、`rgb`/`hsl`/`hwb`/`lab`/`lch`/`oklab`/`oklch`、`color()` 空间、`color-mix()`、`light-dark()`、系统色）、ICC v2/v4、CMYK JPEG、覆盖时剥离内嵌配置。 |

## 3. 几何、变换与绘制

| 范围 | 状态 | 说明 |
| --- | --- | --- |
| 形状、路径与视口 | 支持 | 全部基础形状、`<path>`（椭圆弧及 SVG Paths 草案 `B/b` bearing）、`viewBox`、`preserveAspectRatio`（含 `defer`）、Tiny 1.2 `viewport-fill`/`viewport-fill-opacity`。 |
| 变换与路径运动 | 支持 | CSS Transforms 1–2（2D、3D 投影、独立 `translate`/`rotate`/`scale`、`transform-origin`、`transform-box`、`calc()`/`%`）与 CSS Motion Path 1（`offset` 简写、`offset-path` 支持 `path()`/基本形状/`ray()`/`url(#id)`、`offset-distance`、`offset-rotate`、`offset-anchor`、`offset-position`）。 |
| 绘制服务器、描边与标记 | 支持 | `<linearGradient>`、`<radialGradient>`（`fr`、切线外填充、`linearRGB`）、`<pattern>`（有界瓦片缓存）、Tiny 1.2 `<solidColor>`、`paint-order`、`context-fill`/`context-stroke`、`pathLength`、`non-scaling-stroke`、`miter-clip`/`arcs`、`<marker>`（含 `auto-start-reverse`）。 |
| 嵌入图像（`<image>`） | 支持 | PNG、JPEG、GIF、WebP、AVIF 与嵌套 SVG（独立静态模式）；`object-fit`/`object-position`、`image-rendering`。 |

## 4. 裁剪、遮罩、滤镜与合成

| 范围 | 状态 | 说明 |
| --- | --- | --- |
| 裁剪与遮罩 | 支持 | `<clipPath>`、CSS `clip-path` 基本形状（`inset`/`circle`/`ellipse`/`polygon`/`rect`/`xywh`/`path`/`shape`）、旧版 `clip: rect(...)`、`<mask>`（`alpha`/`luminance`）、多层 `mask-*`、CSS 渐变遮罩、`mask-border`。 |
| 滤镜（Filter Effects 1） | 支持 | 全部 17 个 SVG 滤镜原语（含 `BackgroundImage`/`BackgroundAlpha`/`FillPaint`/`StrokePaint`）与全部 10 个 CSS `filter` 函数；符合条件的滤镜支持 GPU/Skia 加速，其余自动回退 CPU 软算（`softwareFiltering = true` 强制软算）。 |
| 合成与混合 | 支持 | 全部 16 种 `mix-blend-mode`、`isolation`、`opacity` 与 `color-interpolation="linearRGB"` 线性合成。 |

## 5. 文本、字体与 `<foreignObject>`

| 范围 | 状态 | 说明 |
| --- | --- | --- |
| 文本排版与双向文本 | 支持 | `<text>`、`<tspan>`、`<textPath>`（`startOffset`/`side`/`method="stretch"`）、`<tref>`、`<altGlyph>`、逐字定位/`rotate`、`textLength`/`lengthAdjust`、`inline-size` 换行、Tiny 1.2 `<textArea>`/`<tbreak>`、BiDi（`plaintext`/isolate）、竖排 `writing-mode`/`text-orientation` 与基线。 |
| 空白与换行 | 支持 | CSS Text 3–4（`white-space`、`tab-size`、`text-transform`、`word-break`、`overflow-wrap`、`line-break`、CJK 禁则）及 `text-overflow: clip \| ellipsis`。 |
| 字体与装饰 | 支持 | 系统字体、`SvgFontResolver`、`@font-face`（TTF/OTF/TTC/WOFF，WOFF2 依赖平台字体加载器）、SVG `<font>`、可变字体轴与 `font-variation-settings`/`font-optical-sizing`、`font-synthesis`、OpenType 特性（`font-feature-settings`、`font-variant` `caps`/`ligatures`/`numeric`/`position`/`east-asian`）、`font-size-adjust`、`font-stretch`/`font-width`、`text-rendering`（`optimizeSpeed` 关闭抗锯齿）、`text-decoration-*`/`text-underline-offset`（按 SVG 2 §11.11 沿用元素 `fill`/`stroke` 绘制）。 |
| `<foreignObject>` XHTML | 部分支持 | 静态块/行内流、浮动、表格、Flexbox、CSS Grid、`position` + `z-index`、`border-radius`、`box-shadow`、`outline`、背景与 `<img>`/`<svg>`；复杂多层叠放上下文有简化。 |

## 6. 声明式动画与交互状态

| 范围 | 状态 | 说明 |
| --- | --- | --- |
| SMIL / SVG 动画 | 支持 | `<animate>`、`<animateTransform>`、`<animateMotion>`（含 `<mpath>`、`rotate="auto\|auto-reverse\|<angle>"`）、`<animateColor>`、`<set>`。支持 SMIL 3 时钟值、多区间 `begin`/`end`、有界 DAG 同步基准（`id.begin`/`id.end`）、事件定时（`click`/`mouseover`/`mouseout`/`mousedown`/`mouseup`）、`repeatCount`/`repeatDur`、`min`/`max`、`restart`、`fill="remove\|freeze"`、`calcMode="discrete\|linear\|paced\|spline"`（`keyTimes`/`keySplines`/`keyPoints`）、`additive`/`accumulate`、Sandwich 合成序与同构路径 `d` 形变插值。 |
| CSS Animations 1 | 支持 | `@keyframes`/`@-webkit-keyframes`、`animation` 简写及全部 8 个 `animation-*` 长属性、`cubic-bezier(...)` 与 `steps(n, jump-*)`、`direction`、`fill-mode`、`play-state`、多动画叠加、变换列表与 2D 矩阵分解插值、CSS `filter` 插值、色彩、长度/`calc()`、`offset-distance`、路径 `d` 及 `stroke-dasharray`。 |
| CSS Transitions 1 | 支持 | `transition` 简写及 `transition-property`/`duration`/`timing-function`/`delay`，支持 §3.1 中断折返缩短因子；运行在 `SvgAnimationController` 独立交互时钟上（时间轴暂停时过渡仍平滑完成）。 |
| 命中测试与指针状态 | 支持 | `ParsedSvgDocument.hitTest`/`hitTestResult` 基于精确填充路径与描边轮廓的几何命中，遵循 SVG 2 §15.6 `pointer-events` 规则、视口 `overflow` 裁剪、`non-scaling-stroke`、绘制顺序（`z-index`）与 `<use>` 重定向；支持 `:hover`/`:active` 及 Compose `SvgAnimationController`、`AnimatedSvgPainter`、`Modifier.svgPointerInteraction`（命中不扣除 `<clipPath>`/`<mask>`/`stroke-dasharray` 间隙；`<text>`/`<image>`/`<foreignObject>` 按布局边界框命中）。 |

## 7. 超出范围

- 脚本（`<script>`）、JS 事件处理属性（`on*`）与动态 DOM API。
- 键盘焦点/表单伪类（`:focus`/`:visited`）与 `<foreignObject>` 内的可交互 HTML 表单控件。
- 音视频媒体元素（`<audio>`、`<video>`、`<canvas>`）及隐式网络/文件 I/O。

## 8. 架构与后端

- **共享核心（`commonMain`）**：XML/SVGZ 解析、CSS 引擎、SMIL 与 CSS 动画/过渡引擎、Motion Path 1 弧长切线采样、精确 `pointer-events` 命中查询、几何与变换、滤镜 IR 与 16 位 CPU 软算参考实现、遮罩、文本/`<foreignObject>` 排版、`SvgAnimationController`、`SvgPainter`/`AnimatedSvgPainter` 及 Compose `Canvas`/`DrawScope` 矢量直绘。
- **Skiko（`skikoMain`）**：Desktop、Apple 与 Web 共享；直绘通过 `Skia Picture` 按选项/尺寸有界缓存并复用显示列表；除 `feImage` 外的 16 个 SVG 滤镜原语（含 `linearRGB` 管线与 `feTurbulence`/`feDisplacementMap`/`feConvolveMatrix`/光照等 SkSL 着色器）及全部 CSS 滤镜通过 Skia `ImageFilter` + SkSL `RuntimeEffect` 在 Compose `Canvas` 上执行零回读 GPU 滤镜层、在位图光栅化上走原生 SIMD，其余情况回退至 CPU 软算。
- **Android（`androidMain`，`minSdk 29`）**：硬件画布安全的矩阵栈追踪、硬件画布 `RenderNode` 显示列表缓存、基于缩放局部 `Region` 的路径精确命中、`TextShaper`（API 31+，API 29–30 回退），以及在硬件画布与大尺寸离屏 `HardwareRenderer` 上通过单趟 GPU `RenderEffect`（API 31+）与 API 33+ AGSL `RuntimeShader`（含两级执行器：零离屏单趟及基于 GPU `HardwareBuffer` 的多输入/逐原语子区域 AGSL，覆盖除 `feImage` 外的 16 个滤镜原语与 `linearRGB`）加速滤镜，其余回退至 CPU 软算。
