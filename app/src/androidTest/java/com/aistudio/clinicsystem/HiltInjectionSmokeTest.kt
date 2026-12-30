package com.aistudio.clinicsystem

import com.squareup.moshi.Moshi
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import javax.inject.Inject

/**
 * Smoke test verifying Hilt DI graph compilation and injection under
 * [HiltTestRunner] / `HiltTestApplication` with `kspAndroidTest`.
 */
@HiltAndroidTest
class HiltInjectionSmokeTest {
    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var moshi: Moshi

    @Before
    fun setUp() {
        hiltRule.inject()
    }

    @Test
    fun injectsSingletonMoshi() {
        assertNotNull(moshi)
    }
}
