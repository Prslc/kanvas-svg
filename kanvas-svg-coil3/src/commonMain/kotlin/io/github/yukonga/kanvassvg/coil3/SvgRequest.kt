package io.github.yukonga.kanvassvg.coil3

import androidx.compose.ui.graphics.Color
import coil3.Extras
import coil3.request.ImageRequest
import coil3.request.Options
import io.github.yukonga.kanvassvg.SvgRenderOptions

private class Presentation(val color: Color?, val dark: Boolean?, val variables: Map<String, String>)
private val presentation = Extras.Key<Presentation?>(null)

/** Overrides factory colors and merges CSS variables for this request. Call after setting the cache key. */
public fun ImageRequest.Builder.kanvasSvg(
    currentColor: Color? = null,
    darkMode: Boolean? = null,
    cssVariables: Map<String, String> = emptyMap(),
): ImageRequest.Builder = apply {
    val variables = cssVariables.toMap()
    extras[presentation] = Presentation(currentColor, darkMode, variables)
    memoryCacheKeyExtra("kanvas-svg", buildString {
        append(currentColor?.value).append('/').append(darkMode)
        for (name in variables.keys.sorted()) {
            val value = variables.getValue(name)
            append('/').append(name.length).append(':').append(name)
            append(value.length).append(':').append(value)
        }
    })
}

internal fun Options.svgRenderOptions(defaults: SvgRenderOptions): SvgRenderOptions {
    val overrides = extras[presentation] ?: return defaults
    return defaults.newBuilder().apply {
        overrides.color?.let { currentColor = it }
        overrides.dark?.let { darkMode = it }
        cssVariables = cssVariables + overrides.variables
    }.build()
}
