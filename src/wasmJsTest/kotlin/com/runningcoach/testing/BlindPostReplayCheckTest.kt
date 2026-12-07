package com.runningcoach.testing

import com.runningcoach.testing.upstream.UpstreamExchange
import com.runningcoach.testing.upstream.UpstreamRequest
import kotlin.test.Test
import kotlin.test.assertFailsWith

class BlindPostReplayCheckTest {
    private val events = "/api/v1/athlete/i1/events"

    private fun post(
        sequence: Int,
        status: Int? = 200,
        body: String = """{"id":1}""",
        failure: String? = null,
    ) = UpstreamExchange(sequence, UpstreamRequest("POST", events, body = "{}"), status, body, failure, completed = true)

    private fun get(
        sequence: Int,
        status: Int = 200,
        path: String = events,
    ) = UpstreamExchange(sequence, UpstreamRequest("GET", path), status, "[]", completed = true)

    private fun replay(vararg first: UpstreamExchange): List<UpstreamExchange> = first.toList() + post(first.size)

    @Test
    fun aReplayAfterAnyUnclearPostFails() {
        val unclear =
            listOf(
                post(0, status = 503),
                post(0, status = null, failure = "synthetic disconnect"),
                post(0, status = null, failure = "cancelled"),
                post(0, body = "<unreadable>"),
            )
        unclear.forEach { first -> assertFailsWith<AssertionError>("after $first") { assertNoBlindPostReplay(replay(first)) } }
        assertFailsWith<AssertionError> { assertNoBlindPostReplay(replay(post(0)), unclear = setOf(0)) }
    }

    @Test
    fun onlyASuccessfulGetOfTheSameCollectionClearsIt() {
        assertNoBlindPostReplay(replay(post(0, status = 503), get(1)))
        assertFailsWith<AssertionError> { assertNoBlindPostReplay(replay(post(0, status = 503), get(1, status = 503))) }
        assertFailsWith<AssertionError> { assertNoBlindPostReplay(replay(post(0, status = 503), get(1, path = "/api/v1/athlete/i1"))) }
    }

    @Test
    fun clearPostsNeedNoCheck() {
        assertNoBlindPostReplay(listOf(post(0), post(1), post(2)))
    }
}
