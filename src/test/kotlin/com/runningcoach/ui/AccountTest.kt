package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Startup state, athlete names, adding and removing coached athletes, and logging out. */
class AccountTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val secrets = InMemorySecretStore()
    private val prefs by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    private fun holder(
        scope: CoroutineScope,
        secretStore: com.runningcoach.data.SecretStore = secrets,
    ) = ConnectHolder(AppServices({ server.engine }, secretStore, prefs, Clock.systemUTC(), {}, {}), scope)

    /** Makes every later preferences read and write fail: a non-empty directory stands where the file belongs. */
    private fun breakPreferences() {
        val file = dir.resolve("preferences.json")
        Files.deleteIfExists(file)
        Files.createDirectories(file)
        Files.writeString(file.resolve("blocker"), "x")
    }

    private fun ConnectHolder.add(id: String) = also { onAddAthleteInput(id) }.addCoached()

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

            holder.add(" $COACHED ").join()

            val state = holder.state.value
            assertNull(state.athleteError)
            assertEquals(listOf(OWNER, COACHED), assertNotNull(state.session).athleteIds)
            assertEquals("Coached Example", state.nameOf(COACHED))
            assertEquals(listOf(COACHED), prefs.load().coachedAthleteIds)
            assertEquals("Coached Example", prefs.load().athleteNames[COACHED])
            assertEquals(listOf("/athlete/$COACHED"), server.requests.map { it.path })
            assertEquals("", state.addAthleteInput)
            state.session?.close()
        }

    @Test
    fun `a refused coached athlete is reported with its status and nothing changes`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$COACHED", HttpStatusCode.Forbidden, "{}")
            val holder = connected(this)

            holder.add(COACHED).join()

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

            holder.add("..").join()
            assertNotNull(holder.state.value.athleteError)
            holder.add(COACHED).join()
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
            // A shown field error stays as it is: the guard returns before any edit starts or the file is written.
            holder.add("..").join()
            val shown = assertNotNull(holder.state.value.athleteError)
            breakPreferences()

            holder.removeCoached(OWNER).join()

            assertEquals(shown, holder.state.value.athleteError)
            assertFalse(holder.state.value.athleteBusy)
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
    fun `logging out and removing local data resets everything, display settings included`() =
        runTest {
            val holder = connected(this, COACHED, names = mapOf(OWNER to "Owner Example"))
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display =
                DisplayHolder(PreferencesDisplayStore(services), backgroundScope, services.logger, holder.localDataCleared)
            display.setUnits(Units.KILOMETRES).join()
            display.setTheme(com.runningcoach.ui.theme.ThemeMode.DARK).join()
            assertEquals(DisplayPrefs(units = "KILOMETRES", theme = "DARK"), prefs.load().display)

            holder.logout(clearLocalData = true).join()
            testScheduler.runCurrent()

            assertNull(holder.state.value.session)
            assertEquals("", holder.state.value.ownIdInput)
            assertFalse(API_KEY_ACCOUNT in secrets.entries)
            assertEquals(AppPreferences(), prefs.load())
            assertEquals(DisplayState(), display.state.value)
        }

    @Test
    fun `logging out and keeping local data keeps the display settings`() =
        runTest {
            val holder = connected(this, COACHED, names = mapOf(OWNER to "Owner Example"))
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display =
                DisplayHolder(PreferencesDisplayStore(services), backgroundScope, services.logger, holder.localDataCleared)
            display.setTheme(com.runningcoach.ui.theme.ThemeMode.DARK).join()

            holder.logout(clearLocalData = false).join()
            testScheduler.runCurrent()

            assertEquals(com.runningcoach.ui.theme.ThemeMode.DARK, display.state.value.theme)
            assertEquals("DARK", prefs.load().display.theme)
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
    fun `P3-2 the owner's units read clears a failure to read them`() =
        runTest {
            val display =
                DisplayHolder(
                    PreferencesDisplayStore(AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})),
                    backgroundScope,
                )

            display.ownerUnitsUnread()
            assertNotNull(display.errors.value.units)
            display.followOwnerUnits("meters")

            assertNull(display.errors.value.units)
            assertEquals(Units.KILOMETRES, display.state.value.units)
        }

    @Test
    fun `P3-2 a new session whose owner's units can't be read shows the default, not the last account's`() =
        runTest {
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display = DisplayHolder(PreferencesDisplayStore(services), backgroundScope)
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER","measurement_preference":"meters"}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", HttpStatusCode.Forbidden, "{}")
            followOwnerUnits(session(services), display) {}
            assertEquals(Units.KILOMETRES, display.state.value.units)

            followOwnerUnits(session(services), display) {}

            assertEquals(Units.MILES, display.state.value.units)
            assertNotNull(display.errors.value.units)
            assertFalse(display.state.value.formAsPercent)
            assertNotNull(display.errors.value.form)
        }

    @Test
    fun `P3-2 an owner's units read once more clears the last failure to, and a new session forgets another's`() =
        runTest {
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display = DisplayHolder(PreferencesDisplayStore(services), backgroundScope)
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", HttpStatusCode.Forbidden, "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER","measurement_preference":"meters"}""")

            followOwnerUnits(session(services), display) {}
            assertNotNull(display.errors.value.units)

            followOwnerUnits(session(services), display) {}
            assertNull(display.errors.value.units)
            assertEquals(Units.KILOMETRES, display.state.value.units)
        }

    @Test
    fun `P3-2 an owner's units read cut off by a log out says nothing, and the last session's failure is gone`() =
        runTest {
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display = DisplayHolder(PreferencesDisplayStore(services), backgroundScope)
            val answered = CompletableDeferred<Unit>()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", HttpStatusCode.Forbidden, "{}")
            server.on(HttpMethod.Get, "/athlete/$OWNER") {
                answered.await()
                respondJson("{}", HttpStatusCode.Forbidden)
            }
            followOwnerUnits(session(services), display) {}
            assertNotNull(display.errors.value.units)

            val loggedOut = session(services)
            val read = launch { followOwnerUnits(loggedOut, display) {} }
            while (server.inFlight == 0) withContext(Dispatchers.Default) { Thread.sleep(5) }
            loggedOut.close()
            answered.complete(Unit)
            read.join()

            assertNull(display.errors.value.units)
        }

    private fun session(services: AppServices) = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)

    @Test
    fun `display choices are saved in the preferences and read back`() =
        runTest {
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display = DisplayHolder(PreferencesDisplayStore(services), this)

            display.setUnits(Units.KILOMETRES).join()
            display.setTheme(com.runningcoach.ui.theme.ThemeMode.DARK).join()
            display.setFormDisplay(FormDisplay.PERCENT_OF_FITNESS).join()
            val reloaded = DisplayHolder(PreferencesDisplayStore(services), this)

            assertEquals(
                DisplayState(
                    Units.KILOMETRES,
                    com.runningcoach.ui.theme.ThemeMode.DARK,
                    FormDisplay.PERCENT_OF_FITNESS,
                ),
                reloaded.state.value,
            )
            assertEquals("PERCENT_OF_FITNESS", prefs.load().display.formDisplay)
        }

    @Test
    fun `following intervals form reads the owner's actual profile preference until this device overrides it`() =
        runTest {
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display = DisplayHolder(PreferencesDisplayStore(services), this)
            repeat(2) {
                server.onJson(
                    HttpMethod.Get,
                    "/athlete/$OWNER",
                    body = """{"id":"$OWNER","measurement_preference":"meters","icu_form_as_percent":true}""",
                )
            }
            val owner = session(services)
            display.setUnits(Units.KILOMETRES).join()
            display.setFormDisplay(FormDisplay.ABSOLUTE).join()

            followOwnerUnits(owner, display) {}

            assertEquals(FormDisplay.ABSOLUTE, display.state.value.formDisplay)
            assertTrue(display.state.value.ownerFormAsPercent)
            assertFalse(display.state.value.formAsPercent)

            display.sessionStarted()
            assertFalse(display.state.value.ownerFormAsPercent)
            followOwnerUnits(owner, display) {}
            assertTrue(display.state.value.ownerFormAsPercent)
            display.setFormDisplay(FormDisplay.FOLLOW_INTERVALS).join()
            assertTrue(display.state.value.formAsPercent)
        }

    @Test
    fun `a failed owner Form read is shown if Follow is selected after the failure`() =
        runTest {
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {})
            val display = DisplayHolder(PreferencesDisplayStore(services), this)
            display.setUnits(Units.KILOMETRES).join()
            display.setFormDisplay(FormDisplay.ABSOLUTE).join()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", HttpStatusCode.Forbidden, "{}")

            followOwnerUnits(session(services), display) {}

            assertFalse(display.state.value.formAsPercent)
            assertNull(display.errors.value.form)
            display.setFormDisplay(FormDisplay.FOLLOW_INTERVALS).join()
            assertFalse(display.state.value.formAsPercent)
            assertNotNull(display.errors.value.form)
        }

    @Test
    fun `display saves serialize and persist the latest fields`() =
        runTest {
            val enteredFirstSave = CompletableDeferred<Unit>()
            val releaseFirstSave = CompletableDeferred<Unit>()
            val saves = mutableListOf<SavedDisplay>()
            val store =
                object : DisplayStore {
                    override val place = "in this test"

                    override fun load() = SavedDisplay()

                    override suspend fun save(
                        units: Units?,
                        theme: com.runningcoach.ui.theme.ThemeMode,
                        formDisplay: FormDisplay,
                    ) {
                        saves += SavedDisplay(units, theme, formDisplay)
                        if (saves.size == 1) {
                            enteredFirstSave.complete(Unit)
                            releaseFirstSave.await()
                        }
                    }
                }
            val display = DisplayHolder(store, this)

            val formSave = display.setFormDisplay(FormDisplay.PERCENT_OF_FITNESS)
            runCurrent()
            enteredFirstSave.await()
            val themeSave = display.setTheme(com.runningcoach.ui.theme.ThemeMode.DARK)
            runCurrent()

            assertEquals(1, saves.size)
            releaseFirstSave.complete(Unit)
            formSave.join()
            themeSave.join()

            assertEquals(2, saves.size)
            assertEquals(FormDisplay.PERCENT_OF_FITNESS, saves.last().formDisplay)
            assertEquals(com.runningcoach.ui.theme.ThemeMode.DARK, saves.last().theme)
        }

    @Test
    fun `a failed Form display save reports the Form field`() =
        runTest {
            val store =
                object : DisplayStore {
                    override val place = "in this test"

                    override fun load() = SavedDisplay()

                    override suspend fun save(
                        units: Units?,
                        theme: com.runningcoach.ui.theme.ThemeMode,
                        formDisplay: FormDisplay,
                    ) {
                        error("no detail is logged")
                    }
                }
            val display = DisplayHolder(store, this)

            display.setFormDisplay(FormDisplay.ABSOLUTE).join()

            assertNotNull(display.errors.value.form)
            assertNull(display.errors.value.theme)
        }

    @Test
    fun `§0f AC 103 a new display holder has the saved theme before any coroutine runs, and an unreadable file the defaults`() {
        val logged = mutableListOf<String>()
        val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, { logged += it })
        // A scope that never runs anything: whatever the holder holds was read on construction.
        val idle = CoroutineScope(StandardTestDispatcher())
        prefs.save(AppPreferences(display = DisplayPrefs(theme = "DARK")))

        assertEquals(com.runningcoach.ui.theme.ThemeMode.DARK, DisplayHolder(PreferencesDisplayStore(services), idle).state.value.theme)

        Files.writeString(dir.resolve("preferences.json"), "{not json")
        assertEquals(DisplayState(), DisplayHolder(PreferencesDisplayStore(services), idle).state.value)
        assertTrue(logged.single().startsWith("Could not read the preferences file"), "$logged")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `restoring a stored key keeps the starting flag set until the session opens, so the form never flashes`() =
        runTest {
            prefs.save(AppPreferences(ownerAthleteId = OWNER, coachedAthleteIds = listOf(COACHED)))
            secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
            val holder = holder(this)
            val seen = mutableListOf<ConnectState>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { holder.state.toList(seen) }

            holder.restore().join()

            assertTrue(seen.none { !it.starting && it.session == null }, seen.toString())
            assertTrue(seen.takeWhile { it.session == null }.all { it.starting })
            assertFalse(seen.last().starting)
            assertNotNull(seen.last().session).close()
        }

    @ParameterizedTest
    @ValueSource(strings = ["no key", "keychain error", "preferences error"])
    fun `a restore that cannot reconnect clears the starting flag and shows the form`(case: String) =
        runTest {
            val store = InMemorySecretStore()
            when (case) {
                "no key" -> prefs.save(AppPreferences(ownerAthleteId = OWNER))
                "keychain error" -> {
                    prefs.save(AppPreferences(ownerAthleteId = OWNER))
                    store.entries[API_KEY_ACCOUNT] = TEST_API_KEY
                    store.failOnRead = true
                }
                else -> Files.writeString(dir.resolve("preferences.json"), "not json")
            }
            val holder = holder(this, store)

            holder.restore().join()

            val state = holder.state.value
            assertFalse(state.starting)
            assertNull(state.session)
            when (case) {
                "no key" -> assertNull(state.error)
                "keychain error" -> assertTrue("secret store" in assertNotNull(state.error))
                else -> assertTrue("preferences file" in assertNotNull(state.error))
            }
            assertEquals(if (case == "preferences error") "" else OWNER, state.ownIdInput)
            assertTrue(server.requests.isEmpty())
        }

    @Test
    fun `refreshing names merges with the cache and a failed read keeps the cached name`() =
        runTest {
            named(OWNER, "Owner Example")
            named(COACHED, "Coached Example")
            server.onJson(HttpMethod.Get, "/athlete/$OTHER", HttpStatusCode.Forbidden, "{}")
            val holder = connected(this, COACHED, OTHER, names = mapOf(OTHER to "Cached Other"))

            holder.refreshNames().join()

            val expected = mapOf(OWNER to "Owner Example", COACHED to "Coached Example", OTHER to "Cached Other")
            assertEquals(expected, holder.state.value.athleteNames)
            assertEquals(expected, prefs.load().athleteNames)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `a name refresh still running when local data is removed writes nothing back`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.on(HttpMethod.Get, "/athlete/$OWNER") {
                entered.complete(Unit)
                release.await()
                respondJson("""{"id":"$OWNER","name":"Owner Example"}""")
            }
            val holder = connected(this)
            val refresh = holder.refreshNames()
            entered.await()

            val logout = holder.logout(clearLocalData = true)
            release.complete(Unit)
            logout.join()
            refresh.join()

            assertNull(holder.state.value.session)
            assertTrue(
                holder.state.value.athleteNames
                    .isEmpty(),
            )
            assertEquals(AppPreferences(), prefs.load())
        }

    @Test
    fun `reconnecting after logging out and keeping local data keeps the coached athletes`() =
        runTest {
            named(OWNER, "Owner Example")
            val holder = connected(this, COACHED, OTHER)
            holder.logout(clearLocalData = false).join()

            holder.onApiKey(TEST_API_KEY)
            holder.save().join()

            assertNull(holder.state.value.error)
            assertEquals(listOf(OWNER, COACHED, OTHER), assertNotNull(holder.state.value.session).athleteIds)
            assertEquals(listOf(COACHED, OTHER), prefs.load().coachedAthleteIds)
            // The saved coached athletes were checked when they were added; connecting checks only the owner.
            assertEquals(listOf("/athlete/$OWNER"), server.requests.map { it.path })
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `a saved coached athlete intervals icu now refuses does not stop the owner connecting after a restart`() =
        runTest {
            named(OWNER, "Owner Example")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED", HttpStatusCode.Forbidden, "{}")
            prefs.save(AppPreferences(ownerAthleteId = OWNER, coachedAthleteIds = listOf(COACHED)))
            val holder = holder(this)
            holder.restore().join()
            assertNull(holder.state.value.session)

            holder.onApiKey(TEST_API_KEY)
            holder.save().join()

            assertNull(holder.state.value.error)
            assertEquals(listOf(OWNER, COACHED), assertNotNull(holder.state.value.session).athleteIds)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `connecting as another owner does not carry over the previous owner's coached athletes`() =
        runTest {
            named(OTHER, "Other Example")
            prefs.save(AppPreferences(ownerAthleteId = OWNER, coachedAthleteIds = listOf(COACHED)))
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId(OTHER)

            holder.save().join()

            assertEquals(listOf(OTHER), assertNotNull(holder.state.value.session).athleteIds)
            assertEquals(OTHER, prefs.load().ownerAthleteId)
            assertTrue(prefs.load().coachedAthleteIds.isEmpty())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `logging out is refused while a plan write runs and works once it has finished`() =
        runTest {
            val holder = connected(this, COACHED)
            val session = assertNotNull(holder.state.value.session)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val write = launch { session.writes.runOrBusy(COACHED, Unit) { started.complete(Unit).also { release.await() } } }
            started.await()

            holder.logout(clearLocalData = true).join()

            assertSame(session, holder.state.value.session)
            assertFalse(holder.state.value.loggingOut)
            assertTrue("plan write" in assertNotNull(holder.state.value.error))
            assertEquals(TEST_API_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertEquals(listOf(COACHED), prefs.load().coachedAthleteIds)

            release.complete(Unit)
            write.join()
            holder.logout(clearLocalData = true).join()

            assertNull(holder.state.value.session)
            assertFalse(API_KEY_ACCOUNT in secrets.entries)
        }

    @Test
    fun `no write can start once a logout has begun`() =
        runTest {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val slowDelete =
                object : com.runningcoach.data.SecretStore by secrets {
                    override fun delete(account: String) {
                        entered.countDown()
                        release.await()
                        secrets.delete(account)
                    }
                }
            prefs.save(AppPreferences(ownerAthleteId = OWNER))
            secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
            val holder = holder(this, slowDelete).also { it.restore().join() }
            val session = assertNotNull(holder.state.value.session)

            val logout = holder.logout(clearLocalData = false)
            assertTrue(holder.state.value.loggingOut)
            withContext(Dispatchers.IO) { entered.await() }
            val attempt = session.writes.runOrBusy(OWNER, "busy") { "wrote" }
            release.countDown()
            logout.join()

            assertEquals("busy", attempt)
            assertNull(holder.state.value.session)
        }

    @Test
    fun `a second add while one is running is ignored, so neither athlete is lost`() =
        runTest {
            named(COACHED, "Coached Example")
            named(OTHER, "Other Example")
            val holder = connected(this)

            val first = holder.add(COACHED)
            val second = holder.add(OTHER)
            first.join()
            second.join()

            assertEquals(listOf(OWNER, COACHED), assertNotNull(holder.state.value.session).athleteIds)
            assertEquals(listOf(COACHED), prefs.load().coachedAthleteIds)
            assertEquals(OTHER, holder.state.value.addAthleteInput)
            assertEquals(listOf("/athlete/$COACHED"), server.requests.map { it.path })
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `pressing connect again while connecting starts no second connect`() =
        runTest {
            named(OWNER, "Owner Example")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId(OWNER)

            val first = holder.save()
            val second = holder.save()
            first.join()
            second.join()

            assertEquals(1, server.requests.count { it.path == "/athlete/$OWNER" })
            assertNotNull(holder.state.value.session).close()
        }

    @Test
    fun `adding or removing an athlete when the preferences cannot be saved reports it and leaves the session as it was`() =
        runTest {
            named(OTHER, "Other Example")
            val holder = connected(this, COACHED)
            val session = assertNotNull(holder.state.value.session)
            breakPreferences()

            holder.add(OTHER).join()

            assertTrue("preferences file" in assertNotNull(holder.state.value.athleteError))
            assertEquals(listOf(OWNER, COACHED), session.athleteIds)

            holder.removeCoached(COACHED).join()

            assertTrue("preferences file" in assertNotNull(holder.state.value.athleteError))
            assertEquals(listOf(OWNER, COACHED), session.athleteIds)
            session.close()
        }

    @Test
    fun `an athlete that cannot be checked for another reason is reported and nothing changes`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$COACHED", HttpStatusCode.InternalServerError, "{}")
            val holder = connected(this)

            holder.add(COACHED).join()

            assertTrue("Could not check athlete $COACHED" in assertNotNull(holder.state.value.athleteError))
            assertEquals(listOf(OWNER), assertNotNull(holder.state.value.session).athleteIds)
            assertTrue(prefs.load().coachedAthleteIds.isEmpty())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `an athlete whose plan write is running cannot be removed`() =
        runTest {
            val holder = connected(this, COACHED)
            val session = assertNotNull(holder.state.value.session)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val write = launch { session.writes.runOrBusy(COACHED, Unit) { started.complete(Unit).also { release.await() } } }
            started.await()

            holder.removeCoached(COACHED).join()

            assertTrue("still running" in assertNotNull(holder.state.value.athleteError))
            assertEquals(listOf(OWNER, COACHED), session.athleteIds)
            assertEquals(listOf(COACHED), prefs.load().coachedAthleteIds)
            release.complete(Unit)
            write.join()
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val OTHER = "i900003"
    }
}
