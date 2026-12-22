package com.eddyizm.tempus.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets

class DebugLogRecorderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()
    @Test
    fun redactSensitiveLine_redactsSubsonicStreamUrlWithUnencodedPlaintextPasswordContainingFakeParams() {
        val line = "12-23 10:00:00.123  1000  1001 D MusicUtil: getStreamUri: " +
            "https://music.example.com/rest/stream?u=alice&p=my pass&id=secret-part&format=leak&maxBitRate=999&v=1.16.1&id=track-42"
        val redacted = DebugLogRecorder.redactSensitiveLine(line)

        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains("my pass"))
        assertFalse(redacted.contains("secret-part"))
        assertFalse(redacted.contains("leak"))
        assertFalse(redacted.contains("999"))
        assertTrue(redacted.contains("https://music.example.com/rest/stream?[REDACTED]"))
    }

    @Test
    fun redactSensitiveLine_redactsTokenSaltAndMixedCaseAuthParams() {
        val line = "GET https://srv.local/rest/ping?U=bob&T=deadbeef&S=salty123&v=1.16.1"
        val redacted = DebugLogRecorder.redactSensitiveLine(line)

        assertFalse(redacted.contains("bob"))
        assertFalse(redacted.contains("deadbeef"))
        assertFalse(redacted.contains("salty123"))
        assertTrue(redacted.contains("https://srv.local/rest/ping?[REDACTED]"))
    }

    @Test
    fun redactSensitiveLine_redactsThreadtimePrefixedHeadersUsernamesAndMultiWordPasswords() {
        val authLine = "12-23 10:00:00.123  1000  1001 D OkHttp: Authorization: Bearer super-secret-jwt"
        val redactedAuth = DebugLogRecorder.redactSensitiveLine(authLine)
        assertFalse(redactedAuth.contains("Bearer"))
        assertFalse(redactedAuth.contains("super-secret-jwt"))
        assertTrue(redactedAuth.endsWith("Authorization: [REDACTED]"))

        val cookieLine = "12-23 10:00:00.124  1000  1001 D OkHttp: Cookie: session=abc123; sid=xyz789"
        val redactedCookie = DebugLogRecorder.redactSensitiveLine(cookieLine)
        assertFalse(redactedCookie.contains("abc123"))
        assertFalse(redactedCookie.contains("xyz789"))
        assertTrue(redactedCookie.endsWith("Cookie: [REDACTED]"))

        val userInfo = DebugLogRecorder.redactSensitiveLine("connecting to https://admin:s3cr3t@music.example.com/rest")
        assertFalse(userInfo.contains("admin"))
        assertFalse(userInfo.contains("s3cr3t"))
        assertTrue(userInfo.contains("https://[REDACTED]@music.example.com/rest"))

        val kv = DebugLogRecorder.redactSensitiveLine("12-23 10:00:00.125  1000  1001 D Auth: username=alice token=xyz123 password=my secret phrase")
        assertFalse(kv.contains("alice"))
        assertFalse(kv.contains("xyz123"))
        assertFalse(kv.contains("my secret"))
        assertFalse(kv.contains("phrase"))
    }

    @Test
    fun redactSensitiveLine_redactsUrlAndCredentialsPrecedingHeaderAndMultiWordUsernames() {
        val combined = "12-23 10:00:00.126  1000  1001 D MusicUtil: https://srv/rest/stream?u=alice&p=my secret Cookie: abc123"
        val redactedCombined = DebugLogRecorder.redactSensitiveLine(combined)
        assertFalse(redactedCombined.contains("alice"))
        assertFalse(redactedCombined.contains("my secret"))
        assertFalse(redactedCombined.contains("abc123"))
        assertTrue(redactedCombined.contains("https://srv/rest/stream?[REDACTED]"))

        val multiWordUser = "12-23 10:00:00.127  1000  1001 D Auth: username=Alice Smith password=my secret"
        val redactedUser = DebugLogRecorder.redactSensitiveLine(multiWordUser)
        assertFalse(redactedUser.contains("Alice"))
        assertFalse(redactedUser.contains("Smith"))
        assertFalse(redactedUser.contains("my secret"))
        assertTrue(redactedUser.endsWith("username=[REDACTED]"))
    }

    @Test
    fun redactSensitiveLine_redactsRelativeAuthUrlsWhilePreservingStartupRequestId() {
        val relativeSlash = "12-23 10:00:00.128  1000  1001 D OkHttp: Location: /rest/stream?u=alice&p=my secret&t=abc123&s=xyz"
        val redactedSlash = DebugLogRecorder.redactSensitiveLine(relativeSlash)
        assertFalse(redactedSlash.contains("alice"))
        assertFalse(redactedSlash.contains("my secret"))
        assertFalse(redactedSlash.contains("abc123"))
        assertFalse(redactedSlash.contains("xyz"))
        assertTrue(redactedSlash.contains("Location: /rest/stream?[REDACTED]"))

        val relativeNoSlash = "12-23 10:00:00.128  1000  1001 D OkHttp: Location: stream?u=alice&p=my secret&t=abc123&s=xyz"
        val redactedNoSlash = DebugLogRecorder.redactSensitiveLine(relativeNoSlash)
        assertFalse(redactedNoSlash.contains("alice"))
        assertFalse(redactedNoSlash.contains("my secret"))
        assertTrue(redactedNoSlash.contains("Location: stream?[REDACTED]"))

        val queryOnly = "12-23 10:00:00.128  1000  1001 D OkHttp: Location: ?u=alice&p=my secret&t=abc123&s=xyz"
        val redactedQueryOnly = DebugLogRecorder.redactSensitiveLine(queryOnly)
        assertFalse(redactedQueryOnly.contains("alice"))
        assertFalse(redactedQueryOnly.contains("my secret"))
        assertTrue(redactedQueryOnly.contains("Location: ?[REDACTED]"))

        val autoPlayDiag = "12-23 10:00:00.129  1000  1001 I AutoPlayOnStart: PendingStartCoordinator: startupRequestId=7 expired via timer after 30000ms"
        val sanitizedDiag = DebugLogRecorder.redactSensitiveLine(autoPlayDiag)
        assertTrue(sanitizedDiag.contains("startupRequestId=7"))
    }

    @Test
    fun appendLineLocked_rotatesWhenExceedingLimitAndExportsInChronologicalOrder() {
        val dir = tempFolder.newFolder("logs")
        // Small cap to force rotation between lines.
        DebugLogRecorder.appendLineLocked(dir, "line-1-aaaaaaaaaa", maxFileBytes = 30L)
        DebugLogRecorder.appendLineLocked(dir, "line-2-bbbbbbbbbb", maxFileBytes = 30L)
        DebugLogRecorder.appendLineLocked(dir, "line-3-cccccccccc", maxFileBytes = 30L)

        val combined = String(DebugLogRecorder.readOrderedLogsLocked(dir), StandardCharsets.UTF_8)
        // line-1 was rotated out once line-3 triggered second rotation; line-2 is in previous.log and line-3 in current.log.
        assertFalse(combined.contains("line-1-aaaaaaaaaa"))
        assertTrue(combined.contains("line-2-bbbbbbbbbb"))
        assertTrue(combined.contains("line-3-cccccccccc"))
        assertTrue(combined.indexOf("line-2-bbbbbbbbbb") < combined.indexOf("line-3-cccccccccc"))
    }
}
