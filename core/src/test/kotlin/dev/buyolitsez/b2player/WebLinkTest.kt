package dev.buyolitsez.b2player

import kotlin.test.Test
import kotlin.test.assertEquals

class WebLinkTest {
    @Test fun showsTheSiteThatOpens() {
        assertEquals("Review (pitchfork.com)", webLinkText("Review", "https://www.pitchfork.com/a?b=c"))
        assertEquals("pitchfork.com", webLinkText("pitchfork.com", "https://pitchfork.com/"))
        // what is before the @ is a user name, not the site
        assertEquals("pitchfork.com (example.org)", webLinkText("pitchfork.com", "https://pitchfork.com@example.org/"))
        // not a valid address: the whole of it
        assertEquals("Review (https://a b/)", webLinkText("Review", "https://a b/"))
    }
}
