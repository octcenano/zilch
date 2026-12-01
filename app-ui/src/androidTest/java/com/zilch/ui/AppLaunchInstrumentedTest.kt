package com.zilch.ui

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Prueba instrumentada: la app ARRANCA de verdad en un Android real
 * (emulador en CI). Complementa las pruebas unitarias del protocolo:
 * valida Activity + Compose + Application.onCreate (identidad y
 * SQLCipher) sin crash.
 */
@RunWith(AndroidJUnit4::class)
class AppLaunchInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun laAppArrancaEnUnAndroidReal() {
        composeRule.waitForIdle()
        composeRule.onRoot().assertExists()
    }
}
