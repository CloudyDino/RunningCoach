package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.OAUTH_TOKEN_ACCOUNT
import com.runningcoach.data.OAuthAuthorization
import com.runningcoach.data.PreferencesStore
import com.runningcoach.oauth.OAUTH_SCOPES
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.respondJson
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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

    private fun oauthHolder(scope: CoroutineScope) =
        ConnectHolder(
            AppServices({ server.engine }, secrets, PreferencesStore(prefsFile), Clock.systemUTC(), {}, {}),
            scope,
            "synthetic-public-id",
            { OAuthAuthorization("synthetic-code", "synthetic-verifier") },
        )

    private fun athleteOk(vararg ids: String) = ids.forEach { server.onJson(HttpMethod.Get, "/athlete/$it", body = """{"id":"$it"}""") }

    /** Every file under the temp dir whose text contains [secret]. */
    private fun filesContaining(secret: String) =
        dir
            .toFile()
            .walkTopDown()
            .filter { it.isFile && secret in it.readText() }
            .toList()

    @Test
    fun `OAuth sign in saves only the token in the secret store`() =
        runTest {
            server.onJson(
                HttpMethod.Post,
                "/api/oauth/token",
                body =
                    """{"token_type":"Bearer","access_token":"synthetic-oauth-token","scope":"$OAUTH_SCOPES",""" +
                        """"athlete":{"id":"i900001"}}""",
            )
            athleteOk("i900001")
            val holder = oauthHolder(this)
            holder.signInOAuth().join()

            assertNull(holder.state.value.error)
            assertTrue(holder.state.value.oauth)
            assertEquals("synthetic-oauth-token", secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertTrue(PreferencesStore(prefsFile).load().oauthSignIn)
            assertTrue(filesContaining("synthetic-oauth-token").isEmpty())
            assertEquals("Bearer synthetic-oauth-token", server.requests.last().headers[HttpHeaders.Authorization])
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `OAuth sign in rejects missing permissions without persisting token`() =
        runTest {
            server.onJson(
                HttpMethod.Post,
                "/api/oauth/token",
                body =
                    """{"token_type":"Bearer","access_token":"synthetic-oauth-token","scope":"ACTIVITY:READ",""" +
                        """"athlete":{"id":"i900001"}}""",
            )
            server.onJson(HttpMethod.Delete, "/disconnect-app", body = "{}")
            val holder = oauthHolder(this)
            holder.signInOAuth().join()

            assertNull(holder.state.value.session)
            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .contains("permissions"),
            )
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertEquals("Bearer synthetic-oauth-token", server.requests.last().headers[HttpHeaders.Authorization])
            assertEquals("/disconnect-app", server.requests.last().path)
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "ACTIVITY:WRITE,WELLNESS:WRITE,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE",
            "ACTIVITY:WRITE,WELLNESS:WRITE,CALENDAR:WRITE,SETTINGS:WRITE",
        ],
    )
    fun `OAuth accepts write for read but requires library permission`(scopes: String) =
        runTest {
            server.onJson(
                HttpMethod.Post,
                "/api/oauth/token",
                body = """{"token_type":"Bearer","access_token":"synthetic-token","scope":"$scopes","athlete":{"id":"i900001"}}""",
            )
            server.onJson(HttpMethod.Delete, "/disconnect-app", body = "{}")
            athleteOk("i900001")
            val holder = oauthHolder(this)
            holder.signInOAuth().join()
            if ("LIBRARY:WRITE" in scopes) {
                assertNotNull(holder.state.value.session)
                assertEquals("synthetic-token", secrets.entries[OAUTH_TOKEN_ACCOUNT])
                holder.state.value.session
                    ?.close()
            } else {
                assertNull(holder.state.value.session)
                assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
                assertTrue(
                    holder.state.value.error
                        .orEmpty()
                        .contains("permissions"),
                )
                assertEquals("/disconnect-app", server.requests.last().path)
            }
        }

    @Test
    fun `second OAuth sign in does not start another exchange`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            server.on(HttpMethod.Post, "/api/oauth/token") {
                started.complete(Unit)
                awaitCancellation()
            }
            val holder = oauthHolder(this)
            val first = holder.signInOAuth()
            started.await()
            holder.signInOAuth().join()
            assertEquals(1, server.requests.count { it.path == "/api/oauth/token" })
            holder.cancelOAuth()
            first.join()
        }

    @Test
    fun `OAuth connect failure revokes the discarded token`() =
        runTest {
            server.onJson(
                HttpMethod.Post,
                "/api/oauth/token",
                body =
                    """{"token_type":"Bearer","access_token":"synthetic-oauth-token","scope":"$OAUTH_SCOPES",""" +
                        """"athlete":{"id":"i900001"}}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/i900001", HttpStatusCode.Forbidden, "{}")
            server.onJson(HttpMethod.Delete, "/disconnect-app", body = "{}")
            val holder = oauthHolder(this)

            holder.signInOAuth().join()

            assertNull(holder.state.value.session)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertEquals("/disconnect-app", server.requests.last().path)
            assertEquals("Bearer synthetic-oauth-token", server.requests.last().headers[HttpHeaders.Authorization])
            assertFalse(
                holder.state.value.error
                    .orEmpty()
                    .contains("Revoke RunningCoach"),
            )
        }

    @Test
    fun `OAuth abandoned token warns when revocation fails`() =
        runTest {
            server.onJson(
                HttpMethod.Post,
                "/api/oauth/token",
                body =
                    """{"token_type":"Bearer","access_token":"synthetic-oauth-token","scope":"ACTIVITY:READ",""" +
                        """"athlete":{"id":"i900001"}}""",
            )
            server.onJson(HttpMethod.Delete, "/disconnect-app", HttpStatusCode.Forbidden, "{}")
            val holder = oauthHolder(this)
            holder.signInOAuth().join()

            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertTrue(
                holder.state.value.oauthRevokeWarning
                    .orEmpty()
                    .contains("Settings → Apps"),
            )
        }

    @Test
    fun `OAuth token exchange failure suggests retry or API key`() =
        runTest {
            server.onJson(HttpMethod.Post, "/api/oauth/token", HttpStatusCode.BadRequest, "{}")
            val holder = oauthHolder(this)

            holder.signInOAuth().join()

            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .contains("Sign-in failed. Try again, or use an API key."),
            )
            assertFalse(holder.state.value.oauthConnecting)
            assertNull(holder.state.value.session)
        }

    @Test
    fun `OAuth restore uses bearer and disconnect revokes then deletes token`() =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            athleteOk("i900001")
            server.onJson(HttpMethod.Delete, "/disconnect-app", body = "{}")
            val holder = holder(this)

            holder.restore().join()
            assertTrue(holder.state.value.oauth)
            holder.refreshNames().join()
            assertEquals("Bearer synthetic-oauth-token", server.requests.first().headers[HttpHeaders.Authorization])
            holder.logout(clearLocalData = false).join()

            assertNull(holder.state.value.session)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertEquals("/disconnect-app", server.requests.last().path)
            assertFalse(prefsFile.readText().contains("synthetic-oauth-token"))
        }

    @ParameterizedTest
    @ValueSource(ints = [401, 403])
    fun `disconnect removes token even if revocation fails`(status: Int) =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            server.onJson(HttpMethod.Delete, "/disconnect-app", HttpStatusCode.fromValue(status), "{}")
            val holder = holder(this)
            holder.restore().join()

            holder.logout(clearLocalData = false).join()

            assertNull(holder.state.value.session)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            if (status == 401) {
                assertNull(holder.state.value.error)
            } else {
                assertTrue(
                    holder.state.value.error
                        .orEmpty()
                        .contains("Token removed from this computer"),
                )
                assertTrue(
                    holder.state.value.error
                        .orEmpty()
                        .contains("Settings → Apps"),
                )
            }
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `disconnect times out a stalled revoke and still removes token`() =
        runTest {
            val server = FakeIntervalsServer(StandardTestDispatcher(testScheduler))
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            server.on(HttpMethod.Delete, "/disconnect-app") { awaitCancellation() }
            val services =
                AppServices(
                    { server.engine },
                    secrets,
                    PreferencesStore(prefsFile),
                    Clock.systemUTC(),
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            val holder = ConnectHolder(services, this)
            holder.restore().join()
            val before = testScheduler.currentTime

            holder.logout(clearLocalData = false).join()

            assertEquals(3_000L, testScheduler.currentTime - before)
            assertNull(holder.state.value.session)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .contains("Settings → Apps"),
            )
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `disconnect offline still removes token and warns`() =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            server.on(HttpMethod.Delete, "/disconnect-app") { throw java.io.IOException("offline") }
            val holder = holder(this)
            holder.restore().join()

            holder.logout(clearLocalData = false).join()

            assertNull(holder.state.value.session)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .contains("Settings → Apps"),
            )
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `failed token deletion keeps session and permits retry without revoking twice`() =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            secrets.failOnDelete = true
            server.onJson(HttpMethod.Delete, "/disconnect-app", body = "{}")
            val holder = holder(this)
            holder.restore().join()
            holder.logout(clearLocalData = false).join()
            assertNotNull(holder.state.value.session)
            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .contains("Could not remove"),
            )
            secrets.failOnDelete = false
            holder.logout(clearLocalData = false).join()
            assertNull(holder.state.value.session)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `failed revoke and deletion keep session and reopen writes`() =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            secrets.failOnDelete = true
            server.onJson(HttpMethod.Delete, "/disconnect-app", HttpStatusCode.Forbidden, "{}")
            val holder = holder(this)
            holder.restore().join()
            val session = assertNotNull(holder.state.value.session)
            holder.logout(false).join()
            assertSame(session, holder.state.value.session)
            assertEquals("ok", session.writes.runOrBusy("i900001", "busy") { "ok" })
            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .contains("Could not remove"),
            )
            session.close()
        }

    @Test
    fun `legacy preferences restore API key with basic authentication`() =
        runTest {
            prefsFile.parent.createDirectories()
            prefsFile.writeText("""{"ownerAthleteId":"i900001"}""")
            secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
            athleteOk("i900001")
            val holder = holder(this)
            holder.restore().join()
            holder.refreshNames().join()
            assertFalse(holder.state.value.oauth)
            val expected = Base64.getEncoder().encodeToString("API_KEY:$TEST_API_KEY".toByteArray())
            assertEquals("Basic $expected", server.requests.first().headers[HttpHeaders.Authorization])
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `OAuth add athlete forbidden explains coach app opt in`() =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            server.onJson(HttpMethod.Get, "/athlete/i900002", HttpStatusCode.Forbidden, "{}")
            val holder = holder(this)
            holder.restore().join()
            holder.onAddAthleteInput("i900002")
            holder.addCoached().join()
            assertTrue(
                holder.state.value.athleteError
                    .orEmpty()
                    .contains("coach's apps"),
            )
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `OAuth add athlete with revoked sign in explains how to reconnect`() =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            server.onJson(HttpMethod.Get, "/athlete/i900002", HttpStatusCode.Unauthorized, "{}")
            val holder = holder(this)
            holder.restore().join()
            holder.onAddAthleteInput("i900002")
            holder.addCoached().join()
            assertEquals(
                "Your sign-in expired or was revoked. Disconnect in Settings → Account, then sign in again.",
                holder.state.value.athleteError,
            )
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `replace key refuses an OAuth session`() =
        runTest {
            PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = "i900001", oauthSignIn = true))
            secrets.entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-oauth-token"
            val holder = holder(this)
            holder.restore().join()
            holder.replaceKey(TEST_API_KEY).join()
            assertTrue(
                holder.state.value.keyError
                    .orEmpty()
                    .contains("Disconnect OAuth"),
            )
            assertNull(secrets.entries[API_KEY_ACCOUNT])
            assertEquals("synthetic-oauth-token", secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertTrue(server.requests.isEmpty())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `API key connect cancels a waiting OAuth sign in`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val holder =
                ConnectHolder(
                    AppServices({ server.engine }, secrets, PreferencesStore(prefsFile), Clock.systemUTC(), {}, {}),
                    this,
                    "synthetic-public-id",
                    {
                        started.complete(Unit)
                        awaitCancellation()
                    },
                )
            athleteOk("i900001")
            val signIn = holder.signInOAuth()
            started.await()
            assertTrue(holder.state.value.oauthConnecting)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")
            holder.save().join()
            assertTrue(signIn.isCancelled)
            assertFalse(holder.state.value.oauthConnecting)
            assertFalse(holder.state.value.oauth)
            assertNotNull(holder.state.value.session)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `cancel stops a waiting OAuth sign in`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val holder =
                ConnectHolder(
                    AppServices({ server.engine }, secrets, PreferencesStore(prefsFile), Clock.systemUTC(), {}, {}),
                    this,
                    "synthetic-public-id",
                    {
                        started.complete(Unit)
                        awaitCancellation()
                    },
                )
            val signIn = holder.signInOAuth()
            started.await()
            holder.cancelOAuth()
            signIn.join()
            assertTrue(signIn.isCancelled)
            assertFalse(holder.state.value.oauthConnecting)
            assertFalse(holder.state.value.saving)
            assertNull(holder.state.value.error)
        }

    @Test
    fun `cancel interrupts a stalled token exchange`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            server.on(HttpMethod.Post, "/api/oauth/token") {
                started.complete(Unit)
                awaitCancellation()
            }
            val holder = oauthHolder(this)
            val signIn = holder.signInOAuth()
            started.await()
            assertTrue(holder.state.value.oauthConnecting)
            assertFalse(holder.state.value.saving)

            holder.cancelOAuth()
            signIn.join()

            assertTrue(signIn.isCancelled)
            assertNull(holder.state.value.session)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertEquals(0, server.inFlight)
            assertNull(holder.state.value.error)
        }

    @Test
    fun `cancel after token exchange revokes token instead of saving it`() =
        runTest {
            val checkingAthlete = CompletableDeferred<Unit>()
            server.onJson(
                HttpMethod.Post,
                "/api/oauth/token",
                body =
                    """{"token_type":"Bearer","access_token":"synthetic-oauth-token","scope":"$OAUTH_SCOPES",""" +
                        """"athlete":{"id":"i900001"}}""",
            )
            server.on(HttpMethod.Get, "/athlete/i900001") {
                checkingAthlete.complete(Unit)
                awaitCancellation()
            }
            server.onJson(HttpMethod.Delete, "/disconnect-app", body = "{}")
            val holder = oauthHolder(this)
            val signIn = holder.signInOAuth()
            checkingAthlete.await()
            assertTrue(holder.state.value.oauthConnecting)

            holder.cancelOAuth()
            signIn.join()

            assertTrue(signIn.isCancelled)
            assertNull(holder.state.value.session)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertFalse(prefsFile.exists())
            assertEquals("/disconnect-app", server.requests.last().path)
            assertEquals("Bearer synthetic-oauth-token", server.requests.last().headers[HttpHeaders.Authorization])
        }

    @Test
    fun `API key connect cancels a stalled OAuth exchange`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            server.on(HttpMethod.Post, "/api/oauth/token") {
                started.complete(Unit)
                awaitCancellation()
            }
            athleteOk("i900001")
            val holder = oauthHolder(this)
            val signIn = holder.signInOAuth()
            started.await()
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            assertTrue(signIn.isCancelled)
            assertEquals(TEST_API_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertNotNull(holder.state.value.session)
            assertFalse(holder.state.value.oauth)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `API key connect cancels OAuth athlete check and revokes its token`() =
        runTest {
            val checkingAthlete = CompletableDeferred<Unit>()
            server.onJson(
                HttpMethod.Post,
                "/api/oauth/token",
                body =
                    """{"token_type":"Bearer","access_token":"synthetic-oauth-token","scope":"$OAUTH_SCOPES",""" +
                        """"athlete":{"id":"i900001"}}""",
            )
            server.on(HttpMethod.Get, "/athlete/i900001") {
                checkingAthlete.complete(Unit)
                awaitCancellation()
            }
            athleteOk("i900001")
            server.onJson(HttpMethod.Delete, "/disconnect-app", body = "{}")
            val holder = oauthHolder(this)
            val signIn = holder.signInOAuth()
            checkingAthlete.await()
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            assertTrue(signIn.isCancelled)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertEquals(TEST_API_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertEquals(1, server.requests.count { it.path == "/disconnect-app" })
            assertNotNull(holder.state.value.session)
            assertFalse(holder.state.value.oauth)
            holder.state.value.session
                ?.close()
        }

    @ParameterizedTest
    @ValueSource(strings = ["success", "failure", "cancel"])
    fun `failed abandoned token revoke remains visible after fallback or cancel`(action: String) =
        runTest {
            val checkingAthlete = CompletableDeferred<Unit>()
            server.onJson(
                HttpMethod.Post,
                "/api/oauth/token",
                body = """{"token_type":"Bearer","access_token":"synthetic-token","scope":"$OAUTH_SCOPES","athlete":{"id":"i900001"}}""",
            )
            server.on(HttpMethod.Get, "/athlete/i900001") {
                checkingAthlete.complete(Unit)
                awaitCancellation()
            }
            if (action == "failure") {
                server.onJson(HttpMethod.Get, "/athlete/i900001", HttpStatusCode.Forbidden, "{}")
            } else {
                athleteOk("i900001")
            }
            server.onJson(HttpMethod.Delete, "/disconnect-app", HttpStatusCode.Forbidden, "{}")
            val holder = oauthHolder(this)
            val signIn = holder.signInOAuth()
            checkingAthlete.await()
            if (action != "cancel") {
                holder.onApiKey(TEST_API_KEY)
                holder.onOwnId("i900001")
                holder.save().join()
                if (action == "success") {
                    assertNotNull(holder.state.value.session)
                } else {
                    assertNull(holder.state.value.session)
                    assertTrue(
                        holder.state.value.error
                            .orEmpty()
                            .contains("refused"),
                    )
                }
            } else {
                holder.cancelOAuth()
                signIn.join()
            }
            val warning =
                holder.state.value.oauthRevokeWarning
                    .orEmpty()
            assertTrue(warning.contains("Sign-in stopped"))
            assertTrue(warning.contains("Settings → Apps"))
            holder.dismissOAuthRevokeWarning()
            assertNull(holder.state.value.oauthRevokeWarning)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `stalled token exchange times out`() =
        runTest {
            val server = FakeIntervalsServer(StandardTestDispatcher(testScheduler))
            server.on(HttpMethod.Post, "/api/oauth/token") { awaitCancellation() }
            val services =
                AppServices(
                    { server.engine },
                    secrets,
                    PreferencesStore(prefsFile),
                    Clock.systemUTC(),
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            val holder =
                ConnectHolder(services, this, "synthetic-public-id") {
                    OAuthAuthorization("synthetic-code", "synthetic-verifier")
                }

            holder.signInOAuth().join()

            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .contains("timed out"),
            )
            assertFalse(holder.state.value.oauthConnecting)
            assertNull(secrets.entries[OAUTH_TOKEN_ACCOUNT])
            assertEquals(1, server.requests.size)
        }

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

    @Test
    fun `RR-2 a connect that cannot read the stored key writes nothing, so a failed preferences save cannot delete it`() =
        runTest {
            athleteOk("i900001")
            val previousKey = "synthetic-previous-key-7d21"
            secrets.entries[API_KEY_ACCOUNT] = previousKey
            // The store refuses reads but takes writes, and the preferences save fails.
            secrets.failOnRead = true
            prefsFile.parent.createDirectories()
            prefsFile.writeText("not json")
            val holder = holder(this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId("i900001")

            holder.save().join()

            val error = assertNotNull(holder.state.value.error)
            assertTrue(error.startsWith(ConnectHolder.UNREADABLE_KEY_MESSAGE), error)
            assertEquals(mapOf(API_KEY_ACCOUNT to previousKey), secrets.entries.toMap())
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

    @ParameterizedTest
    @ValueSource(strings = ["abc", "i", "xi123", "i123abc", "I123"])
    fun `AC 123 text that is no athlete id is never looked up`(text: String) =
        runTest {
            val holder = connected(this)
            athleteOk("i123")

            holder.onAddAthleteInput(text)
            testScheduler.advanceTimeBy(10 * ConnectHolder.ATHLETE_LOOKUP_DELAY_MS)
            testScheduler.runCurrent()

            assertTrue(server.requests.isEmpty(), "$text: ${server.requests}")
            assertNull(holder.state.value.lookupName)
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 123 a pasted id with spaces around it is looked up`() =
        runTest {
            val holder = connected(this)
            server.onJson(HttpMethod.Get, "/athlete/i123", body = """{"id":"i123","name":"Taylor Brooks"}""")

            holder.onAddAthleteInput(" i123 ").join()

            assertEquals("Taylor Brooks", holder.state.value.lookupName)
            assertEquals(listOf("/athlete/i123"), server.requests.map { it.path })
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 123 a refused id finds no one`() =
        runTest {
            val holder = connected(this)
            server.onJson(HttpMethod.Get, "/athlete/i404", HttpStatusCode.Forbidden, "{}")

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
            val secondAnswered = CompletableDeferred<Unit>()
            server.on(HttpMethod.Get, "/athlete/i12") {
                secondAnswered.await()
                respondJson("""{"id":"i12","name":"Sam Lee"}""")
            }

            val stale = holder.onAddAthleteInput("i123")
            testScheduler.advanceTimeBy(ConnectHolder.ATHLETE_LOOKUP_DELAY_MS + 1)
            testScheduler.runCurrent()
            while (server.inFlight == 0) yield()
            // Same text, so the lookup is still the input's; then the input changes while it is answered.
            holder.state.value.let { assertEquals("i123", it.addAthleteInput) }
            val current = holder.onAddAthleteInput("i12")
            answered.complete(Unit)
            // Waits until the stale lookup has finished, answer and all, so a result it would show is shown by now; the
            // new input's lookup is held unanswered meanwhile, so it cannot overwrite one.
            stale.join()
            testScheduler.runCurrent()

            assertEquals("i12", holder.state.value.addAthleteInput)
            assertNull(holder.state.value.lookupName)
            secondAnswered.complete(Unit)
            current.join()
            assertEquals("Sam Lee", holder.state.value.lookupName)
            holder.state.value.session
                ?.close()
        }

    /** A holder restored onto [OWNER] coaching [COACHED_A] and [COACHED_B], with [TEST_API_KEY]. */
    private suspend fun connectedCoaching(scope: CoroutineScope): ConnectHolder {
        PreferencesStore(prefsFile).save(AppPreferences(ownerAthleteId = OWNER, coachedAthleteIds = listOf(COACHED_A, COACHED_B)))
        secrets.entries[API_KEY_ACCOUNT] = TEST_API_KEY
        return holder(scope).also { it.restore().join() }
    }

    @Test
    fun `AC 121 a replaced key keeps the selected athlete the new key can read and confirms the change`() =
        runTest {
            val holder = connectedCoaching(this)
            assertNotNull(holder.state.value.session).select(COACHED_A)
            athleteOk(OWNER, COACHED_A)

            holder.replaceKey(NEW_KEY).join()

            val state = holder.state.value
            val after = assertNotNull(state.session)
            assertEquals(COACHED_A, after.selectedAthleteId.value)
            assertEquals(listOf(OWNER, COACHED_A, COACHED_B), after.athleteIds)
            assertTrue(state.keyReplaced)
            assertNull(state.keyError)
            assertEquals(NEW_KEY, secrets.entries[API_KEY_ACCOUNT])
            after.close()
        }

    @Test
    fun `AC 121 a replaced key that cannot read the selected athlete selects the owner`() =
        runTest {
            val holder = connectedCoaching(this)
            assertNotNull(holder.state.value.session).select(COACHED_A)
            athleteOk(OWNER)
            server.onJson(HttpMethod.Get, "/athlete/$COACHED_A", HttpStatusCode.Forbidden, "{}")

            holder.replaceKey(NEW_KEY).join()

            val after = assertNotNull(holder.state.value.session)
            assertEquals(OWNER, after.selectedAthleteId.value)
            assertTrue(holder.state.value.keyReplaced)
            after.close()
        }

    @Test
    fun `AC 121 replacing the key ends the old session's work, so no request goes out with the old key afterwards`() =
        runTest {
            val holder = connected(this)
            val before = assertNotNull(holder.state.value.session)
            athleteOk(OWNER)
            // Old-session work that sends a request with the old key once the gate opens.
            val gate = CompletableDeferred<Unit>()
            val pending = holder.sessionScope(before).launch { gate.await().also { before.client.getAthlete(OWNER) } }

            holder.replaceKey(NEW_KEY).join()
            gate.complete(Unit)
            testScheduler.advanceUntilIdle()

            assertTrue(holder.state.value.session !== before)
            assertTrue(pending.isCancelled)
            assertTrue(server.requests.isNotEmpty())
            assertTrue(server.requests.all { it.headers[HttpHeaders.Authorization] == basicAuth(NEW_KEY) }, "${server.requests}")
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 121 replacing the key clears the add-athlete fields and drops a lookup still being answered`() =
        runTest {
            val holder = connected(this)
            athleteOk(OWNER)
            val answered = CompletableDeferred<Unit>()
            server.on(HttpMethod.Get, "/athlete/i123") {
                answered.await()
                respondJson("""{"id":"i123","name":"Taylor Brooks"}""")
            }
            val lookup = holder.onAddAthleteInput("i123")
            testScheduler.advanceTimeBy(ConnectHolder.ATHLETE_LOOKUP_DELAY_MS + 1)
            testScheduler.runCurrent()
            while (server.inFlight == 0) yield()

            holder.replaceKey(NEW_KEY).join()
            answered.complete(Unit)
            lookup.join()
            testScheduler.advanceUntilIdle()

            assertTrue(lookup.isCancelled)
            val state = holder.state.value
            assertTrue(state.keyReplaced)
            assertEquals("", state.addAthleteInput)
            assertNull(state.lookupName)
            assertNull(state.lookupError)
            state.session?.close()
        }

    @ParameterizedTest
    @ValueSource(ints = [401, 403, 404, 500])
    fun `AC 121 a failed check of the new key is reported with its status and keeps the old key and session`(status: Int) =
        runTest {
            val holder = connected(this)
            val before = assertNotNull(holder.state.value.session)
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", HttpStatusCode.fromValue(status), "{}")

            holder.replaceKey(NEW_KEY).join()

            val error = assertNotNull(holder.state.value.keyError)
            assertTrue("$status" in error && "current key is kept" in error, error)
            if (status < 500) assertTrue("refused this key" in error, error)
            assertFalse(holder.state.value.keyReplaced)
            assertEquals(TEST_API_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertSame(before, holder.state.value.session)
            // The write gate is open again.
            assertEquals("wrote", before.writes.runOrBusy(OWNER, "busy") { "wrote" })
            before.close()
        }

    @Test
    fun `AC 121 a new key the secret store cannot save keeps the old key and session and reopens the write gate`() =
        runTest {
            val holder = connected(this)
            val before = assertNotNull(holder.state.value.session)
            athleteOk(OWNER)
            secrets.failOnWrite = true

            holder.replaceKey(NEW_KEY).join()

            val error = assertNotNull(holder.state.value.keyError)
            assertTrue("secret store" in error && "current key is kept" in error, error)
            assertEquals(TEST_API_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertSame(before, holder.state.value.session)
            assertFalse(holder.state.value.replacingKey)
            assertEquals("wrote", before.writes.runOrBusy(OWNER, "busy") { "wrote" })
            before.close()
        }

    @Test
    fun `RR-2 a key replace that cannot read the current key stops before writing, so a failed preferences save cannot lose it`() =
        runTest {
            val holder = connected(this)
            val before = assertNotNull(holder.state.value.session)
            athleteOk(OWNER)
            // The store refuses reads but takes writes, and the preferences save fails.
            secrets.failOnRead = true
            prefsFile.writeText("not json")

            holder.replaceKey(NEW_KEY).join()

            val error = assertNotNull(holder.state.value.keyError)
            assertTrue(error.startsWith(ConnectHolder.UNREADABLE_KEY_MESSAGE) && "current key is kept" in error, error)
            assertEquals(mapOf(API_KEY_ACCOUNT to TEST_API_KEY), secrets.entries.toMap())
            assertSame(before, holder.state.value.session)
            assertFalse(holder.state.value.keyReplaced)
            assertFalse(holder.state.value.replacingKey)
            assertEquals("wrote", before.writes.runOrBusy(OWNER, "busy") { "wrote" })
            before.close()
        }

    @Test
    fun `AC 121 a key replace is refused while a plan write runs, and sends nothing`() =
        runTest {
            val holder = connected(this)
            val session = assertNotNull(holder.state.value.session)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val write = launch { session.writes.runOrBusy(OWNER, Unit) { started.complete(Unit).also { release.await() } } }
            started.await()

            holder.replaceKey(NEW_KEY).join()

            assertTrue("plan write" in assertNotNull(holder.state.value.keyError))
            assertFalse(holder.state.value.replacingKey)
            assertTrue(server.requests.isEmpty())
            assertEquals(TEST_API_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertSame(session, holder.state.value.session)
            release.complete(Unit)
            write.join()
            session.close()
        }

    @ParameterizedTest
    @ValueSource(strings = ["", "   "])
    fun `AC 121 a blank new key is a field error and sends nothing`(key: String) =
        runTest {
            val holder = connected(this)

            holder.replaceKey(key).join()

            assertEquals("API key must not be empty", holder.state.value.keyError)
            assertFalse(holder.state.value.replacingKey)
            assertTrue(server.requests.isEmpty())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `logging out while the key is replaced is refused with the reason, and the replace still completes`() =
        runTest {
            val holder = connected(this)
            val checked = CompletableDeferred<Unit>()
            server.on(HttpMethod.Get, "/athlete/$OWNER") {
                checked.await()
                respondJson("""{"id":"$OWNER"}""")
            }
            val replace = holder.replaceKey(NEW_KEY)
            while (server.inFlight == 0) yield()
            assertEquals(REPLACING_KEY_LOGOUT_MESSAGE, holder.state.value.logoutBlockedReason(writing = false))

            holder.logout(clearLocalData = true).join()

            assertEquals(REPLACING_KEY_LOGOUT_MESSAGE, holder.state.value.error)
            assertFalse(holder.state.value.loggingOut)
            assertNotNull(holder.state.value.session)
            checked.complete(Unit)
            replace.join()
            assertEquals(NEW_KEY, secrets.entries[API_KEY_ACCOUNT])
            assertTrue(holder.state.value.keyReplaced)
            assertNull(holder.state.value.logoutBlockedReason(writing = false))
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 123 adding a found athlete uses the lookup's answer and sends no second request`() =
        runTest {
            val holder = connected(this)
            server.onJson(HttpMethod.Get, "/athlete/i123", body = """{"id":"i123","name":"Taylor Brooks"}""")
            holder.onAddAthleteInput("i123").join()

            holder.addCoached().join()

            assertEquals(listOf(OWNER, "i123"), assertNotNull(holder.state.value.session).athleteIds)
            assertEquals("Taylor Brooks", holder.state.value.nameOf("i123"))
            assertEquals(listOf("/athlete/i123"), server.requests.map { it.path })
            holder.state.value.session
                ?.close()
        }

    @ParameterizedTest
    @ValueSource(strings = ["abc", "i", "xi123", "I123"])
    fun `AC 123 adding text that is no athlete id is a field error and sends nothing`(text: String) =
        runTest {
            val holder = connected(this)
            holder.onAddAthleteInput(text)

            holder.addCoached().join()

            assertTrue("Athlete id" in assertNotNull(holder.state.value.athleteError))
            assertTrue(server.requests.isEmpty())
            holder.state.value.session
                ?.close()
        }

    @Test
    fun `AC 123 Add is enabled only for a found athlete not listed yet while nothing else runs, with its label`() {
        val ids = listOf(OWNER, COACHED_A)
        val found = ConnectState(addAthleteInput = "i123", lookupName = "Taylor Brooks")
        assertFalse(ConnectState(addAthleteInput = "i123").canAddAthlete(ids))
        assertNull(ConnectState(addAthleteInput = "i123").lookupLabel(ids))
        assertTrue(found.canAddAthlete(ids))
        assertEquals("Found: Taylor Brooks", found.lookupLabel(ids))
        val listed = ConnectState(addAthleteInput = " $COACHED_A ", lookupName = "Coached Example")
        assertFalse(listed.canAddAthlete(ids))
        assertEquals("Found: Coached Example · Already added", listed.lookupLabel(ids))
        assertFalse(found.copy(athleteBusy = true).canAddAthlete(ids))
        assertFalse(found.copy(loggingOut = true).canAddAthlete(ids))
    }

    @Test
    fun `log out is blocked with a reason while a plan write runs or the key is replaced`() {
        assertNull(ConnectState().logoutBlockedReason(writing = false))
        assertEquals(WRITE_RUNNING_LOGOUT_MESSAGE, ConnectState().logoutBlockedReason(writing = true))
        assertEquals(REPLACING_KEY_LOGOUT_MESSAGE, ConnectState(replacingKey = true).logoutBlockedReason(writing = false))
    }

    private companion object {
        const val COACHED_A = "i900002"
        const val COACHED_B = "i900003"
        const val OWNER = "i900001"
        const val NEW_KEY = "synthetic-new-key-5b2e"
        const val KEYSTROKE_GAP_MS = 100L
    }
}
