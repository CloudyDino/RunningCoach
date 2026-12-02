package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    fun `AC 72 a rejected athlete id lists every failing id with its status and persists nothing`() =
        runTest {
            athleteOk("i900001")
            server.onJson(HttpMethod.Get, "/athlete/i900003", HttpStatusCode.Forbidden, "{}")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")
            // i900002 has no route, so the fake server answers 404.
            holder.onCoachedIds("i900002, i900003")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("i900002 (HTTP 404)" in error, error)
            assertTrue("i900003 (HTTP 403)" in error, error)
            assertNull(holder.state.value.session)
            assertTrue(secrets.entries.isEmpty())
            assertFalse(prefsFile.exists())
        }

    @Test
    fun `AC 73 when every id returns 200 the own and coached ids are persisted`() =
        runTest {
            athleteOk("i900001", "i900002", "i900003")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId(" i900001 ")
            holder.onCoachedIds("i900002 i900003, i900002 i900001")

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
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")
            holder.onCoachedIds("i900002")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("i900001 (HTTP $status)" in error, error)
            assertFalse("i900002" in error, error)
            assertNull(holder.state.value.session)
            assertTrue(secrets.entries.isEmpty())
            assertFalse(prefsFile.exists())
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
    @ValueSource(strings = [" . ", "..", "i900002, .."])
    fun `AC 74 a dot coached id is a field error and sends no request`(coachedIds: String) =
        runTest {
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")
            holder.onCoachedIds(coachedIds)

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("Coached athlete ids" in error, error)
            assertTrue(server.requests.isEmpty())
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
    fun `AC 72 a rejected id is still listed when a later id fails with another status`() =
        runTest {
            athleteOk("i900001")
            server.onJson(HttpMethod.Get, "/athlete/i900003", HttpStatusCode.Forbidden, "{}")
            server.onJson(HttpMethod.Get, "/athlete/i900004", HttpStatusCode.InternalServerError, "{}")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")
            holder.onCoachedIds("i900003, i900004")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue("i900003 (HTTP 403)" in error, error)
            assertTrue("i900004" in error, error)
            assertNull(holder.state.value.session)
            assertTrue(secrets.entries.isEmpty())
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
}
