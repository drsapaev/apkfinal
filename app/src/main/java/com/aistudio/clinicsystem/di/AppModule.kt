package com.aistudio.clinicsystem.di

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import com.aistudio.clinicsystem.data.api.ApiService
import com.aistudio.clinicsystem.data.api.MobileApiService
import com.aistudio.clinicsystem.data.db.ClinicDatabase
import com.aistudio.clinicsystem.data.db.Migrations
import com.aistudio.clinicsystem.data.db.SyncLogDao
import com.aistudio.clinicsystem.data.realtime.RealtimeManager
import com.aistudio.clinicsystem.data.repository.AuthRepository
import com.aistudio.clinicsystem.data.repository.ClinicRepository
import com.aistudio.clinicsystem.data.session.SessionRepository
import com.aistudio.clinicsystem.utils.SessionManager
import com.aistudio.clinicsystem.utils.SessionManagerImpl
import com.aistudio.clinicsystem.utils.TokenManager
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import timber.log.Timber
import javax.inject.Singleton

/**
 * Stage 2.6: Main Hilt module.
 *
 * Provides:
 *   - [SessionManager] (delegates to [TokenManager] → EncryptedSharedPreferences)
 *   - [ClinicDatabase] (SQLCipher-encrypted Room DB)
 *   - [SyncLogDao] (for NetworkMonitor injection)
 *   - [ClinicRepository] and [AuthRepository] (singleton — fixes H-6, PERF-2)
 *   - [SessionRepository] (singleton — closes M-5)
 *   - [ApiService] / [MobileApiService] (delegated to ApiClient)
 *
 * [RealtimeManager] is `@Inject constructor` + `@Singleton` on the class —
 * no `@Provides` needed.
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    fun provideSessionManager(
        @ApplicationContext context: Context,
    ): SessionManager = SessionManagerImpl(context.applicationContext)

    @Provides
    @Singleton
    fun provideClinicDatabase(
        @ApplicationContext context: Context,
    ): ClinicDatabase {
        try {
            System.loadLibrary("sqlcipher")
        } catch (e: Throwable) {
            // UnsatisfiedLinkError is an Error, not an Exception — fail closed
            // via the passphrase guard below if encrypted storage is unavailable.
            Timber.e(e, "Failed to load sqlcipher library")
        }

        // E1.6: refuse to open the database with a null passphrase so PHI is
        // never silently stored unencrypted.
        val passphrase =
            TokenManager.getOrCreateDatabaseKey(context)
                ?: throw IllegalStateException(
                    "EncryptedSharedPreferences unavailable — refusing to open " +
                        "SQLCipher database with null passphrase. " +
                        "User must be prompted to re-authenticate.",
                )
        val factory = SupportOpenHelperFactory(passphrase)
        return Room
            .databaseBuilder(
                context.applicationContext,
                ClinicDatabase::class.java,
                "clinic_database",
            ).openHelperFactory(factory)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(*Migrations.ALL)
            .build()
    }

    @Provides
    fun provideSyncLogDao(db: ClinicDatabase): SyncLogDao = db.syncLogDao()

    @Provides
    @Singleton
    fun provideClinicRepository(
        database: ClinicDatabase,
        apiService: ApiService,
        mobileApiService: MobileApiService,
        moshi: com.squareup.moshi.Moshi,
    ): ClinicRepository =
        ClinicRepository(
            database = database,
            mobileApiService = mobileApiService,
            legacyApiService = apiService,
            moshi = moshi,
        )

    @Provides
    @Singleton
    fun provideAuthRepository(
        @ApplicationContext context: Context,
        database: ClinicDatabase,
        mobileApiService: MobileApiService,
        sessionRepository: SessionRepository,
    ): AuthRepository =
        AuthRepository(
            context = context,
            database = database,
            mobileApiService = mobileApiService,
            sessionRepository = sessionRepository,
        )

    @Provides
    @Singleton
    fun provideApiService(apiClient: com.aistudio.clinicsystem.data.api.ApiClient): ApiService = apiClient.service

    @Provides
    @Singleton
    fun provideMobileApiService(apiClient: com.aistudio.clinicsystem.data.api.ApiClient): MobileApiService = apiClient.mobileService
}

/**
 * BUILD-FIX: the auth use cases (LoginUseCase, Verify2FAUseCase, …) inject
 * the domain [AuthRepositoryInterface], while some ViewModels inject the
 * concrete [AuthRepository]. Dagger needs the interface bound to the
 * implementation or the SingletonComponent fails to compile.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryBindingsModule {
    @Binds
    @Singleton
    abstract fun bindAuthRepository(impl: AuthRepository): com.aistudio.clinicsystem.domain.repository.AuthRepositoryInterface
}
