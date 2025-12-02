package com.simplemobiletools.commons.compose.extensions

import androidx.compose.foundation.Indication
import androidx.compose.foundation.IndicationNode
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier

@Immutable
object NoRippleIndication : Indication {
    @Composable
    override fun createInstance(interactionSource: InteractionSource): IndicationNode {
        return object : IndicationNode {
            override fun IndicationNode.update() {
                // no-op, no ripple
            }

            override fun Modifier.applyIndication(): Modifier = this
        }
    }
}
