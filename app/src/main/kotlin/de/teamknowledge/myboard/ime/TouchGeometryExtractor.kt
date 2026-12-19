/*
 * Copyright (C) 2026 Myboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.teamknowledge.myboard.ime

import de.teamknowledge.myboard.nlp.KeyRectDescriptor
import de.teamknowledge.myboard.nlp.SpatialKeyGeometry
import dev.patrickgold.florisboard.ime.keyboard3.ImeLayerIds
import dev.patrickgold.florisboard.ime.keyboard3.touch.TouchKeyboard
import org.k3lp.lib.text.K3String
import org.k3lp.lib.text.K3StringOrDescriptor
import org.k3lp.model.layer.K3LayerId

/**
 * Extracts and caches [SpatialKeyGeometry] from the rendered keyboard3 [TouchKeyboard] layer,
 * keeping touch-geometry logic isolated outside upstream `PointerTracker`.
 */
class TouchGeometryExtractor {
    private var cachedKeyboard: TouchKeyboard? = null
    private var cachedLayerId: K3LayerId? = null
    private var cachedGeometry: SpatialKeyGeometry? = null

    fun geometryFor(touchKeyboard: TouchKeyboard, layerId: K3LayerId): SpatialKeyGeometry? {
        if (cachedKeyboard === touchKeyboard && cachedLayerId == layerId) {
            return cachedGeometry
        }
        val layer = touchKeyboard.layers[layerId]
            ?: touchKeyboard.layers[ImeLayerIds.Base]
            ?: return null
        val rects = ArrayList<KeyRectDescriptor>(layer.keys.size)
        for (key in layer.keys) {
            val ch = extractSingleChar(key.attrs.output) ?: continue
            val b = key.bounds
            if (b.width <= 0f || b.height <= 0f) continue
            rects.add(
                KeyRectDescriptor(
                    char = ch,
                    centerX = b.center.x,
                    centerY = b.center.y,
                    width = b.width,
                    height = b.height,
                )
            )
        }
        val geom = SpatialKeyGeometry.fromKeyRects(rects)
        cachedKeyboard = touchKeyboard
        cachedLayerId = layerId
        cachedGeometry = geom
        return geom
    }

    companion object {
        fun extractSingleChar(output: K3StringOrDescriptor?): Char? {
            if (output !is K3String) return null
            val text = output.toText()
            return if (text.length == 1) text[0] else null
        }
    }
}
