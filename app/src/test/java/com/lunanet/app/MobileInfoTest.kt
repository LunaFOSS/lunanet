package com.lunanet.app

import android.app.Application
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.*

internal fun Application.installMobileRadio(lteRsrp: Int, nrRsrp: Int? = null) {
    shadowOf(packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, true)
    ShadowSubscriptionManager.setActiveDataSubscriptionId(2)
    val manager = getSystemService(TelephonyManager::class.java)
    shadowOf(manager).apply {
        setTelephonyManagerForSubscriptionId(2, manager)
        setNetworkOperatorName("Example Mobile")
        setNetworkOperator("00102")
        setSignalStrength(SignalStrengthBuilder.newBuilder().setCellSignalStrengths(buildList {
            add(CellSignalStrengthLteBuilder.newBuilder().setRsrp(lteRsrp).build())
            if (nrRsrp != null) add(CellSignalStrengthNrBuilder.newBuilder().setSsRsrp(nrRsrp).build())
        }).build())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class MobileInfoTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val mobile get() = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    @Test fun usesActiveDataSubscriptionAndShowsBothRadioReadings() {
        ShadowSubscriptionManager.setDefaultDataSubscriptionId(1)
        app.installMobileRadio(lteRsrp = -90, nrRsrp = -105)
        val caps = mobile
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        val fields = app.mobileDetails(caps).toMap()
        assertEquals("Example Mobile", fields["Carrier"])
        assertEquals("001 / 02", fields["MCC / MNC"])
        assertEquals("No", fields["Roaming"])
        assertEquals("-90 dBm", fields["LTE signal"])
        assertEquals("-105 dBm", fields["5G NR signal"])
    }

    @Test fun missingDataSubscriptionNeverUsesTheOtherSim() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, true)
        ShadowSubscriptionManager.setDefaultDataSubscriptionId(1)
        ShadowSubscriptionManager.setActiveDataSubscriptionId(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val manager = app.getSystemService(TelephonyManager::class.java)
        shadowOf(manager).setTelephonyManagerForSubscriptionId(1, manager)
        shadowOf(manager).setNetworkOperatorName("Other SIM")
        val caps = mobile
        shadowOf(caps).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        assertEquals(listOf("Roaming" to "Yes"), app.mobileDetails(caps))
    }
}
