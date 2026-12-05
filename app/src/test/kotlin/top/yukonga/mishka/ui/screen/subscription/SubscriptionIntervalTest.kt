package top.yukonga.mishka.ui.screen.subscription

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubscriptionIntervalTest {
    @Test
    fun blankOrNumericZeroKeepsTheZeroSentinel() {
        for (input in listOf("", " \t", "0", "000", " 0 ", "+0", "-0")) {
            assertEquals(0L, parseSubscriptionInterval(input), input)
        }
    }

    @Test
    fun acceptsFifteenMinutesThroughThirtyDays() {
        assertEquals(900_000L, parseSubscriptionInterval("15"))
        assertEquals(604_800_000L, parseSubscriptionInterval("10080"))
        assertEquals(2_592_000_000L, parseSubscriptionInterval("43200"))
    }

    @Test
    fun malformedOrOutOfRangeInputDoesNotBecomeZero() {
        for (input in listOf("0m", "+", "15.0", "1 5", "-15", "1", "14", "43201", "9223372036854775808")) {
            assertNull(parseSubscriptionInterval(input), input)
        }
        // 乘以 60_000 后会溢出为零。
        assertNull(parseSubscriptionInterval("1152921504606846976"))
    }
}
