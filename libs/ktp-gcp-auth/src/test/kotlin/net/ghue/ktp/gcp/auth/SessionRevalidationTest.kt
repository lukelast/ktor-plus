package net.ghue.ktp.gcp.auth

import com.google.firebase.ErrorCode
import com.google.firebase.auth.AuthErrorCode
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseToken
import com.google.firebase.auth.UserInfo
import com.google.firebase.auth.UserRecord
import io.kotest.core.annotation.Isolate
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.principal
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sessions.defaultSessionSerializer
import io.ktor.server.sessions.sessions
import io.ktor.server.sessions.set
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import net.ghue.ktp.config.Env
import net.ghue.ktp.config.KtpConfig
import net.ghue.ktp.config.LOCAL_DEV_ENV_NAME
import net.ghue.ktp.ktor.plugin.RequestVirtualThreadPlugin
import org.koin.dsl.module
import org.koin.ktor.plugin.KoinIsolated

private val NOW = Instant.parse("2026-09-05T12:00:00Z")

// Avoid racing Firebase SDK class instrumentation with the other Firebase specs.
@Isolate
class SessionRevalidationTest :
    StringSpec({
        "cookie renewal preserves the check time and a due check refreshes the user and roles" {
            val fixture = RecheckFixture()
            fixture.app { browser ->
                browser.login().status shouldBe HttpStatusCode.OK
                val first = browser.get("/private").session()
                first.lastValidatedAt shouldBe NOW.epochSecond
                fixture.clock.advance(1.days)
                browser.get(AuthUrls.SESSION).status shouldBe HttpStatusCode.OK
                browser.get("/private").session().lastValidatedAt shouldBe first.lastValidatedAt
                verify(exactly = 1) { fixture.firebaseAuth.getUser("alice") }

                fixture.roles = setOf("user")
                fixture.name = "Updated Alice"
                fixture.clock.advance(1.days)
                browser.get(AuthUrls.SESSION).status shouldBe HttpStatusCode.OK
                val refreshed = browser.get("/private").session()
                refreshed.roles shouldBe setOf("user")
                refreshed.name shouldBe "Updated Alice"
                refreshed.lastValidatedAt shouldBe fixture.clock.instant().epochSecond
                fixture.loginCalls shouldBe 2
                verify(exactly = 2) { fixture.firebaseAuth.getUser("alice") }
                browser.get(AuthUrls.SESSION).status shouldBe HttpStatusCode.OK
                verify(exactly = 2) { fixture.firebaseAuth.getUser("alice") }
            }
        }

        "a protected request uses refreshed roles before authorizing the same request" {
            val fixture = RecheckFixture()
            fixture.roles = setOf("user")
            fixture.app { browser ->
                browser.get("/seed")
                val response = browser.get("/admin")
                response.status shouldBe HttpStatusCode.Forbidden
                fixture.protectedCalls shouldBe 0
                (response.headers[HttpHeaders.SetCookie] != null) shouldBe true
                browser.get("/private").session().roles shouldBe setOf("user")
                verify(exactly = 1) { fixture.firebaseAuth.getUser("alice") }
            }
        }

        val denials: Map<String, RecheckFixture.() -> Unit> =
            mapOf(
                "disabled account" to { disabled = true },
                "deleted account" to
                    {
                        lookupFailure = firebaseFailure(AuthErrorCode.USER_NOT_FOUND)
                    },
                "unverified email" to { verified = false },
                "application access denial" to { loginFailure = AuthDeniedException() },
            )
        for ((reason, deny) in denials) {
            for (path in listOf(AuthUrls.SESSION, "/private", "/admin", "/optional")) {
                "$reason clears the cookie and denies $path" {
                    val fixture = RecheckFixture().apply(deny)
                    fixture.app { browser ->
                        browser.get("/seed")
                        val response = browser.get(path)
                        response.status shouldBe HttpStatusCode.Unauthorized
                        response.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                        response.clearsCookie() shouldBe true
                        fixture.protectedCalls shouldBe 0
                        browser.get("/private").status shouldBe HttpStatusCode.Unauthorized
                        verify(exactly = 1) { fixture.firebaseAuth.getUser("alice") }
                    }
                }
            }
            "$reason also rejects a fresh login" {
                val fixture = RecheckFixture().apply(deny)
                fixture.app { browser ->
                    browser.login().status shouldBe HttpStatusCode.Unauthorized
                }
            }
        }

        for (path in listOf(AuthUrls.SESSION, "/private", "/admin", "/optional")) {
            for (dependency in listOf("Firebase", "user store")) {
                "$dependency failure preserves the cookie and retries on $path" {
                    val fixture = RecheckFixture()
                    if (dependency == "Firebase") fixture.lookupFailure = IOException("Unavailable")
                    else fixture.loginFailure = IOException("Unavailable")
                    fixture.app { browser ->
                        browser.get("/seed")
                        val response = browser.get(path)
                        response.status shouldBe HttpStatusCode.ServiceUnavailable
                        response.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                        response.headers[HttpHeaders.SetCookie] shouldBe null
                        fixture.protectedCalls shouldBe 0
                        fixture.lookupFailure = null
                        fixture.loginFailure = null
                        browser.get(path).status shouldBe HttpStatusCode.OK
                        verify(exactly = 2) { fixture.firebaseAuth.getUser("alice") }
                    }
                }
            }
        }

        for (dependency in listOf("Firebase", "login hook")) {
            "$dependency failing to build at a due check preserves the cookie and retries" {
                val fixture = RecheckFixture()
                val failure = IOException("No credentials")
                if (dependency == "Firebase") fixture.firebaseBuildFailure = failure
                else fixture.loginHookBuildFailure = failure
                fixture.app { browser ->
                    browser.get("/seed")
                    val response = browser.get(AuthUrls.SESSION)
                    response.status shouldBe HttpStatusCode.ServiceUnavailable
                    response.headers[HttpHeaders.SetCookie] shouldBe null
                    fixture.firebaseBuildFailure = null
                    fixture.loginHookBuildFailure = null
                    browser.get(AuthUrls.SESSION).status shouldBe HttpStatusCode.OK
                    fixture.loginCalls shouldBe 1
                }
            }
        }

        "a login hook that fails to build at logout keeps the cookie for a retry" {
            val fixture = RecheckFixture()
            fixture.loginHookBuildFailure = IOException("No credentials")
            fixture.app { browser ->
                browser.get("/seed")
                val response = browser.post(AuthUrls.LOGOUT)
                response.status shouldBe HttpStatusCode.InternalServerError
                response.headers[HttpHeaders.SetCookie] shouldBe null
                fixture.loginHookBuildFailure = null
                browser.post(AuthUrls.LOGOUT).status shouldBe HttpStatusCode.NoContent
                fixture.logoutCalls shouldBe 1
            }
        }

        "Firebase infrastructure errors are retryable rather than credential rejections" {
            val fixture = RecheckFixture()
            fixture.lookupFailure = firebaseFailure(AuthErrorCode.CONFIGURATION_NOT_FOUND)
            fixture.app { browser ->
                browser.get("/seed")
                browser.get(AuthUrls.SESSION).status shouldBe HttpStatusCode.ServiceUnavailable
                val response = browser.login()
                response.status shouldBe HttpStatusCode.ServiceUnavailable
                response.headers[HttpHeaders.SetCookie] shouldBe null
            }
        }

        "a revoked token is rejected at login" {
            val fixture = RecheckFixture()
            every { fixture.firebaseAuth.verifyIdToken("valid-token", true) } throws
                firebaseFailure(AuthErrorCode.REVOKED_ID_TOKEN)
            fixture.app { browser -> browser.login().status shouldBe HttpStatusCode.Unauthorized }
        }

        "a legacy encrypted cookie receives a full check and an updated cookie" {
            val fixture = RecheckFixture()
            fixture.roles = setOf("user")
            fixture.app { browser ->
                browser.get("/legacy").status shouldBe HttpStatusCode.NoContent
                val response = browser.get(AuthUrls.SESSION)
                response.status shouldBe HttpStatusCode.OK
                (response.headers[HttpHeaders.SetCookie] != null) shouldBe true
                val refreshed = browser.get("/private").session()
                refreshed.lastValidatedAt shouldBe NOW.epochSecond
                refreshed.roles shouldBe setOf("user")
                verify(exactly = 1) { fixture.firebaseAuth.getUser("alice") }
                verify(exactly = 0) { fixture.firebaseAuth.verifyIdToken(any(), any()) }
            }
        }

        for (stamp in listOf(0L, NOW.plusSeconds(1).epochSecond)) {
            "a missing or future validation timestamp ($stamp) requires a full check" {
                val fixture = RecheckFixture()
                fixture.seed = fixture.seed.copy(lastValidatedAt = stamp)
                fixture.app { browser ->
                    browser.get("/seed")
                    browser.get("/private").session().lastValidatedAt shouldBe NOW.epochSecond
                    verify(exactly = 1) { fixture.firebaseAuth.getUser("alice") }
                }
            }
        }

        "anonymous accounts can log in and revalidate until an unverified provider is linked" {
            val fixture = RecheckFixture()
            fixture.anonymous = true
            fixture.verified = false
            fixture.email = ""
            fixture.app { browser ->
                browser.login().status shouldBe HttpStatusCode.OK
                fixture.clock.advance(2.days)
                browser.get("/private").status shouldBe HttpStatusCode.OK
                fixture.email = "alice@example.test"
                fixture.providerData = arrayOf(mockk<UserInfo>())
                fixture.clock.advance(2.days)
                browser.get("/private").status shouldBe HttpStatusCode.Unauthorized
            }
        }

        "local dev sessions preserve their extra roles without loading Firebase after two days" {
            val fixture = RecheckFixture()
            fixture.app(localDev = true) { browser ->
                browser.get("${AuthUrls.DEV_LOGIN}?roles=ops").status shouldBe HttpStatusCode.Found
                fixture.clock.advance(3.days)
                browser.get("/private").session().roles shouldBe setOf("admin", "ops")
                verify(exactly = 0) { fixture.firebaseAuth.getUser(any()) }
            }
        }

        "a dev session is rejected outside local dev even with a fresh check timestamp" {
            val fixture = RecheckFixture()
            fixture.seed =
                fixture.seed.copy(userId = UserId(DEV_USER_ID), lastValidatedAt = NOW.epochSecond)
            fixture.app { browser ->
                browser.get("/seed")
                browser.get("/private").status shouldBe HttpStatusCode.Unauthorized
                browser.get("/seed")
                browser.get("/optional").status shouldBe HttpStatusCode.Unauthorized
                fixture.protectedCalls shouldBe 0
            }
        }

        "an optional route serves a request with no cookie as anonymous" {
            val fixture = RecheckFixture()
            fixture.app { browser ->
                val response = browser.get("/optional")
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldBe "anonymous"
                fixture.protectedCalls shouldBe 1
                verify(exactly = 0) { fixture.firebaseAuth.getUser(any()) }
            }
        }

        "an optional route rechecks a due cookie and passes a fresh one without Firebase" {
            val fixture = RecheckFixture()
            fixture.roles = setOf("user")
            fixture.app { browser ->
                browser.get("/seed")
                val refreshed = browser.get("/optional").session()
                refreshed.roles shouldBe setOf("user")
                refreshed.lastValidatedAt shouldBe NOW.epochSecond
                fixture.clock.advance(1.days)
                browser.get("/optional").session().lastValidatedAt shouldBe NOW.epochSecond
                fixture.protectedCalls shouldBe 2
                verify(exactly = 1) { fixture.firebaseAuth.getUser("alice") }
            }
        }
    })

