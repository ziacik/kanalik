package sk.ziacik.androidtvplayer

import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOnPolicyTest {
    @Test
    fun `active playback and buffering keep the screen on`() {
        assertTrue(shouldKeepScreenOn(true, true, Player.STATE_READY))
        assertTrue(shouldKeepScreenOn(true, true, Player.STATE_BUFFERING))
    }

    @Test
    fun `paused stopped ended or background playback allows ambient mode`() {
        for (state in listOf(Player.STATE_READY, Player.STATE_BUFFERING, Player.STATE_IDLE, Player.STATE_ENDED)) {
            assertFalse(shouldKeepScreenOn(true, false, state))
            assertFalse(shouldKeepScreenOn(false, true, state))
        }
        assertFalse(shouldKeepScreenOn(true, true, Player.STATE_IDLE))
        assertFalse(shouldKeepScreenOn(true, true, Player.STATE_ENDED))
    }
}
