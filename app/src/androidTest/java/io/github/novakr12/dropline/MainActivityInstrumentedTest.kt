package io.github.novakr12.dropline

import android.content.Context
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** On-device smoke tests for [MainActivity]. */
@RunWith(AndroidJUnit4::class)
class MainActivityInstrumentedTest {

    @Test
    fun appContextReportsDroplinePackageName() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(context.packageName.startsWith("io.github.novakr12.dropline"))
    }

    @Test
    fun bottomNavIsDisplayedAndPairTabOpens() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.navDevices)).check(matches(isDisplayed()))
            onView(withId(R.id.navActivity)).check(matches(isDisplayed()))
            onView(withId(R.id.navPair)).check(matches(isDisplayed()))

            onView(withId(R.id.navPair)).perform(click())

            onView(withId(R.id.tabPair)).check(matches(isDisplayed()))

            scenario.onActivity { activity ->
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tabPair).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.tabDevices).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.tabActivity).visibility)
            }
        }
    }
}
