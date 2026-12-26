package io.github.leekin2.xgoogle.migration

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GreezeBrakeTest {

    private class FakeBigdataPolicy(private val exhausted: Boolean, private val fail: Boolean = false) {
        @Suppress("unused", "UNUSED_PARAMETER")
        fun isSsruCpuExhausted(uid: Int): Boolean {
            if (fail) error("boom")
            return exhausted
        }
    }

    private class FakeService(private val bigdata: Any?) {
        @Suppress("unused")
        fun getBigdataPolicy(): Any? = bigdata
    }

    private class FakeEventReceiver(private val plugged: Boolean, private val fail: Boolean = false) {
        @Suppress("unused")
        fun getPluging(): Boolean {
            if (fail) error("boom")
            return plugged
        }
    }

    private class FakeMode(private val service: Any?, private val eventReceiver: Any?) {
        @Suppress("unused")
        fun getService(): Any? = service

        @Suppress("unused")
        fun getEventReceiver(): Any? = eventReceiver
    }

    private class FakePolicyMaker(@Suppress("unused") val mMode: Any?)

    @Test
    fun shouldYieldToStockFreezeRequiresCpuExhaustedAndUnplugged() {
        assertTrue(DocumentsUiStartHooks.shouldYieldToStockFreeze(cpuExhausted = true, plugged = false))
        assertFalse(DocumentsUiStartHooks.shouldYieldToStockFreeze(cpuExhausted = true, plugged = true))
        assertFalse(DocumentsUiStartHooks.shouldYieldToStockFreeze(cpuExhausted = false, plugged = false))
        assertFalse(DocumentsUiStartHooks.shouldYieldToStockFreeze(cpuExhausted = false, plugged = true))
        assertFalse(DocumentsUiStartHooks.shouldYieldToStockFreeze(cpuExhausted = null, plugged = false))
        assertFalse(DocumentsUiStartHooks.shouldYieldToStockFreeze(cpuExhausted = true, plugged = null))
    }

    @Test
    fun reflectionBrakeTriggersOnlyWhenCpuExhaustedAndUnplugged() {
        val modeField = FakePolicyMaker::class.java.getDeclaredField("mMode").apply { isAccessible = true }

        val exhaustedUnplugged = FakePolicyMaker(
            FakeMode(FakeService(FakeBigdataPolicy(exhausted = true)), FakeEventReceiver(plugged = false)),
        )
        assertTrue(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(exhaustedUnplugged, 10234, modeField))

        val exhaustedPlugged = FakePolicyMaker(
            FakeMode(FakeService(FakeBigdataPolicy(exhausted = true)), FakeEventReceiver(plugged = true)),
        )
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(exhaustedPlugged, 10234, modeField))

        val normalUnplugged = FakePolicyMaker(
            FakeMode(FakeService(FakeBigdataPolicy(exhausted = false)), FakeEventReceiver(plugged = false)),
        )
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(normalUnplugged, 10234, modeField))
    }

    @Test
    fun reflectionBrakeFailsSafeOnMissingMethodsNullsAndExceptions() {
        val modeField = FakePolicyMaker::class.java.getDeclaredField("mMode").apply { isAccessible = true }

        // Missing methods on older HyperOS builds -> fail-safe false
        val legacy = FakePolicyMaker(Any())
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(legacy, 10234, modeField))

        // Null intermediates -> fail-safe false
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(FakePolicyMaker(null), 10234, modeField))
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(FakePolicyMaker(FakeMode(null, null)), 10234, modeField))
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(null, 10234, modeField))
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(legacy, 0, modeField))
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(legacy, 10234, null))

        // Exceptions inside reflection targets -> fail-safe false, never throws
        val throwingCpu = FakePolicyMaker(
            FakeMode(FakeService(FakeBigdataPolicy(exhausted = true, fail = true)), FakeEventReceiver(plugged = false)),
        )
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(throwingCpu, 10234, modeField))

        val throwingPlug = FakePolicyMaker(
            FakeMode(FakeService(FakeBigdataPolicy(exhausted = true)), FakeEventReceiver(plugged = false, fail = true)),
        )
        assertFalse(DocumentsUiStartHooks.isSsruCpuExhaustedUnplugged(throwingPlug, 10234, modeField))
    }
}
