package dev.alfianriv.macdesk

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Smoke test: the home screen must come up without crashing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LaunchTest {
    @Test fun homeScreenOpens() {
        Robolectric.buildActivity(MainActivity::class.java).setup()
    }
}