private class RecheckFixture {
    val clock = RecheckClock()
    val firebaseAuth = mockk<FirebaseAuth>()
    var disabled = false
    var verified = true
    var name = "Alice"
    var email = "alice@example.test"
    var roles = setOf("admin")
    var anonymous = false
    var providerData = emptyArray<UserInfo>()
    var lookupFailure: Exception? = null
    var loginFailure: Exception? = null
    var firebaseBuildFailure: Exception? = null
    var loginHookBuildFailure: Exception? = null
    var loginCalls = 0
    var logoutCalls = 0
    var protectedCalls = 0
    var seed =
        UserSession(
            UserId("alice"),
            "alice@example.test",
            "Alice",
            setOf("admin"),
            TenantId("tenant"),
            NOW.minusSeconds(2.days.inWholeSeconds).epochSecond,
        )

    private val user =
        mockk<UserRecord> {
            every { isDisabled } answers { disabled }
            every { isEmailVerified } answers { verified }
            every { displayName } answers { name }
            every { email } answers { this@RecheckFixture.email }
            every { getProviderData() } answers { this@RecheckFixture.providerData }
        }
    private val token =
        mockk<FirebaseToken> {
            every { uid } returns "alice"
            every { claims } answers
                {
                    if (anonymous) mapOf("provider_id" to "anonymous") else emptyMap()
                }
        }
    private val lifecycle =
        object : AuthLifecycleHandler {
            override suspend fun onLogin(identity: LoginIdentity): UserSession {
                loginCalls++
                loginFailure?.let { throw it }
                return UserSession(
                    identity.userId,
                    identity.email,
                    identity.name,
                    roles,
                    TenantId("tenant"),
                )
            }

