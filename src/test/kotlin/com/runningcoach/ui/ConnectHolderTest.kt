package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.respondJson
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.time.Clock
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConnectHolderTest {
    @TempDir
    lateinit var dir: Path

    private val prefsFile by lazy { dir.resolve("app-data/preferences.json") }
    private val server = FakeIntervalsServer()
    private val secrets = InMemorySecretStore()

    private fun holder(scope: CoroutineScope) =
        ConnectHolder(AppServices({ server.engine }, secrets, PreferencesStore(prefsFile), Clock.systemUTC(), {}, {}), scope)

    private fun athleteOk(vararg ids: String) = ids.forEach { server.onJson(HttpMethod.Get, "/athlete/$it", body = """{"id":"$it"}""") }

    /** Every file under the temp dir whose text contains [secret]. */
    private fun filesContaining(secret: String) =
        dir
            .toFile()
            .walkTopDown()
            .filter { it.isFile && secret in it.readText() }
            .toList()

    @Test
    fun `AC 70 saving stores the key in the secret store and the preferences file never contains it`() =
        runTest {
            athleteOk("i900001")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            assertNull(holder.state.value.error)
            assertEquals(TEST_API_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertTrue(prefsFile.exists())
            assertFalse(TEST_API_KEY in prefsFile.readText())
            assertTrue(filesContaining(TEST_API_KEY).isEmpty())
            assertFalse(TEST_API_KEY in holder.state.value.toString())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 71 an icu_api_key in the athlete payload never reaches the preferences file`() =
        runTest {
            val leaked = "synthetic-icu-key-41c9"
            server.onJson(HttpMethod.Get, "/athlete/i900001", body = """{"id":"i900001","icu_api_key":"$leaked"}""")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            assertNull(holder.state.value.error)
            val text = prefsFile.readText()
            assertFalse("icu_api_key" in text, text)
            assertFalse(leaked in text, text)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 72 connect checks only the own id, so a saved coached id intervals icu now refuses never blocks it`() =
        runTest {
            athleteOk("i900001")
            server.onJson(HttpMethod.Get, "/athlete/i900003", HttpStatusCode.Forbidden, "{}")
            // i900002 has no route, so the fake server would answer 404.
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", coachedAthleteIds = listOf("i900002", "i900003")))
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            assertNull(holder.state.value.error)
            assertEquals(listOf("i900001", "i900002", "i900003"), assertNotNull(holder.state.value.session).athleteIds)
            assertEquals(listOf("/athlete/i900001"), server.requests.map { it.path })
            assertEquals(listOf("i900002", "i900003"), PreferencesStore(prefsFile).load().coachedAthleteIds)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 73 when the own id returns 200 it is persisted with the coached ids saved for that owner`() =
        runTest {
            athleteOk("i900001")
            PreferencesStore(prefsFile).save(
                AppPreferences(ownerAthleteId = "i900001", coachedAthleteIds = listOf("i900002", "i900003", "i900002", "i900001")),
            )
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId(" i900001 ")

            holder.save().join()

            assertNull(holder.state.value.error)
            assertEquals(
                AppPreferences(ownerAthleteId = "i900001", coachedAthleteIds = listOf("i900002", "i900003")),
                PreferencesStore(prefsFile).load(),
            )
            holder.state.value.session
                ?.close()
        }

    @ParameterizedTest
    @ValueSource(ints = [401, 403, 404])
    fun `AC 72 a rejected own id is reported with its status and persists nothing`(status: Int) =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/i900001", HttpStatusCode.fromValue(status), "{}")
            athleteOk("i900002")
            val saved = AppPreferences(ownerAthleteId = "i900001", coachedAthleteIds = listOf("i900002"))
            PreferencesStore(prefsFile).save(saved)
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("i900001 (HTTP $status)" in error, error)
            assertFalse("i900002" in error, error)
            assertNull(holder.state.value.session)
            assertTrue(secrets.entries.isEmpty())
            assertEquals(saved, PreferencesStore(prefsFile).load())
        }

    @ParameterizedTest
    @ValueSource(strings = [" . ", "..", "", "   "])
    fun `AC 74 an empty or dot own id is a field error and sends no request`(ownId: String) =
        runTest {
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId(ownId)

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("Own athlete id" in error, error)
            assertTrue(server.requests.isEmpty())
            assertFalse(prefsFile.exists())
        }

    @ParameterizedTest
    @ValueSource(strings = [" . ", "..", "..."])
    fun `AC 74 a dot coached id is a field error and sends no request`(coachedId: String) =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001"))
            secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
            val holder = holder(this)
            holder.restore().join()
            holder.onAddAthleteInput(coachedId)

            holder.addCoached().join()

            val error = assertNotNull(holder.state.value.athleteError)
            assertTrue("Athlete id" in error, error)
            assertTrue(server.requests.isEmpty())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 75 a failed secret-store write is reported and saves nothing`() =
        runTest {
            athleteOk("i900001")
            secrets.failOnWrite = true
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("secret store" in error, error)
            assertNull(holder.state.value.session)
            assertFalse(prefsFile.exists())
            assertTrue(filesContaining(TEST_API_KEY).isEmpty())
        }

    @Test
    fun `AC 75 a failed secret-store read on restore is reported and connects nothing`() =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001"))
            secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
            secrets.failOnRead = true
            val holder = holder(this)

            holder.restore().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("secret store" in error, error)
            assertNull(holder.state.value.session)
            assertTrue(filesContaining(TEST_API_KEY).isEmpty())
            assertTrue(server.requests.isEmpty())
        }

    @Test
    fun `AC 72 an own id that cannot be checked for another reason is reported and persists nothing`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/i900001", HttpStatusCode.InternalServerError, "{}")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("Could not check athlete i900001" in error, error)
            assertNull(holder.state.value.session)
            assertTrue(secrets.entries.isEmpty())
            assertFalse(prefsFile.exists())
        }

    @Test
    fun `a failed preferences write removes the just-stored key and connects nothing`() =
        runTest {
            athleteOk("i900001")
            // A regular file where the preferences directory belongs makes every preferences write fail.
            dir.resolve("app-data").createFile()
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("preferences file" in error, error)
            assertTrue(secrets.entries.isEmpty())
            assertNull(holder.state.value.session)
        }

    @Test
    fun `a failed preferences write puts back the previously saved key`() =
        runTest {
            athleteOk("i900001")
            val previousKey = "synthetic-previous-key-7d21"
            secrets.entries[API_KEY_ACCOUNT] = previousKey
            prefsFile.parent.createDirectories()
            prefsFile.writeText("not json")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("preferences file" in error, error)
            assertEquals(previousKey, secrets.entries[API_KEY_ACCOUNT])
            assertNull(holder.state.value.session)
        }

    /** A holder restored onto a stored connection of [OWNER] with [TEST_API_KEY], logging into [logs]. */
    private suspend fun connected(
        scope: CoroutineScope,
        logs: MutableList<String> = mutableListOf(),
    ): ConnectHolder {
        PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = OWNER))
        secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
        val services = AppServices({ server.engine }, secrets, PreferencesStore(prefsFile), Clock.systemUTC(), {}, { logs += it })
        return ConnectHolder(services, scope).also { it.restore().join() }
    }

    private fun basicAuth(key: String) = "Basic " + Base64.getEncoder().encodeToString("API_KEY:$key".toByteArray())

    @Test
    fun `AC 121 a new key is stored only after GET athlete succeeds with it, and the session reconnects with it`() =
        runTest {
            val logs = mutableListOf<String>()
            val holder = connected(this, logs)
            val before = assertNotNull(holder.state.value.session)
            var storedDuringCheck: String? = null
            server.on(HttpMethod.Get, "/athlete/$OWNER") {
                storedDuringCheck = secrets.entries[API_KEY_ACCOUNT]
                respondJson("""{"id":"$OWNER"}""")
            }

            holder.replaceKey(" $NEW_KEY ").join()

            val state = holder.state.value
            assertNull(state.keyError)
            assertEquals(TEST_API_KEY, storedDuringCheck)
            assertEquals(NEW_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertEquals(basicAuth(NEW_KEY), server.requests.single().headers[HttpHeaders.Authorization])
            val after = assertNotNull(state.session)
            assertTrue(after !== before)
            assertEquals(OWNER, after.ownerId)
            // The key is never logged, kept in the state or written to a file.
            assertTrue(logs.none { NEW_KEY in it }, "$logs")
            assertFalse(NEW_KEY in state.toString())
            assertTrue(filesContaining(NEW_KEY).isEmpty())
            assertEquals("memory", holder.keyLocation)
            after.close()
        }

    @Test
    fun `AC 121 a key intervals icu refuses is reported and the old key and session stay`() =
        runTest {
            val holder = connected(this)
            val before = assertNotNull(holder.state.value.session)
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", HttpStatusCode.Unauthorized, "{}")

            holder.replaceKey(NEW_KEY).join()

            val state = holder.state.value
            val error = assertNotNull(state.keyError)
            assertTrue("HTTP 401" in error && "current key is kept" in error, error)
            assertFalse(NEW_KEY in error)
            assertEquals(TEST_API_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertSame(before, state.session)
            before.close()
        }

    @Test
    fun `AC 123 typing an athlete id looks it up once, 400 ms after the last keystroke, and finds its name`() =
        runTest {
            val holder = connected(this)
            server.onJson(HttpMethod.Get, "/athlete/i123", body = """{"id":"i123","name":"Taylor Brooks"}""")

            fun lookups() = server.requests.map { it.path }.filter { it.startsWith("/athlete/i1") }

            for (text in listOf("i", "i1", "i12", "i123")) {
                holder.onAddAthleteInput(text)
                testScheduler.advanceTimeBy(KEYSTROKE_GAP_MS)
            }
            testScheduler.advanceTimeBy(ConnectHolder.ATHLETE_LOOKUP_DELAY_MS - KEYSTROKE_GAP_MS - 1)
            testScheduler.runCurrent()

            // The first keystroke's lookup would have been due by now; each keystroke cancelled the one before.
            assertEquals(emptyList(), lookups())
            assertNull(holder.state.value.lookupName)
            testScheduler.advanceTimeBy(2)
            testScheduler.runCurrent()
            assertEquals("Taylor Brooks", holder.state.first { it.lookupName != null }.lookupName)
            assertEquals(listOf("/athlete/i123"), lookups())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 123 text that is no athlete id is never looked up, and a refused id finds no one`() =
        runTest {
            val holder = connected(this)
            server.onJson(HttpMethod.Get, "/athlete/i404", HttpStatusCode.Forbidden, "{}")

            holder.onAddAthleteInput("abc")
            testScheduler.advanceTimeBy(10 * ConnectHolder.ATHLETE_LOOKUP_DELAY_MS)
            testScheduler.runCurrent()

            assertTrue(server.requests.isEmpty())
            assertNull(holder.state.value.lookupName)
            holder.onAddAthleteInput("i404")
            testScheduler.advanceTimeBy(ConnectHolder.ATHLETE_LOOKUP_DELAY_MS + 1)
            testScheduler.runCurrent()
            val error = assertNotNull(holder.state.first { it.lookupError != null }.lookupError)
            assertTrue("HTTP 403" in error, error)
            assertNull(holder.state.value.lookupName)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 123 a lookup answered after the input changed is dropped`() =
        runTest {
            val holder = connected(this)
            val answered = CompletableDeferred<Unit>()
            server.on(HttpMethod.Get, "/athlete/i123") {
                answered.await()
                respondJson("""{"id":"i123","name":"Taylor Brooks"}""")
            }

            holder.onAddAthleteInput("i123")
            testScheduler.advanceTimeBy(ConnectHolder.ATHLETE_LOOKUP_DELAY_MS + 1)
            testScheduler.runCurrent()
            while (server.inFlight == 0) yield()
            // Same text, so the lookup is still the input's; then the input changes while it is answered.
            holder.state.value.let { assertEquals("i123", it.addAthleteInput) }
            holder.onAddAthleteInput("i12")
            answered.complete(Unit)
            testScheduler.advanceTimeBy(1)
            testScheduler.runCurrent()

            assertNull(holder.state.value.lookupName)
            holder.state.value.session
                ?.close()
        }

    private companion object {
        const val OWNER = "i900001"
        const val NEW_KEY = "synthetic-new-key-5b2e"
        const val KEYSTROKE_GAP_MS = 100L
    }
}
