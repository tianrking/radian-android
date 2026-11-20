package com.opendive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraEndpointTest {
    @Test
    fun acceptsManualControlPortsFromChineseInputMethods() {
        assertEquals(CameraEndpoint("10.42.0.1", 8566), CameraEndpoint.parse(" 10.42.0.1 ： 8566 "))
        assertEquals(CameraEndpoint("camera.local", 8556), CameraEndpoint.parse("camera.local"))
    }

    @Test
    fun rejectsInvalidExplicitPorts() {
        assertNull(CameraEndpoint.parse("10.42.0.1:0"))
        assertNull(CameraEndpoint.parse("10.42.0.1:65536"))
        assertNull(CameraEndpoint.parse("10.42.0.1:camera"))
    }
}
