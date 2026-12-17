package com.ridervoice.audio

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.ridervoice.security.SecurePreferences
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.ui.viewmodels.DeviceSetupViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AudioRoutingWp11Test {

    @Test
    fun modernRouting_acceptsWiredHeadphonesAndUsbDevice() {
        val headphones = AudioDeviceDescriptor(301, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "3.5mm Headphones")
        val usbDac = AudioDeviceDescriptor(302, AudioDeviceInfo.TYPE_USB_DEVICE, "USB-C DAC")
        val speaker = AudioDeviceDescriptor(999, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker")

        val gw1 = FakeAudioManagerGateway().apply {
            modernRoutingSupported = true
            availableDevices.addAll(listOf(headphones, speaker))
            currentCommunicationDevice = headphones
        }
        val r1 = AudioDeviceRouter(gw1, CoroutineScope(Dispatchers.Unconfined))
        r1.start()
        assertEquals(AudioDevice.WiredHeadset, r1.activeDevice.value)
        assertEquals(301, gw1.setCommunicationDeviceCalls.last().id)

        val gw2 = FakeAudioManagerGateway().apply {
            modernRoutingSupported = true
            availableDevices.addAll(listOf(usbDac, speaker))
            currentCommunicationDevice = usbDac
        }
        val r2 = AudioDeviceRouter(gw2, CoroutineScope(Dispatchers.Unconfined))
        r2.start()
        assertEquals(AudioDevice.UsbAudio, r2.activeDevice.value)
        assertEquals(302, gw2.setCommunicationDeviceCalls.last().id)
    }

    @Test
    fun legacyRouting_detectsWiredHeadsetAutomatically_andRespectsSkipBluetooth() {
        val wiredGw = object : AudioManagerGateway by FakeAudioManagerGateway() {
            override fun isModernRoutingSupported(): Boolean = false
            override fun isWiredHeadsetOn(): Boolean = true
            var scoStarts = 0
            override fun startBluetoothSco() { scoStarts++ }
        }
        val r = AudioDeviceRouter(wiredGw, CoroutineScope(Dispatchers.Unconfined))
        r.start()
        assertEquals(AudioDevice.WiredHeadset, r.activeDevice.value)
        assertEquals(0, wiredGw.scoStarts)
    }

    @Test
    fun deviceSetupViewModel_onCleared_stopsRouterWhenNoActiveRide() {
        val gw = FakeAudioManagerGateway().apply {
            modernRoutingSupported = true
            availableDevices.add(AudioDeviceDescriptor(999, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker"))
        }
        val router = AudioDeviceRouter(gw, CoroutineScope(Dispatchers.Unconfined))
        val activeRideRepo = ActiveRideRepository(
            prefs = SecurePreferences(context = null),
            api = io.mockk.mockk(relaxed = true)
        )
        val vm = DeviceSetupViewModel(router, SecurePreferences(context = null), activeRideRepo)

        assertEquals(RouterState.ACTIVE, router.routerState.value)

        // Invoke protected onCleared via reflection (no active ride)
        val clearMethod = DeviceSetupViewModel::class.java.getDeclaredMethod("onCleared")
        clearMethod.isAccessible = true
        clearMethod.invoke(vm)

        assertEquals("DeviceSetupViewModel must stop router onCleared when idle", RouterState.IDLE, router.routerState.value)
    }

    @Test
    fun hardwarePttManager_holdToTalkMode_opensOnDown_closesOnUp_andSyncsMicState() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val ptt = HardwarePTTManager(app)
        val events = mutableListOf<Boolean>()
        ptt.onMicToggleRequest = { events.add(it) }
        ptt.holdToTalkMode = true

        assertTrue(ptt.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK)))
        assertEquals(listOf(true), events)
        assertTrue(ptt.isMicOpenState())

        // Repeat ACTION_DOWN while held should not double-trigger
        assertTrue(ptt.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK, 1)))
        assertEquals(listOf(true), events)

        // ACTION_UP closes mic
        assertTrue(ptt.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK)))
        assertEquals(listOf(true, false), events)
        assertFalse(ptt.isMicOpenState())

        // External transport sync keeps toggle mode from drifting
        ptt.holdToTalkMode = false
        ptt.syncMicState(true)
        assertTrue(ptt.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE), nowMs = 5_000L))
        assertEquals(listOf(true, false, false), events)
    }
}
