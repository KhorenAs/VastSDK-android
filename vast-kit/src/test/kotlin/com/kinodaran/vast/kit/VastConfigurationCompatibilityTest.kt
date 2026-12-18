package com.kinodaran.vast.kit

import com.kinodaran.vast.core.VastMediaSelectionPolicy
import kotlin.test.Test
import kotlin.test.assertEquals

class VastConfigurationCompatibilityTest {
    @Test
    fun compiledKotlinCallsRetainTheOriginalDefaultMasks() {
        // Reproduce the JVM calls emitted by 0.2.0 callers that only set resolutionTimeoutSeconds.
        val type = VastConfiguration::class.java
        val mask = ((1 shl 11) - 1) xor (1 shl 2)
        val arguments = arrayOf<Any?>(0, 0.0, 7.0, null, null, null, null, null, null, null, null, mask, null)
        val constructor = type.constructors.single { it.isSynthetic && it.parameterCount == arguments.size }
        val configured = constructor.newInstance(*arguments)
        assertEquals(VastConfiguration(resolutionTimeoutSeconds = 7.0), configured)

        val policy = VastMediaSelectionPolicy(maximumBitrate = 900)
        val original = VastConfiguration(maxWrapperDepth = 8, mediaSelectionPolicy = policy)
        val copy = type.methods.single { it.name == "copy\$default" && it.parameterCount == arguments.size + 1 }
        val copied = copy.invoke(null, original, *arguments)
        val expected = VastConfiguration(maxWrapperDepth = 8, resolutionTimeoutSeconds = 7.0, mediaSelectionPolicy = policy)
        assertEquals(expected, copied)
        assertEquals(expected, original.copy(resolutionTimeoutSeconds = 7.0))
    }
}
