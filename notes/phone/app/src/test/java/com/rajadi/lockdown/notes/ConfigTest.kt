package com.rajadi.lockdown.notes

import com.rajadi.lockdown.notes.data.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ConfigTest {
    private val aws = "https://abc123.lambda-url.us-east-1.on.aws"

    @Test fun plainHttpOnlyToTheTestServerOnThisPc() {
        assertNull(Config.problemWith("http://10.0.2.2:8790", "tok", debug = true))
        assertNull(Config.problemWith("http://127.0.0.1:8790/", "tok", debug = true))
        assertNull(Config.problemWith("http://LOCALHOST:8790", "tok", debug = true))
        // The debug network rules block plain HTTP to anything else, so it could never connect.
        assertNotNull(Config.problemWith("http://192.168.1.5:8790", "tok", debug = true))
        assertNotNull(Config.problemWith("http://10.0.2.2.example.com", "tok", debug = true))
        // Release builds: HTTPS only.
        assertEquals("The address must start with https://", Config.problemWith("http://10.0.2.2:8790", "tok", debug = false))
        assertNull(Config.problemWith(aws, "tok", debug = false))
        assertEquals("Enter the notes address.", Config.problemWith("  ", "tok", debug = true))
    }

    @Test fun theTokenMustBePrintableAscii() {
        assertNull(Config.problemWith(aws, "  Ab3_-x.~  ", debug = false))
        assertEquals("Enter the phone token.", Config.problemWith(aws, " ", debug = false))
        // Each of these would make the request header throw, or is a pasting slip.
        assertNotNull(Config.problemWith(aws, "abc\u0007def", debug = false))
        assertNotNull(Config.problemWith(aws, "abcédef", debug = false))
        assertNotNull(Config.problemWith(aws, "abc def", debug = false))
    }
}
