// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class MobilePlaybackRecoveryTest {
    private fun model(id: String = "123") =
        """{"code":0,"data":{"$id":{"video_model":{"video_list":[{"codec_type":"h264","vwidth":720,"vheight":1280,"main_url":"https://example.org/video.mp4"}]}}}}"""

    private inner class Fixture {
        var registrations = 0
        var body: (Request) -> String = { model() }
        var status = 200
        var retryAfter: (Request) -> String? = { null }
        var onRegistration: () -> Unit = {}
        val requests = mutableListOf<Request>()
        val deadlines = mutableListOf<Long>()
        val callTimeouts = mutableListOf<Long>()
        val session = PlaybackDeviceSession {
            registrations++
            deadlines += RequestScope.deadlineAtMost(Long.MAX_VALUE)
            onRegistration()
            DeviceRegister.Registered((100 + registrations).toString(), (200 + registrations).toString())
        }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            deadlines += chain.call().timeout().deadlineNanoTime()
            callTimeouts += chain.call().timeout().timeoutNanos()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(body(request).toResponseBody()).apply {
                    retryAfter(request)?.let { header("Retry-After", it) }
                }.build()
        }.build()
        fun repository() = ContentRepository(http, playbackSession = session)
        fun prime() { assertEquals(1, repository().streamLadderWithCompatibility("123").renditions.size) }
    }

    @Test fun nextEpisodeUsesTheAlternateWhenThePrimaryAndFirstTabAreEmpty() {
        val fixture = Fixture().apply { prime(); requests.clear(); deadlines.clear() }
        fixture.body = { request ->
            if (request.url.host == PlayRetryPlan.host(1)) model("124") else ""
        }

        val rendition = fixture.repository().streamLadderWithCompatibility("124").renditions.single()

        assertEquals("https://example.org/video.mp4", rendition.url)
        assertEquals(listOf("POST", "GET", "GET"), fixture.requests.map { it.method })
        assertEquals(PlayRetryPlan.hosts.take(2), fixture.requests.drop(1).map { it.url.host })
        assertTrue(fixture.requests.drop(1).all { it.url.queryParameter("video_id") == "124" })
        assertEquals(listOf("101"), fixture.requests.map { it.url.queryParameter("device_id") }.distinct())
        assertEquals(1, fixture.registrations)
        assertEquals(1, fixture.deadlines.distinct().size)
    }

    @Test fun nextEpisodeUsesLfWhenThePrimaryAndBothTabRoutesAreEmpty() {
        val fixture = Fixture().apply { prime(); requests.clear(); deadlines.clear() }
        fixture.body = { request ->
            if (request.url.host == PlayRetryPlan.host(2)) model("124") else ""
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7)

        val rendition = RequestScope.withDeadline(deadline) {
            fixture.repository().streamLadderWithCompatibility("124").renditions.single()
        }

        assertEquals("https://example.org/video.mp4", rendition.url)
        assertEquals(listOf("POST", "GET", "GET", "GET"), fixture.requests.map { it.method })
        assertEquals(PlayRetryPlan.hosts, fixture.requests.drop(1).map { it.url.host })
        assertTrue(fixture.requests.drop(1).all { it.url.queryParameter("video_id") == "124" })
        assertEquals(listOf("101"), fixture.requests.map { it.url.queryParameter("device_id") }.distinct())
        assertEquals(1, fixture.registrations)
        assertEquals(listOf(deadline), fixture.deadlines.distinct())
    }

    @Test fun alternateTimeoutAfterAnEmptyTabDoesNotReplaceTheIdentity() {
        for (index in 1..2) {
            val timeout = SocketTimeoutException("fixture")
            val fixture = Fixture().apply { prime(); requests.clear() }
            fixture.body = { request ->
                if (request.url.host == PlayRetryPlan.host(index)) throw timeout
                ""
            }

            val error = assertThrows(SocketTimeoutException::class.java) {
                fixture.repository().streamLadderWithCompatibility("124")
            }

            assertSame(timeout, error)
            assertEquals(1, fixture.registrations)
            assertEquals(PlayRetryPlan.hosts, fixture.requests.drop(1).map { it.url.host })
        }
    }

    @Test fun primaryTimeoutLeavesTimeToTryTheLastHostAfterMixedTabFailures() {
        for (timedOutHost in PlayRetryPlan.hosts.take(2)) {
            val fixture = Fixture().apply { prime(); requests.clear(); deadlines.clear(); callTimeouts.clear() }
            fixture.body = { request ->
                if (request.method == "POST" || request.url.host == timedOutHost)
                    throw SocketTimeoutException("fixture")
                if (request.url.host == PlayRetryPlan.host(2)) model("124") else ""
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7)

            val ladder = RequestScope.withDeadline(deadline) {
                fixture.repository().streamLadderWithCompatibility("124")
            }
            assertEquals("https://example.org/video.mp4", ladder.renditions.single().url)
            assertEquals(PlayRetryPlan.hosts, fixture.requests.drop(1).map { it.url.host })
            assertEquals(listOf(deadline), fixture.deadlines.distinct())
            assertTrue(fixture.callTimeouts[0] in 1L..TimeUnit.SECONDS.toNanos(5))
            assertTrue(fixture.callTimeouts[1] > 0 && fixture.callTimeouts[2] > 0)
            assertEquals(listOf("101"), fixture.requests.map { it.url.queryParameter("device_id") }.distinct())
            assertEquals(1, fixture.registrations)
        }
    }

    @Test fun emptyAlternatesAfterPrimaryTimeoutKeepTheSessionAndExplainTheFailedStage() {
        val fixture = Fixture().apply { prime(); requests.clear() }
        val timeout = SocketTimeoutException("fixture")
        fixture.body = { request -> if (request.url.host == "reading.snssdk.com") throw timeout else "" }

        val problem = assertThrows(SocketTimeoutException::class.java) {
            fixture.repository().streamLadderWithCompatibility("124")
        }
        assertSame(timeout, problem)
        assertEquals(1, fixture.registrations)
        assertEquals(listOf("POST", "GET", "GET", "GET", "POST"), fixture.requests.map { it.method })
        assertTrue(problem.suppressed.filterIsInstance<PlaybackDiagnosticException>()
            .any { it.detail == "stage=mobile-model route=primary" })
    }

    @Test fun autoUsesTheCurrentLfModelWhenEveryTabIsEmpty() {
        val fixture = Fixture().apply { prime(); requests.clear(); deadlines.clear() }
        fixture.body = { request ->
            if (request.method == "POST" && request.url.host == PlayRetryPlan.host(2)) model("124") else ""
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7)

        val rendition = RequestScope.withDeadline(deadline) {
            fixture.repository().streamLadderWithCompatibility("124").renditions.single()
        }

        assertEquals("https://example.org/video.mp4", rendition.url)
        assertEquals(listOf("POST", "GET", "GET", "GET", "POST"), fixture.requests.map { it.method })
        assertEquals(PlayRetryPlan.hosts + PlayRetryPlan.host(2), fixture.requests.drop(1).map { it.url.host })
        assertEquals(listOf("101"), fixture.requests.map { it.url.queryParameter("device_id") }.distinct())
        assertEquals(1, fixture.registrations)
        assertEquals(listOf(deadline), fixture.deadlines.distinct())
    }

    @Test fun currentLfModelFailuresDoNotRotateTheIdentity() {
        for (scenario in listOf("timeout", "denial", "backoff", "malformed")) {
            val fixture = Fixture().apply { prime(); requests.clear() }
            fixture.body = { request ->
                if (request.method == "POST" && request.url.host == PlayRetryPlan.host(2)) {
                    when (scenario) {
                        "timeout" -> throw SocketTimeoutException("fixture")
                        "denial" -> """{"code":110001}"""
                        "malformed" -> "not-json"
                        else -> ""
                    }
                } else ""
            }
            fixture.retryAfter = { request ->
                "30".takeIf { scenario == "backoff" && request.method == "POST" && request.url.host == PlayRetryPlan.host(2) }
            }

            val failure = assertThrows(IOException::class.java) {
                fixture.repository().streamLadderWithCompatibility("124")
            }

            assertFalse(scenario, failure is EmptyPlaybackResponseException)
            assertEquals(scenario, 1, fixture.registrations)
            assertEquals(listOf("POST", "GET", "GET", "GET", "POST"), fixture.requests.map { it.method })
            assertTrue(failure.suppressed.filterIsInstance<PlaybackDiagnosticException>()
                .any { it.detail.contains("alternate-model=lf") })
        }
    }

    @Test fun lfTabRejectionAndCancellationStopBeforeTheFinalPost() {
        for (scenario in listOf("http403", "backoff", "cancelled")) {
            val fixture = Fixture().apply { prime(); requests.clear() }
            val scope = RequestScope()
            fixture.body = { request ->
                if (request.url.host == PlayRetryPlan.host(2)) {
                    if (scenario == "http403") throw ContentHttpException(403)
                    if (scenario == "cancelled") scope.cancel()
                }
                ""
            }
            fixture.retryAfter = { request -> "30".takeIf { scenario == "backoff" && request.url.host == PlayRetryPlan.host(2) } }

            assertThrows(IOException::class.java) {
                scope.run { fixture.repository().streamLadderWithCompatibility("124") }
            }

            assertEquals(scenario, 1, fixture.registrations)
            assertEquals(listOf("POST", "GET", "GET", "GET"), fixture.requests.map { it.method })
        }
    }

    @Test fun backoffFromTheSecondTabStopsBeforeLfAndDoesNotReplaceTheIdentity() {
        val fixture = Fixture().apply { prime(); requests.clear() }
        fixture.body = { "" }
        fixture.retryAfter = { request -> "30".takeIf { request.url.host == PlayRetryPlan.host(1) } }

        assertThrows(PlaybackServiceBackoffException::class.java) {
            fixture.repository().streamLadderWithCompatibility("124")
        }

        assertEquals(1, fixture.registrations)
        assertEquals(PlayRetryPlan.hosts.take(2), fixture.requests.drop(1).map { it.url.host })
    }

    @Test fun previouslyWorkingSessionRecoversAfterBothModelsBecomeEmpty() {
        var now = 1_800_000_000_000L
        var registrations = 0
        var expired = false
        val requests = mutableListOf<Request>()
        val session = PlaybackDeviceSession {
            registrations++
            DeviceRegister.Registered((100 + registrations).toString(), (200 + registrations).toString())
        }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val body = if (expired && request.url.queryParameter("device_id") == "101") "" else model()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val repository = ContentRepository(http, clock = { now }, playbackSession = session)
        assertEquals(1, repository.streamLadderWithCompatibility("123").renditions.size)

        // Simulate an upstream session that stops serving models after overnight standby.
        // Advancing the local clock alone does not imply that upstream identities have a daily TTL.
        now += 24 * 60 * 60 * 1000L
        assertEquals(1, repository.streamLadderWithCompatibility("123").renditions.size)
        assertEquals(1, registrations)
        expired = true
        val resumed = ContentRepository(http, clock = { now }, playbackSession = session)
        assertEquals(1, resumed.streamLadderWithCompatibility("123").renditions.size)
        assertEquals(2, registrations)
        assertEquals(listOf("POST", "POST", "POST", "GET", "GET", "GET", "POST", "POST"), requests.map { it.method })
        assertEquals(List(7) { "101" } + "102", requests.map { it.url.queryParameter("device_id") })
        assertEquals(1, repository.streamLadderWithCompatibility("123").renditions.size)
        assertEquals(2, registrations)
    }

    @Test fun aSessionThatPreviouslyPlayedThroughTheTabFallbackCanRecover() {
        val fixture = Fixture().apply { body = { if (it.method == "POST") "" else model() }; prime() }
        fixture.body = { if (it.url.queryParameter("device_id") == "101") "" else model() }
        fixture.prime()
        assertEquals(2, fixture.registrations)
        assertEquals(listOf("POST", "GET", "POST", "GET", "GET", "GET", "POST", "POST"), fixture.requests.map { it.method })
    }

    @Test fun freshEmptyIdentityAndBackgroundFailuresNeverTriggerRegistration() {
        val fresh = Fixture().apply { body = { "" } }
        repeat(3) {
            assertThrows(EmptyPlaybackResponseException::class.java) {
                fresh.repository().streamLadderWithCompatibility("123")
            }
        }
        assertEquals(1, fresh.registrations)

        val working = Fixture().apply { prime(); requests.clear(); body = { "" } }
        assertThrows(EmptyPlaybackResponseException::class.java) {
            working.repository().streamLadderWithCompatibility("123", speculative = true)
        }
        assertEquals(1, working.registrations)
        assertEquals(listOf("POST"), working.requests.map { it.method })
    }

    @Test fun denialBackoffAndPartialFailuresDoNotRotateAWorkingIdentity() {
        for (scenario in listOf("denial", "http403", "http429", "backoff", "malformed", "timeout")) {
            val fixture = Fixture().apply { prime() }
            fixture.body = { request ->
                when (scenario) {
                    "denial" -> """{"code":110001}"""
                    "malformed" -> if (request.method == "POST") "" else "not-json"
                    "timeout" -> throw SocketTimeoutException("fixture")
                    else -> ""
                }
            }
            fixture.status = when (scenario) { "http403" -> 403; "http429" -> 429; else -> 200 }
            if (scenario == "backoff") fixture.retryAfter = { "30" }
            assertThrows(IOException::class.java) { fixture.repository().streamLadderWithCompatibility("123") }
            assertEquals(scenario, 1, fixture.registrations)
        }
    }

    @Test fun replacementIsAttemptedOnceWithinTheOriginalDeadlineAndRetainsDiagnostics() {
        val fixture = Fixture().apply { prime(); requests.clear(); deadlines.clear(); body = { "" } }
        val error = assertThrows(EmptyPlaybackResponseException::class.java) {
            fixture.repository().streamLadderWithCompatibility("123")
        }
        assertEquals(2, fixture.registrations)
        assertEquals(listOf("POST", "GET", "GET", "GET", "POST", "POST", "GET", "GET", "GET", "POST"), fixture.requests.map { it.method })
        assertEquals(1, fixture.deadlines.distinct().size)
        assertTrue(error.suppressed.filterIsInstance<EmptyPlaybackResponseException>().any { it.allPlaybackModelsEmpty })
        // An unproven replacement must not start a registration loop on subsequent retries.
        repeat(3) {
            assertThrows(EmptyPlaybackResponseException::class.java) {
                fixture.repository().streamLadderWithCompatibility("123")
            }
        }
        assertEquals(2, fixture.registrations)
    }

    @Test fun failedRegistrationKeepsTheOriginalIdentityAndSharesCooldownAcrossRepositories() {
        val fixture = Fixture().apply { prime(); body = { "" } }
        val original = fixture.session.existing()
        fixture.onRegistration = { throw IOException("fixture registration unavailable") }
        repeat(3) {
            assertThrows(EmptyPlaybackResponseException::class.java) {
                fixture.repository().streamLadderWithCompatibility("123")
            }
        }
        assertEquals(2, fixture.registrations)
        assertSame(original, fixture.session.existing())
    }

    @Test fun cancellationDuringReplacementDoesNotCacheOrRequestTheReplacement() {
        val fixture = Fixture().apply { prime(); requests.clear(); body = { "" } }
        val original = fixture.session.existing()
        val scope = RequestScope()
        fixture.onRegistration = scope::cancel
        assertThrows(IOException::class.java) {
            scope.run { fixture.repository().streamLadderWithCompatibility("123") }
        }
        assertSame(original, fixture.session.existing())
        assertEquals(listOf("POST", "GET", "GET", "GET", "POST"), fixture.requests.map { it.method })
        assertEquals(2, fixture.registrations)
    }

    @Test fun recoveryCooldownAlsoAppliesAfterAReplacementHasPlayed() {
        var registrations = 0
        val session = PlaybackDeviceSession {
            registrations++
            DeviceRegister.Registered((100 + registrations).toString(), (200 + registrations).toString())
        }
        val http = OkHttpClient()
        val original = session.profile(http).also { it.recordPlayableModel() }
        val start = TimeUnit.DAYS.toNanos(1)
        val replacement = session.recoverEmptyModels(http, original, start)!!
        replacement.recordPlayableModel()
        assertNull(session.recoverEmptyModels(http, replacement, start + TimeUnit.SECONDS.toNanos(30) - 1))
        assertEquals(2, registrations)
        assertNotNull(session.recoverEmptyModels(http, replacement, start + TimeUnit.SECONDS.toNanos(30)))
        assertEquals(3, registrations)
    }
}
