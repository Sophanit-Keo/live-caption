package com.livecaption.app

import org.junit.Assert.assertEquals
import org.junit.Test

class CapturePromptTest {

    @Test
    fun commandsNameThePackageAndTheProjectMediaOp() {
        assertEquals("adb shell appops set com.livecaption.app PROJECT_MEDIA allow", CapturePrompt.allowCommand("com.livecaption.app"))
        assertEquals("adb shell appops set com.livecaption.app PROJECT_MEDIA default", CapturePrompt.resetCommand("com.livecaption.app"))
    }
}
