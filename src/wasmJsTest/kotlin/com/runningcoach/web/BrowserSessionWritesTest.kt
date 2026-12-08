package com.runningcoach.web

import com.runningcoach.data.BrowserCredentialStore
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.serveFetchWithClientEngine
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.ui.WRITE_RUNNING_LOGOUT_MESSAGE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The browser session's write gate is the one its writes run under, so a key replace or log out waits for them. */
class BrowserSessionWritesTest {
    @Test
    fun aRunningBrowserWriteRefusesReplaceKeyAndLogOutWithoutCancellingIt() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val holder =
                    browserSignInHolder(
                        BrowserConnectPlatform(
                            engine,
                            BrowserCredentialStore(FakeStorage(), FakeStorage()),
                            {},
                            { client, owner, ids, _ -> BrowserReadSession(client, owner, ids) },
                            clearHistory = {},
                            display = BrowserDisplay(FakeStorage()),
                        ),
                        this,
                        BrowserOAuthRedirect(FakeStorage(), FakeLocation("https://cloudydino.github.io/RunningCoach/")),
                    )
                holder.onApiKey(API_KEY)
                holder.onOwnId(COACH)
                holder.save().join()
                val session = assertNotNull(holder.state.value.session)
                // The calendar's writes, as the app wires them, run under the session's gate.
                val calendar =
                    BrowserCalendarSession(session.client, session.reads, BrowserPreferencesStore("unused"), writes = session.writes)
                val release = CompletableDeferred<Unit>()
                val write =
                    async {
                        calendar.writes.runOrBusy(COACH, "busy") {
                            release.await()
                            "written"
                        }
                    }
                session.writes.inFlight.first { COACH in it }

                holder.replaceKey(API_KEY).join()
                assertSame(session, holder.state.value.session)
                assertEquals("A plan write is still running. Replace the key once it finishes.", holder.state.value.keyError)
                holder.logout(clearLocalData = true).join()
                assertSame(session, holder.state.value.session)
                assertEquals(WRITE_RUNNING_LOGOUT_MESSAGE, holder.state.value.error)

                release.complete(Unit)
                assertEquals("written", write.await())
                assertTrue(
                    session.writes.inFlight.value
                        .isEmpty(),
                )
                holder.logout(clearLocalData = false).join()
                assertNull(holder.state.value.session)
            }
        }
}
