package com.evsuite.tasker.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

class WebhookClientTest {

    /** A server that fails to connect, fails to answer, or answers [code]. */
    private class FakeConnection(
        url: URL,
        private val onConnect: IOException? = null,
        private val onAnswer: IOException? = null,
        private val code: Int = 200,
        private val location: String? = null
    ) : HttpURLConnection(url) {
        val written = ByteArrayOutputStream()
        override fun connect() { onConnect?.let { throw it } }
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getOutputStream() = written
        override fun getResponseCode(): Int = onAnswer?.let { throw it } ?: code
        override fun getHeaderField(name: String?) = location.takeIf { name == "Location" }
    }

    private val hook = "https://example.invalid/hook"

    @Test fun `cleartext webhook is refused before network access`() {
        val result = WebhookClient.call("GET", "http://example.invalid/hook", null)
        assertFalse(result.ok)
        assertEquals("HTTPS required", result.detail)
    }

    @Test fun `malformed webhook URL is refused`() {
        val result = WebhookClient.call("POST", "not a URL", "{}")
        assertFalse(result.ok)
        assertEquals("invalid URL", result.detail)
    }

    @Test fun `no connection means the request never left`() {
        val result = WebhookClient.call("GET", hook, null) { FakeConnection(it, onConnect = UnknownHostException("x")) }
        assertFalse(result.ok)
        assertTrue(result.unsent)
    }

    @Test fun `a late or failed answer may follow a request that was acted on`() {
        val late = WebhookClient.call("GET", hook, null) { FakeConnection(it, onAnswer = SocketTimeoutException("timeout")) }
        assertFalse(late.ok)
        assertFalse(late.unsent)
        val refused = WebhookClient.call("GET", hook, null) { FakeConnection(it, code = 504) }
        assertEquals("HTTP 504", refused.detail)
        assertFalse(refused.unsent)
    }

    @Test fun `a redirect that leads nowhere was still received once`() {
        val result = WebhookClient.call("GET", hook, null) {
            if (it.path == "/hook") FakeConnection(it, code = 302, location = "/next")
            else FakeConnection(it, onConnect = SocketTimeoutException("connect timed out"))
        }
        assertFalse(result.ok)
        assertFalse(result.unsent)
    }

    @Test fun `a POST still sends its body`() {
        lateinit var connection: FakeConnection
        val result = WebhookClient.call("POST", hook, "{\"a\":1}") { FakeConnection(it).also { c -> connection = c } }
        assertTrue(result.ok)
        assertEquals("{\"a\":1}", connection.written.toString("UTF-8"))
    }
}
