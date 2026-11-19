package com.rajadi.lockdown.notify.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTest {
    private val inbox = "https://abc.lambda-url.us-east-1.on.aws"

    @Test
    fun theSameInboxTypedDifferentlyIsNoChange() {
        assertFalse(Config.addressChanged(inbox, " $inbox/ "))
    }

    @Test
    fun anotherInboxIsAChange() {
        assertTrue(Config.addressChanged(inbox, "https://xyz.lambda-url.us-east-1.on.aws"))
    }

    @Test
    fun theFirstSetupIsNoChange() {
        assertFalse(Config.addressChanged(null, inbox))
    }
}
