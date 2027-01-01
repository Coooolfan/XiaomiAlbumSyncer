package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.controller.CrontabCurrentStats
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DebugServiceTest {
    @Test fun interpretedVmOverridesConfiguredMode() {
        assertEquals("interpreted", currentJvmMode("interpreted mode, sharing", "c1"))
        assertEquals("interpreted", currentJvmMode("Interpreted mode", "mixed"))
        assertEquals("c1", currentJvmMode("mixed mode", "c1"))
        assertEquals("mixed", currentJvmMode("mixed mode", null))
        assertEquals("mixed", currentJvmMode("mixed mode", "unknown"))
        assertEquals(currentJvmMode(), CrontabCurrentStats().jvmMode)
    }

    @Test fun diagnosticsOnlyIncludeKnownBooleanFlags() {
        val props = mapOf("xas.ugos.proc" to "true", "xas.ugos.cpuinfo" to "false", "xas.ugos.args" to "private-value")
        val saved = props.keys.associateWith { System.getProperty(it) }
        try {
            props.forEach { (key, value) -> System.setProperty(key, value) }
            val debug = DebugService().getDebugInfo()
            assertTrue(debug.contains("java.vm.info: ${System.getProperty("java.vm.info")}"))
            assertTrue(debug.contains("xas.jvm.mode: ${currentJvmMode()}"))
            assertTrue(debug.contains("xas.ugos.proc: true"))
            assertTrue(debug.contains("xas.ugos.cpuinfo: false"))
            assertFalse(debug.contains("private-value"))
            System.setProperty("xas.ugos.cpuinfo", "private-value")
            assertFalse(DebugService().getDebugInfo().contains("private-value"))
        } finally {
            saved.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
        }
    }
}
