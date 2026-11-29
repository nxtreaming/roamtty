package io.itermux.app.session

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceForegroundTypeTest {
    @Test fun microphoneForegroundTypeUsesApi30Through33AndKeepsSpecialUseFrom34() {
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val special = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        for (api in 26..29) assertEquals(0, sessionForegroundType(api, true))
        for (api in 30..33) {
            assertEquals(0, sessionForegroundType(api, false))
            assertEquals(mic, sessionForegroundType(api, true))
        }
        assertEquals(special, sessionForegroundType(34, false))
        assertEquals(special or mic, sessionForegroundType(34, true))
    }
}
