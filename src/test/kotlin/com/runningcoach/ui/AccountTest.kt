package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DisplayPrefs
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
import java.nio.file.Path
import java.time.Clock
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Startup state, athlete names, adding and removing coached athletes, and logging out. */
class AccountTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val secrets = InMemorySecretStore()
    private val prefs by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    private fun holder(scope: CoroutineScope) =
        ConnectHolder(AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {}), scope)

    private fun named(
        id: String,
        name: String,
    ) = server.onJson(HttpMethod.Get, "/athlete/$id", body = """{"id":"$id","name":"$name"}""")

    /** A holder restored onto a stored connection of [OWNER] coaching [coached]. */
    private suspend fun connected(
        scope: CoroutineScope,
        vararg coached: String,
        names: Map<String, String> = emptyMap(),
    ): ConnectHolder {
        prefs.save(AppPreferences(ownerAthleteId = OWNER, coachedAthleteIds = coached.toList(), athleteNames = names))
        secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
        return holder(scope).also { it.restore().join() }
    }

    @Test
    fun `the holder starts in the starting state so the connect form never flashes before restore decides`() =
        runTest {
            val holder = holder(this)
            assertTrue(holder.state.value.starting)

            holder.restore().join()

            assertFalse(holder.state.value.starting)
            assertNull(holder.state.value.session)
        }

    @Test
    fun `restoring a stored connection opens the session with the cached names and sends no request`() =
        runTest {
            val holder = connected(this, COACHED, names = mapOf(OWNER to "Owner Example", COACHED to "Coached Example"))

            val state = holder.state.value
            assertFalse(state.starting)
            assertEquals(listOf(OWNER, COACHED), assertNotNull(state.session).athleteIds)
            assertEquals("Coached Example", state.nameOf(COACHED))
            assertTrue(server.requests.isEmpty())
            state.session?.close()
        }

    @Test
    fun `an athlete without a known name is shown by id`() {
        assertEquals("i900077", ConnectState().nameOf("i900077"))
    }

    @Test
    fun `refreshing names reads every athlete and caches the names in the preferences`() =
        runTest {
            named(OWNER, "Owner Example")
            named(COACHED, "Coached Example")
            val holder = connected(this, COACHED)

            holder.refreshNames().join()

            assertEquals(mapOf(OWNER to "Owner Example", COACHED to "Coached Example"), holder.state.value.athleteNames)
            assertEquals(mapOf(OWNER to "Owner Example", COACHED to "Coached Example"), prefs.load().athleteNames)
            assertTrue(server.writes().isEmpty())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `connecting caches the names the athlete checks return`() =
        runTest {
            named(OWNER, "Owner Example")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId(OWNER)

            holder.save().join()

            assertEquals("Owner Example", holder.state.value.nameOf(OWNER))
            assertEquals(mapOf(OWNER to "Owner Example"), prefs.load().athleteNames)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `adding a coached athlete checks the id, then persists it with its name and lists it in the session`() =
        runTest {
            named(COACHED, "Coached Example")
            val holder = connected(this)

            holder.addCoached(" $COACHED ").join()

            val state = holder.state.value
            assertNull(state.athleteError)
            assertEquals(listOf(OWNER, COACHED), assertNotNull(state.session).athleteIds)
            assertEquals("Coached Example", state.nameOf(COACHED))
            assertEquals(listOf(COACHED), prefs.load().coachedAthleteIds)
            assertEquals("Coached Example", prefs.load().athleteNames[COACHED])
            assertEquals(listOf("/athlete/$COACHED"), server.requests.map { it.path })
            state.session?.close()
        }

    @Test
    fun `a refused coached athlete is reported with its status and nothing changes`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$COACHED", HttpStatusCode.Forbidden, "{}")
            val holder = connected(this)

            holder.addCoached(COACHED).join()

            val state = holder.state.value
            assertTrue("HTTP 403" in assertNotNull(state.athleteError))
            assertEquals(listOf(OWNER), assertNotNull(state.session).athleteIds)
            assertTrue(prefs.load().coachedAthleteIds.isEmpty())
            state.session?.close()
        }

    @Test
    fun `an invalid or already listed athlete id is a field error and sends no request`() =
        runTest {
            val holder = connected(this, COACHED)

            holder.addCoached("..").join()
            assertNotNull(holder.state.value.athleteError)
            holder.addCoached(COACHED).join()
            assertTrue("already listed" in assertNotNull(holder.state.value.athleteError))

            assertTrue(server.requests.isEmpty())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `removing the selected coached athlete drops it everywhere, selects the owner and keeps its settings`() =
        runTest {
            val holder = connected(this, COACHED, OTHER)
            prefs.update { it.copy(athletes = mapOf(COACHED to AthleteSettings(volumeCeilingMeters = 50000.0))) }
            val session = assertNotNull(holder.state.value.session)
            session.select(COACHED)

            holder.removeCoached(COACHED).join()

            assertEquals(listOf(OWNER, OTHER), session.athleteIds)
            assertEquals(OWNER, session.selectedAthleteId.value)
            assertEquals(listOf(OTHER), prefs.load().coachedAthleteIds)
            assertEquals(50000.0, prefs.load().athletes[COACHED]?.volumeCeilingMeters)
            assertTrue(server.requests.isEmpty())
            session.close()
        }

    @Test
    fun `the owner cannot be removed`() =
        runTest {
            val holder = connected(this, COACHED)

            holder.removeCoached(OWNER).join()

            assertEquals(
                listOf(OWNER, COACHED),
                holder.state.value.session
                    ?.athleteIds,
            )
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `logging out and keeping local data deletes the key and keeps the athletes for the next connect`() =
        runTest {
            val holder = connected(this, COACHED, names = mapOf(OWNER to "Owner Example"))

            holder.logout(clearLocalData = false).join()

            val state = holder.state.value
            assertNull(state.session)
            assertFalse(state.starting)
            assertFalse(API_KEY_ACCOUNT in secrets.entries)
            assertEquals(OWNER, state.ownIdInput)
            assertEquals(OWNER, prefs.load().ownerAthleteId)
            assertEquals(listOf(COACHED), prefs.load().coachedAthleteIds)
            assertTrue(server.requests.isEmpty())
        }

    @Test
    fun `logging out and removing local data resets the preferences but keeps display settings`() =
        runTest {
            val holder = connected(this, COACHED, names = mapOf(OWNER to "Owner Example"))
            prefs.update { it.copy(display = DisplayPrefs(units = "KILOMETRES", theme = "DARK")) }

            holder.logout(clearLocalData = true).join()

            assertNull(holder.state.value.session)
            assertEquals("", holder.state.value.ownIdInput)
            assertFalse(API_KEY_ACCOUNT in secrets.entries)
            assertEquals(AppPreferences(display = DisplayPrefs(units = "KILOMETRES", theme = "DARK")), prefs.load())
        }

    @Test
    fun `a failed key deletion keeps the session and reports the error`() =
        runTest {
            val failing =
                object : com.runningcoach.data.SecretStore by secrets {
                    override fun delete(account: String) =
                        throw com.runningcoach.data.SecretStoreException("simulated delete failure", null)
                }
            prefs.save(AppPreferences(ownerAthleteId = OWNER))
            secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
            val holder = ConnectHolder(AppServices({ server.engine }, failing, prefs, Clock.systemUTC(), {}, {}), this)
            holder.restore().join()

            holder.logout(clearLocalData = true).join()

            assertNotNull(holder.state.value.session)
            assertTrue("secret store" in assertNotNull(holder.state.value.error))
            assertEquals(OWNER, prefs.load().ownerAthleteId)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `display choices are saved in the preferences and read back`() =
        runTest {
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display = DisplayHolder(services, this)

            display.setUnits(Units.KILOMETRES).join()
            display.setTheme(com.runningcoach.ui.theme.ThemeMode.DARK).join()
            val reloaded = DisplayHolder(services, this).also { it.load().join() }

            assertEquals(DisplayState(Units.KILOMETRES, com.runningcoach.ui.theme.ThemeMode.DARK), reloaded.state.value)
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val OTHER = "i900003"
    }
}