            override suspend fun onLogout(userSession: UserSession) {
                logoutCalls++
            }
        }

    init {
        every { firebaseAuth.verifyIdToken("valid-token", true) } answers
            {
                Thread.currentThread().isVirtual shouldBe true
                token
            }
        every { firebaseAuth.getUser("alice") } answers
            {
                Thread.currentThread().isVirtual shouldBe true
                lookupFailure?.let { throw it }
                user
            }
    }

    fun app(
        localDev: Boolean = false,
        test: suspend (HttpClient) -> Unit,
    ) = testApplication {
        val config = KtpConfig.create {
            if (localDev) env = Env(LOCAL_DEV_ENV_NAME) else setUnitTestEnv()
            overrideValue("app.name", "test.app")
            overrideValue("auth.secureCookies", "false")
        }
        application {
            install(KoinIsolated) {
                modules(
                    firebaseAuthModule(),
                    module {
                        single { config }
                        single {
                            firebaseBuildFailure?.let { throw it }
                            firebaseAuth
                        }
                        single<AuthLifecycleHandler> {
                            loginHookBuildFailure?.let { throw it }
                            lifecycle
                        }
                        single<Clock> { clock }
                    },
                )
            }
            install(RequestVirtualThreadPlugin)
            install(FirebaseAuthPlugin)
            routing {
                get("/seed") {
                    call.sessions.set(seed)
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/legacy") {
                    val legacy =
                        LegacySession(seed.userId, seed.email, seed.name, seed.roles, seed.tenantId)
                    val serialized = defaultSessionSerializer<LegacySession>().serialize(legacy)
                    call.response.cookies.append(
                        "TEST_APP",
                        config.createSessionTransportTransformer().transformWrite(serialized),
                        encoding = CookieEncoding.URI_ENCODING,
                        path = "/",
                    )
                    call.respond(HttpStatusCode.NoContent)
                }
                authenticateFirebase {
                    get("/private") {
                        protectedCalls++
                        call.respondText(Json.encodeToString(call.principal<UserSession>()!!))
                    }
                    requireRole(Role("admin")) {
                        get("/admin") {
                            protectedCalls++
                            call.respond(HttpStatusCode.OK)
                        }
                    }
                }
                // Mixed route: anonymous passes, a present cookie is checked like /private.
                authenticateFirebase(optional = true) {
                    get("/optional") {
                        protectedCalls++
                        val principal = call.principal<UserSession>()
                        call.respondText(
                            if (principal == null) "anonymous" else Json.encodeToString(principal)
                        )
                    }
                }
            }
        }
        test(
            createClient {
                install(HttpCookies)
                followRedirects = false
            }
        )
    }
}

private class RecheckClock : Clock() {
    private var now = NOW

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)

    fun advance(duration: Duration) {
        now = now.plusSeconds(duration.inWholeSeconds)
    }
}

@Serializable
private data class LegacySession(
    override val userId: UserId,
    override val email: String,
    override val name: String,
    override val roles: Set<String>,
    override val tenantId: TenantId,
) : UserPrincipal

private fun firebaseFailure(code: AuthErrorCode) =
    FirebaseAuthException(ErrorCode.UNKNOWN, "Firebase failure", null, null, code)

private suspend fun HttpClient.login() =
    post(AuthUrls.LOGIN) {
        contentType(ContentType.Application.Json)
        setBody("""{"idToken":"valid-token"}""")
    }

private fun HttpResponse.clearsCookie(): Boolean =
    headers.getAll(HttpHeaders.SetCookie).orEmpty().any { "01 Jan 1970" in it }

private suspend fun HttpResponse.session(): UserSession {
    status shouldBe HttpStatusCode.OK
    return Json.decodeFromString(bodyAsText())
}
