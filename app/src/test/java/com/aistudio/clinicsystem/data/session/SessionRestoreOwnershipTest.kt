package com.aistudio.clinicsystem.data.session

import android.content.Context
import com.aistudio.clinicsystem.data.api.MobileApiService
import com.aistudio.clinicsystem.data.api.UserProfileResponse
import com.aistudio.clinicsystem.data.db.ClinicDatabase
import com.aistudio.clinicsystem.data.db.UserDao
import com.aistudio.clinicsystem.data.db.UserEntity
import com.aistudio.clinicsystem.data.repository.AuthRepository
import com.aistudio.clinicsystem.utils.SessionManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import java.util.concurrent.atomic.AtomicInteger

/** Real session and profile verification; only storage, Room and HTTP are fakes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SessionRestoreOwnershipTest {
    private val userA = UserEntity(id = 11, phone = "synthetic-a", fullName = "Synthetic A", role = "Doctor")
    private val userB = UserEntity(id = 22, phone = "synthetic-b", fullName = "Synthetic B", role = "Doctor")

    private fun successfulProfileA(): Response<UserProfileResponse> =
        Response.success(
            UserProfileResponse(
                id = userA.id,
                phone = userA.phone,
                fullName = userA.fullName,
                role = userA.role,
            ),
        )

    private fun rejectedProfileA(): Response<UserProfileResponse> =
        Response.error(403, """{"detail":"synthetic rejection"}""".toResponseBody())

    @Test
    fun `late restored A profile cannot replace user B after logout and login`() =
        exercise(successfulProfileA(), switchUser = true) { repository, storage ->
            assertEquals(userB, (repository.sessionState.value as? SessionState.Authenticated)?.user)
            assertEquals("synthetic-b-access", repository.accessToken)
            assertEquals("synthetic-b-refresh", repository.refreshToken)
            assertEquals(userB.phone, repository.phone)
            assertEquals(1, storage.clearCalls.get()) // Explicit logout only.
        }

    @Test
    fun `late rejected A profile cannot clear user B after logout and login`() =
        exercise(rejectedProfileA(), switchUser = true) { repository, storage ->
            assertEquals(userB, (repository.sessionState.value as? SessionState.Authenticated)?.user)
            assertEquals("synthetic-b-access", repository.accessToken)
            assertEquals("synthetic-b-refresh", repository.refreshToken)
            assertEquals(userB.phone, repository.phone)
            assertEquals(1, storage.clearCalls.get()) // No extra logout or invalidation.
        }

    @Test
    fun `current restore success keeps authenticated A`() =
        exercise(successfulProfileA(), switchUser = false) { repository, storage ->
            assertEquals(userA, (repository.sessionState.value as? SessionState.Authenticated)?.user)
            assertEquals("synthetic-a-access", repository.accessToken)
            assertEquals(0, storage.clearCalls.get())
        }

    @Test
    fun `current restore rejection still expires and clears the session`() =
        exercise(rejectedProfileA(), switchUser = false) { repository, storage ->
            assertEquals(SessionState.SessionExpired, repository.sessionState.value)
            assertNull(repository.accessToken)
            assertNull(repository.refreshToken)
            assertEquals(false, storage.isLoggedIn())
        }

    private fun exercise(
        reply: Response<UserProfileResponse>,
        switchUser: Boolean,
        afterRestore: (SessionRepository, MemorySession) -> Unit,
    ) = runBlocking {
        val storage = MemorySession(userA)
        val context = mockk<Context>()
        val dao = mockk<UserDao>(relaxed = true)
        val database = mockk<ClinicDatabase>()
        every { database.userDao() } returns dao
        coEvery { dao.getUserByPhone(userA.phone) } returns userA
        coEvery { dao.updateUser(any()) } returns Unit

        val profileEntered = CompletableDeferred<Unit>()
        val releaseProfile = CompletableDeferred<Response<UserProfileResponse>>()
        val api = mockk<MobileApiService>()
        coEvery { api.getProfile() } coAnswers {
            profileEntered.complete(Unit)
            releaseProfile.await()
        }
        val repository = SessionRepository(context, storage, database)
        val auth = AuthRepository(context, database, api, repository)

        // The real repository owns a private application-lifetime IO scope.
        // Join its actual restore child after releasing the mock rather than
        // sleeping or asserting before its result/error handlers have run.
        val scopeField = SessionRepository::class.java.getDeclaredField("scope").apply { isAccessible = true }
        val scope = scopeField.get(repository) as CoroutineScope
        val parent = requireNotNull(scope.coroutineContext[Job])
        try {
            repository.restoreSession(auth)
            withTimeout(5_000) { profileEntered.await() }
            val restoreJob = parent.children.single()
            assertEquals(userA, (repository.sessionState.value as? SessionState.Authenticated)?.user)
            assertEquals("synthetic-a-access", repository.accessToken)

            if (switchUser) {
                repository.clearSession()
                assertEquals(SessionState.Unauthenticated, repository.sessionState.value)
                repository.onLoginSuccess("synthetic-b-access", "synthetic-b-refresh", userB)
                assertEquals(userB, (repository.sessionState.value as? SessionState.Authenticated)?.user)
                assertEquals(userB.phone, repository.phone)
                assertEquals(1, storage.clearCalls.get())
            }

            releaseProfile.complete(reply)
            withTimeout(5_000) { restoreJob.join() }
            afterRestore(repository, storage)
        } finally {
            releaseProfile.cancel()
            parent.cancelAndJoin()
        }
    }

    private class MemorySession(user: UserEntity) : SessionManager {
        @Volatile
        private var access: String? = "synthetic-a-access"

        @Volatile
        private var refresh: String? = "synthetic-a-refresh"

        @Volatile
        private var phone: String? = user.phone

        @Volatile
        private var role: String? = user.role

        val clearCalls = AtomicInteger()

        override fun saveSession(
            token: String,
            phone: String,
            role: String,
        ) {
            access = token
            this.phone = phone
            this.role = role
        }

        override fun setTokens(
            accessToken: String,
            refreshToken: String,
        ) {
            access = accessToken
            refresh = refreshToken
        }

        override fun getToken(): String? = access

        override fun getRefreshToken(): String? = refresh

        override fun getPhone(): String? = phone

        override fun getRole(): String? = role

        override fun clearSession() {
            clearCalls.incrementAndGet()
            access = null
            refresh = null
            phone = null
            role = null
        }

        override fun isLoggedIn(): Boolean = access != null
    }
}
