package dev.motonavhud.app

import dev.motonavhud.core.NavState
import dev.motonavhud.core.PlaceKind
import dev.motonavhud.core.QuickPlace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLogicTest {
    private fun auto(
        running: Boolean = false, autoOn: Boolean = true, listener: Boolean = true, connected: Boolean = true,
        btPerm: Boolean = true, btOn: Boolean = true, suppressed: Boolean = false,
    ) = autoStartStatus(running, autoOn, listener, connected, btPerm, btOn, suppressed)

    @Test
    fun autoStartOnlyReadyWhenNothingBlocks() {
        assertEquals(AutoStartStatus.READY, auto())
        assertEquals(AutoStartStatus.RUNNING, auto(running = true, suppressed = true))
        assertEquals(AutoStartStatus.SUPPRESSED, auto(suppressed = true))
        assertEquals(AutoStartStatus.BT_OFF, auto(btOn = false))
        assertEquals(AutoStartStatus.NO_BT_PERMISSION, auto(btPerm = false, btOn = false))
        assertEquals(AutoStartStatus.NO_LISTENER, auto(listener = false))
        assertEquals(AutoStartStatus.DISABLED, auto(autoOn = false))
        assertEquals(AutoStartStatus.LISTENER_CONNECTING, auto(connected = false))
        assertEquals(AutoStartStatus.NO_LISTENER, auto(listener = false, connected = false))
    }

    @Test
    fun notifStepSeparatesGrantAppAndChannel() {
        assertEquals(NotifStep.REQUEST, notifStep(false, false, false))
        assertEquals(NotifStep.APP_BLOCKED, notifStep(true, false, false))
        assertEquals(NotifStep.CHANNEL_BLOCKED, notifStep(true, true, true))
        assertEquals(NotifStep.OK, notifStep(true, true, false))
    }

    @Test
    fun chipColumnsWrapWhenNarrow() {
        assertEquals(4, chipColumns(300, 4))
        assertEquals(4, chipColumns(210, 4))
        assertEquals(2, chipColumns(209, 4))
    }

    @Test
    fun mapsStatusDistinguishesStates() {
        assertEquals(MapsStatus.NO_LISTENER, mapsStatus(false, true, false, NavState.K_NAVIGATING))
        assertEquals(MapsStatus.CONNECTING, mapsStatus(true, false, false, NavState.K_IDLE))
        assertEquals(MapsStatus.IDLE, mapsStatus(true, true, false, NavState.K_IDLE))
        assertEquals(MapsStatus.NAVIGATING, mapsStatus(true, true, false, NavState.K_NAVIGATING))
        assertEquals(MapsStatus.REROUTING, mapsStatus(true, true, false, NavState.K_REROUTING))
        assertEquals(MapsStatus.ARRIVED, mapsStatus(true, true, false, NavState.K_ARRIVED))
        assertEquals(MapsStatus.DEMO, mapsStatus(true, true, true, NavState.K_IDLE))
    }

    @Test
    fun subscriberWithMtuWarningIsDeliveryProblem() {
        assertEquals(WatchStatus.DELIVERY_PROBLEM, watchStatus(true, true, true, 1, BleState.CONNECTED, WarnCode.MTU_TOO_SMALL))
        assertEquals(WatchStatus.CONNECTED, watchStatus(true, true, true, 1, BleState.CONNECTED, WarnCode.NONE))
        assertEquals(WatchStatus.NO_PERMISSION, watchStatus(false, true, true, 1, BleState.CONNECTED, WarnCode.NONE))
    }

    @Test
    fun watchStatusFromBleState() {
        assertEquals(WatchStatus.OFF, watchStatus(true, true, false, 0, BleState.STOPPED, WarnCode.NONE))
        assertEquals(WatchStatus.WAITING, watchStatus(true, true, true, 0, BleState.ADVERTISING, WarnCode.NONE))
        assertEquals(WatchStatus.WAITING_SAVER, watchStatus(true, true, true, 0, BleState.ADVERTISING_SAVER, WarnCode.NONE))
        assertEquals(WatchStatus.BT_OFF, watchStatus(true, false, false, 0, BleState.BT_OFF, WarnCode.NONE))
        // Bluetooth đã bật lại sau khi service dừng: không còn báo Bluetooth tắt
        assertEquals(WatchStatus.OFF, watchStatus(true, true, false, 0, BleState.BT_OFF, WarnCode.NONE))
        assertEquals(WatchStatus.BT_OFF, watchStatus(true, true, true, 0, BleState.BT_OFF, WarnCode.NONE))
        assertEquals(WatchStatus.ERROR, watchStatus(true, true, false, 0, BleState.ERROR_STOPPED, WarnCode.NONE))
        assertEquals(WatchStatus.RETRYING, watchStatus(true, true, true, 0, BleState.ERROR_RETRY, WarnCode.NONE))
    }

    @Test
    fun pulseOnlyWhileWaiting() {
        assertTrue(isWaitingForWatch(WatchStatus.WAITING))
        assertTrue(isWaitingForWatch(WatchStatus.STARTING))
        assertFalse(isWaitingForWatch(WatchStatus.CONNECTED))
        assertFalse(isWaitingForWatch(WatchStatus.OFF))
    }

    @Test
    fun permissionMemory() {
        // Lần đầu đóng hộp thoại: mơ hồ, chưa vĩnh viễn nhưng đã từng bị từ chối (hiện lối mở cài đặt)
        val dismissed = permAfterResult(PermMemory(), granted = false, rationaleBefore = false, rationaleNow = false)
        assertEquals(PermMemory(deniedOnce = true, permanent = false), dismissed)
        // Lần đầu từ chối rõ ràng: có rationale
        val first = permAfterResult(PermMemory(), granted = false, rationaleBefore = false, rationaleNow = true)
        assertEquals(PermMemory(deniedOnce = true, permanent = false), first)
        // Lần hai từ chối: trước có rationale, sau hết
        val second = permAfterResult(first, granted = false, rationaleBefore = true, rationaleNow = false)
        assertEquals(PermMemory(deniedOnce = true, permanent = true), second)
        // Cấp quyền xóa trạng thái
        assertEquals(PermMemory(), permAfterResult(second, granted = true, rationaleBefore = false, rationaleNow = false))
    }

    @Test
    fun homeModeFollowsRunningAndState() {
        assertEquals(HomeMode.SETUP, homeMode(true, false, NavState.K_IDLE))
        assertEquals(HomeMode.IDLE, homeMode(false, false, NavState.K_NAVIGATING))
        assertEquals(HomeMode.IDLE, homeMode(true, true, NavState.K_IDLE))
        assertEquals(HomeMode.NAVIGATING, homeMode(false, true, NavState.K_NAVIGATING))
        assertEquals(HomeMode.REROUTING, homeMode(true, true, NavState.K_REROUTING))
        assertEquals(HomeMode.ARRIVED, homeMode(false, true, NavState.K_ARRIVED))
    }

    @Test
    fun dockModePriority() {
        assertEquals(DockMode.DEMO, dockMode(true, true, true))
        assertEquals(DockMode.RUNNING, dockMode(true, true, false))
        assertEquals(DockMode.SETUP, dockMode(true, false, false))
        assertEquals(DockMode.IDLE, dockMode(false, false, false))
    }

    @Test
    fun setupStepsLeftCountsPending() {
        assertEquals(2, setupStepsLeft(true, true, false, false))
        assertEquals(0, setupStepsLeft(true, true, true, true))
    }

    @Test
    fun maskTokenHidesAllButLastFour() {
        assertEquals("\u2022\u2022\u2022\u2022 7F2A", maskToken("MOTO7F2A"))
        assertEquals("\u2022\u2022\u2022", maskToken("abc"))
        assertEquals("\u2022\u2022\u2022\u2022", maskToken("abcd"))
    }

    @Test
    fun quickSlotsAlwaysThreeInOrder() {
        val home = QuickPlace("h", "Nhà", "a", null, null, PlaceKind.HOME)
        val other = QuickPlace("o", "Gym", "b", null, null, PlaceKind.OTHER)
        val slots = quickSlots(listOf(other, home))
        assertEquals(listOf(PlaceKind.HOME, PlaceKind.WORK, PlaceKind.OTHER), slots.map { it.kind })
        assertEquals(home, slots[0].place)
        assertEquals(null, slots[1].place)
        assertEquals(other, slots[2].place)
        assertEquals(3, quickSlots(emptyList()).size)
    }

    @Test
    fun linkStateFollowsSubscribersAndProto() {
        assertEquals(LinkState.CONNECTED_V2, linkState(true, 1, BleState.CONNECTED, "v2"))
        assertEquals(LinkState.CONNECTED_V1, linkState(true, 1, BleState.CONNECTED, ""))
        assertEquals(LinkState.ADVERTISING, linkState(true, 0, BleState.ADVERTISING, "v2"))
        assertEquals(LinkState.IDLE, linkState(false, 1, BleState.CONNECTED, "v2"))
        assertEquals(LinkState.IDLE, linkState(true, 0, BleState.ERROR_RETRY, ""))
    }

    @Test
    fun frameAge() {
        assertEquals(-1L, frameAgeMs(0L, 5000L))
        assertEquals(1500L, frameAgeMs(3500L, 5000L))
        assertEquals(0L, frameAgeMs(6000L, 5000L))
    }

    @Test
    fun wizardCurrentSkipsDoneAndSkipped() {
        assertEquals(0, wizardCurrent(listOf(false, false, false, false, false), emptySet()))
        assertEquals(2, wizardCurrent(listOf(true, true, false, false, false), emptySet()))
        assertEquals(3, wizardCurrent(listOf(true, true, false, false, false), setOf(2)))
        assertEquals(WIZARD_STEPS, wizardCurrent(listOf(true, true, true, true, true), emptySet()))
        assertEquals(WIZARD_STEPS, wizardCurrent(listOf(true, false, true, true, true), setOf(1)))
    }

    @Test
    fun onboardingShowsOnlyOnceAndOnlyWhenSomethingMissing() {
        assertTrue(onboardingAutoShow(false, true, true, true, false))
        assertTrue(onboardingAutoShow(false, false, true, true, true))
        assertFalse(onboardingAutoShow(true, false, false, false, false))
        assertFalse(onboardingAutoShow(false, true, true, true, true))
    }

    @Test
    fun watchAppStateComparesInstalledWithBundled() {
        assertEquals(WatchAppState.NONE, watchAppState(0L, 13L))
        assertEquals(WatchAppState.UP_TO_DATE, watchAppState(13L, 13L))
        assertEquals(WatchAppState.UPDATE, watchAppState(12L, 13L))
        assertEquals(WatchAppState.UP_TO_DATE, watchAppState(14L, 13L))
        assertEquals(WatchAppState.UP_TO_DATE, watchAppState(12L, 0L))
    }
}
