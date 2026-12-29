package com.eddyizm.tempus.navigation

import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions

class NavigationHelperSystemBarsTest {

    @Test
    fun portraitShowsBothSystemBarsRegardlessOfLandscapePref() {
        for (keepNavBar in listOf(false, true)) {
            val controller = mock(WindowInsetsControllerCompat::class.java)

            NavigationHelper.applySystemBarsVisibility(controller, true, keepNavBar)

            verify(controller).show(WindowInsetsCompat.Type.navigationBars())
            verify(controller).show(WindowInsetsCompat.Type.statusBars())
            verify(controller).setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_DEFAULT)
            verifyNoMoreInteractions(controller)
        }
    }

    @Test
    fun landscapeWithPrefOffHidesBothSystemBars() {
        val controller = mock(WindowInsetsControllerCompat::class.java)

        NavigationHelper.applySystemBarsVisibility(controller, false, false)

        verify(controller).hide(WindowInsetsCompat.Type.navigationBars())
        verify(controller).hide(WindowInsetsCompat.Type.statusBars())
        verify(controller).setSystemBarsBehavior(
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        )
        verifyNoMoreInteractions(controller)
    }

    @Test
    fun landscapeWithPrefOnShowsNavigationBarAndHidesStatusBar() {
        val controller = mock(WindowInsetsControllerCompat::class.java)

        NavigationHelper.applySystemBarsVisibility(controller, false, true)

        verify(controller).show(WindowInsetsCompat.Type.navigationBars())
        verify(controller).hide(WindowInsetsCompat.Type.statusBars())
        verify(controller).setSystemBarsBehavior(
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        )
        verifyNoMoreInteractions(controller)
    }
}
