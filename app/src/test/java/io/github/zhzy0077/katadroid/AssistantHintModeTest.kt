package io.github.zhzy0077.katadroid

import io.github.zhzy0077.katadroid.assistant.AssistantHintMode
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantHintModeTest {
    @Test fun unknownOrNullDefaultsToFull() {
        assertEquals(AssistantHintMode.FULL, AssistantHintMode.fromName(null))
        assertEquals(AssistantHintMode.FULL, AssistantHintMode.fromName(""))
        assertEquals(AssistantHintMode.FULL, AssistantHintMode.fromName("bogus"))
    }

    @Test fun everyStoredNameRoundTrips() {
        for (mode in AssistantHintMode.entries) {
            assertEquals(mode, AssistantHintMode.fromName(mode.name))
        }
    }
}
