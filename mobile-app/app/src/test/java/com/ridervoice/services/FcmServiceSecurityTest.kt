package com.ridervoice.services

import android.app.Application
import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class FcmServiceSecurityTest {

    @Test
    fun fcmService_manifestDeclaration_isNotExported() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val component = ComponentName(context, FcmService::class.java)
        val serviceInfo = context.packageManager.getServiceInfo(component, 0)
        assertFalse("FcmService must declare android:exported=\"false\"", serviceInfo.exported)
    }
}
