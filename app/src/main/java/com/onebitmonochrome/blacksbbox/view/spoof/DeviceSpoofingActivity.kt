package com.onebitmonochrome.blacksbbox.view.spoof

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import java.security.SecureRandom
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivityDeviceSpoofingBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager
import top.niunaijun.blackbox.fake.device.DeviceSpoofProfile
import top.niunaijun.blackbox.core.tor.TorManager
import top.niunaijun.blackbox.fake.device.NetworkSpoofManager
import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.URL
import java.util.TimeZone

class DeviceSpoofingActivity : BaseActivity() {

    private val viewBinding: ActivityDeviceSpoofingBinding by inflate()
    private val torStatusHandler = Handler(Looper.getMainLooper())
    private val torStatusPoll = object : Runnable {
        override fun run() {
            updateTorStatus()
            torStatusHandler.postDelayed(this, 2000)
        }
    }
    private var selectedCountryPreset = "us"
    private val countryPresetCodes = listOf("us", "gb", "de", "fr", "ca", "au", "jp", "ae", "custom")
    // Must match @array/net_spoofing_timezones; index 0 = real timezone.
    private val timezoneIds = listOf(
            "", "Europe/London", "Europe/Berlin", "Europe/Paris",
            "America/New_York", "America/Chicago", "America/Denver",
            "America/Los_Angeles", "America/Toronto", "Australia/Sydney",
            "Asia/Tokyo", "Asia/Dubai", "Asia/Singapore", "UTC"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(viewBinding.root)
        initToolbar(viewBinding.toolbarLayout.toolbar, R.string.device_spoofing, true)
        bindCurrentProfile()
        initActions()
    }

    private fun bindCurrentProfile() {
        fillFields(DeviceSpoofManager.getProfile(currentUserID()))
        fillNetworkFields(NetworkSpoofManager.getProfile(currentUserID()))
    }

    private fun fillNetworkFields(profile: NetworkSpoofManager.Profile) {
        viewBinding.ipSpoofingSwitch.isChecked = profile.ipSpoofEnabled
        viewBinding.fakeIpEdit.setText(profile.fakeIp)
        viewBinding.gatewayEdit.setText(profile.gateway)
        viewBinding.dnsEdit.setText(profile.dns)
        viewBinding.networkTypeSpinner.setSelection(profile.networkType.coerceIn(0, 3))
        viewBinding.proxySwitch.isChecked = profile.proxyEnabled
        viewBinding.proxyTypeSpinner.setSelection(
                if (profile.proxyType == NetworkSpoofManager.PROXY_HTTP) 1 else 0)
        viewBinding.proxyHostEdit.setText(profile.proxyHost)
        viewBinding.proxyPortEdit.setText(profile.proxyPort.toString())
        viewBinding.proxyUserEdit.setText(profile.proxyUser)
        viewBinding.proxyPassEdit.setText(profile.proxyPass)
        viewBinding.proxyBypassSwitch.isChecked = profile.proxyBypassLocal
        viewBinding.proxyFailClosedSwitch.isChecked = profile.proxyFailClosed
        val tzIndex = timezoneIds.indexOf(profile.timezone)
        if (tzIndex >= 0) {
            viewBinding.timezoneSpinner.setSelection(tzIndex)
            viewBinding.timezoneEdit.setText("")
        } else {
            viewBinding.timezoneSpinner.setSelection(0)
            viewBinding.timezoneEdit.setText(profile.timezone)
        }
        viewBinding.localeEdit.setText(profile.locale)
        viewBinding.torSwitch.isChecked = profile.torEnabled
        viewBinding.torExitCountryEdit.setText(profile.torExitCountry)
        updateTorStatus()
    }

    private fun updateTorStatus() {
        val status = TorManager.getStatus()
        viewBinding.torStatus.text = when (status.state) {
            TorManager.State.OFF -> getString(R.string.tor_status_off)
            TorManager.State.STARTING ->
                getString(R.string.tor_status_starting, status.bootstrapPercent)
            TorManager.State.ON ->
                getString(R.string.tor_status_on, TorManager.SOCKS_PORT)
            TorManager.State.ERROR ->
                getString(R.string.tor_status_error, status.error)
        }
    }

    /** Saves Tor toggle + exit country; returns false (and toasts) if invalid. */
    private fun saveTorSettings(): Boolean {
        val country = viewBinding.torExitCountryEdit.text?.toString().orEmpty().trim()
        if (!TorManager.isValidExitCountry(country)) {
            toast(R.string.tor_invalid_country)
            return false
        }
        TorManager.setSettings(viewBinding.torSwitch.isChecked, country)
        updateTorStatus()
        return true
    }

    private fun testTor() {
        if (!saveTorSettings()) return
        if (!viewBinding.torSwitch.isChecked) {
            toast(R.string.tor_status_off)
            return
        }
        viewBinding.torTestResult.text = getString(R.string.tor_testing)
        viewBinding.testTorButton.isEnabled = false
        Thread {
            val result = try {
                getString(R.string.tor_test_ok, TorManager.fetchExitIp())
            } catch (e: Exception) {
                getString(R.string.tor_test_failed, e.message ?: e.javaClass.simpleName)
            }
            runOnUiThread {
                viewBinding.torTestResult.text = result
                viewBinding.testTorButton.isEnabled = true
                updateTorStatus()
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        torStatusHandler.post(torStatusPoll)
    }

    override fun onPause() {
        torStatusHandler.removeCallbacks(torStatusPoll)
        super.onPause()
    }

    /** Reads + validates network fields; toasts and returns null on error. */
    private fun readNetworkProfile(): NetworkSpoofManager.Profile? {
        val fakeIp = viewBinding.fakeIpEdit.text?.toString().orEmpty().trim()
        val gateway = viewBinding.gatewayEdit.text?.toString().orEmpty().trim()
        val dns = viewBinding.dnsEdit.text?.toString().orEmpty().trim()
        if (viewBinding.ipSpoofingSwitch.isChecked &&
                !(NetworkSpoofManager.isValidIpv4(fakeIp) &&
                        NetworkSpoofManager.isValidIpv4(gateway) &&
                        NetworkSpoofManager.isValidIpv4(dns))) {
            toast(R.string.net_spoofing_invalid_ip)
            return null
        }
        val proxyHost = viewBinding.proxyHostEdit.text?.toString().orEmpty().trim()
        val proxyPort = viewBinding.proxyPortEdit.text?.toString().orEmpty().trim().toIntOrNull() ?: 0
        if (viewBinding.proxySwitch.isChecked &&
                (proxyHost.isBlank() || proxyPort !in 1..65535)) {
            toast(R.string.net_spoofing_invalid_proxy)
            return null
        }
        val customTimezone = viewBinding.timezoneEdit.text?.toString().orEmpty().trim()
        val timezone = if (customTimezone.isNotEmpty()) customTimezone
                else timezoneIds[viewBinding.timezoneSpinner.selectedItemPosition]
        if (timezone.isNotEmpty() && TimeZone.getTimeZone(timezone).id != timezone) {
            toast(R.string.net_spoofing_invalid_timezone)
            return null
        }
        return NetworkSpoofManager.newProfile(
                viewBinding.ipSpoofingSwitch.isChecked,
                fakeIp, gateway, dns,
                viewBinding.networkTypeSpinner.selectedItemPosition,
                viewBinding.proxySwitch.isChecked,
                if (viewBinding.proxyTypeSpinner.selectedItemPosition == 1)
                    NetworkSpoofManager.PROXY_HTTP else NetworkSpoofManager.PROXY_SOCKS5,
                proxyHost, proxyPort,
                viewBinding.proxyUserEdit.text?.toString().orEmpty().trim(),
                viewBinding.proxyPassEdit.text?.toString().orEmpty(),
                viewBinding.proxyBypassSwitch.isChecked,
                viewBinding.proxyFailClosedSwitch.isChecked,
                timezone,
                viewBinding.localeEdit.text?.toString().orEmpty().trim()
        )
    }

    private fun testProxy() {
        val profile = readNetworkProfile() ?: return
        if (!profile.hasUsableProxy()) {
            toast(R.string.net_spoofing_invalid_proxy)
            return
        }
        viewBinding.proxyTestResult.text = getString(R.string.net_spoofing_proxy_testing)
        viewBinding.testProxyButton.isEnabled = false
        Thread {
            var result: String
            try {
                if (profile.proxyUser.isNotEmpty()) {
                    Authenticator.setDefault(object : Authenticator() {
                        override fun getPasswordAuthentication() = PasswordAuthentication(
                                profile.proxyUser, profile.proxyPass.toCharArray())
                    })
                }
                val proxy = Proxy(
                        if (profile.proxyType == NetworkSpoofManager.PROXY_HTTP)
                            Proxy.Type.HTTP else Proxy.Type.SOCKS,
                        InetSocketAddress(profile.proxyHost, profile.proxyPort))
                val conn = URL("https://api.ipify.org").openConnection(proxy) as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                val ip = conn.inputStream.bufferedReader().readText().trim()
                conn.disconnect()
                result = getString(R.string.net_spoofing_proxy_test_ok, ip)
            } catch (e: Exception) {
                result = getString(R.string.net_spoofing_proxy_test_failed,
                        e.message ?: e.javaClass.simpleName)
            } finally {
                Authenticator.setDefault(null)
            }
            runOnUiThread {
                viewBinding.proxyTestResult.text = result
                viewBinding.testProxyButton.isEnabled = true
            }
        }.start()
    }

    private fun initActions() {
        viewBinding.acceptChangeButton.setOnClickListener {
            val manufacturer = viewBinding.deviceManufacturerEdit.text?.toString().orEmpty().trim()
            val model = viewBinding.deviceModelEdit.text?.toString().orEmpty().trim()
            val androidId = viewBinding.androidIdEdit.text?.toString().orEmpty().trim()

            if (manufacturer.isBlank() || model.isBlank()) {
                toast(R.string.device_spoofing_fill_required)
                return@setOnClickListener
            }
            if (!DeviceSpoofManager.isValidAndroidId(androidId)) {
                toast(R.string.device_spoofing_invalid_android_id)
                return@setOnClickListener
            }

            val simCountryIso = viewBinding.simCountryIsoEdit.text?.toString().orEmpty().trim()
            val networkCountryIso = viewBinding.networkCountryIsoEdit.text?.toString().orEmpty().trim()
            val operatorCode = viewBinding.operatorCodeEdit.text?.toString().orEmpty().trim()
            val carrierName = viewBinding.carrierNameEdit.text?.toString().orEmpty().trim()
            val imsi = viewBinding.imsiEdit.text?.toString().orEmpty().trim()
            val iccid = viewBinding.iccidEdit.text?.toString().orEmpty().trim()
            val phoneNumber = viewBinding.phoneNumberEdit.text?.toString().orEmpty().trim()

            if (viewBinding.simSpoofingSwitch.isChecked && !isValidSimConfig(
                            simCountryIso,
                            networkCountryIso,
                            operatorCode,
                            carrierName,
                            imsi,
                            iccid,
                            phoneNumber
                    )
            ) {
                toast(R.string.device_spoofing_invalid_sim_config)
                return@setOnClickListener
            }

            if (!DeviceSpoofManager.saveUserProfile(currentUserID(), manufacturer, model, androidId)) {
                toast(R.string.device_spoofing_save_failed)
                return@setOnClickListener
            }
            val simConfigSaved = DeviceSpoofManager.saveSimSpoofingProfile(
                    currentUserID(),
                    viewBinding.simSpoofingSwitch.isChecked,
                    selectedCountryPreset,
                    simCountryIso,
                    networkCountryIso,
                    operatorCode,
                    carrierName,
                    imsi,
                    iccid,
                    phoneNumber
            )
            if (!simConfigSaved) {
                toast(R.string.device_spoofing_save_failed)
                return@setOnClickListener
            }
            val networkProfile = readNetworkProfile() ?: return@setOnClickListener
            if (!saveTorSettings()) {
                return@setOnClickListener
            }
            if (!NetworkSpoofManager.saveProfile(currentUserID(), networkProfile)) {
                toast(R.string.device_spoofing_save_failed)
                return@setOnClickListener
            }
            fillFields(DeviceSpoofManager.getProfile(currentUserID()))
            fillNetworkFields(NetworkSpoofManager.getProfile(currentUserID()))
            toast(R.string.device_spoofing_saved)
        }

        viewBinding.testProxyButton.setOnClickListener { testProxy() }

        // Tor toggle applies immediately (starts/stops the Tor process);
        // guest apps still need a restart to pick up routing.
        viewBinding.torSwitch.setOnCheckedChangeListener { _, _ -> saveTorSettings() }
        viewBinding.testTorButton.setOnClickListener { testTor() }

        viewBinding.resetDefaultsButton.setOnClickListener {
            DeviceSpoofManager.resetToDefaults(currentUserID())
            bindCurrentProfile()
            toast(R.string.device_spoofing_reset)
        }

        viewBinding.samsungPresetButton.setOnClickListener {
            fillFields(DeviceSpoofManager.getSamsungPreset(currentUserID()))
            toast(R.string.device_spoofing_samsung_loaded)
        }

        viewBinding.countryPresetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val countryPreset = countryPresetCodes[position]
                if (countryPreset == selectedCountryPreset) {
                    return
                }
                selectedCountryPreset = countryPreset
                if (countryPreset != "custom") {
                    fillSimFields(DeviceSpoofManager.getCountryPreset(currentUserID(), countryPreset))
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        viewBinding.randomizeImsiButton.setOnClickListener {
            val operatorCode = viewBinding.operatorCodeEdit.text?.toString().orEmpty().trim()
            if (!operatorCode.matches(Regex("\\d{5,6}"))) {
                toast(R.string.device_spoofing_invalid_sim_config)
                return@setOnClickListener
            }
            viewBinding.imsiEdit.setText(operatorCode + randomDigits(15 - operatorCode.length))
        }

        viewBinding.randomizeIccidButton.setOnClickListener {
            val callingCode = when (viewBinding.simCountryIsoEdit.text?.toString().orEmpty().trim().lowercase()) {
                "us", "ca" -> "1"
                "gb" -> "44"
                "de" -> "49"
                "fr" -> "33"
                "au" -> "61"
                "jp" -> "81"
                "ae" -> "971"
                else -> ""
            }
            val prefix = "89$callingCode"
            viewBinding.iccidEdit.setText(prefix + randomDigits(19 - prefix.length))
        }
    }

    private fun fillFields(profile: DeviceSpoofProfile) {
        viewBinding.deviceManufacturerEdit.setText(profile.manufacturer)
        viewBinding.deviceModelEdit.setText(profile.model)
        viewBinding.androidIdEdit.setText(profile.androidId)
        fillSimFields(profile)
        selectedCountryPreset = profile.countryPreset
        val selectedPosition = countryPresetCodes.indexOf(profile.countryPreset).takeIf { it >= 0 } ?: countryPresetCodes.lastIndex
        viewBinding.countryPresetSpinner.setSelection(selectedPosition)
    }

    private fun fillSimFields(profile: DeviceSpoofProfile) {
        viewBinding.simSpoofingSwitch.isChecked = profile.simSpoofingEnabled
        viewBinding.simCountryIsoEdit.setText(profile.simCountryIso)
        viewBinding.networkCountryIsoEdit.setText(profile.networkCountryIso)
        viewBinding.operatorCodeEdit.setText(profile.operatorCode)
        viewBinding.carrierNameEdit.setText(profile.carrierName)
        viewBinding.imsiEdit.setText(profile.imsi)
        viewBinding.iccidEdit.setText(profile.iccid)
        viewBinding.phoneNumberEdit.setText(profile.phoneNumber)
    }

    private fun isValidSimConfig(
            simCountryIso: String,
            networkCountryIso: String,
            operatorCode: String,
            carrierName: String,
            imsi: String,
            iccid: String,
            phoneNumber: String
    ): Boolean {
        return simCountryIso.matches(Regex("(?i)[a-z]{2}")) &&
                networkCountryIso.matches(Regex("(?i)[a-z]{2}")) &&
                operatorCode.matches(Regex("\\d{5,6}")) &&
                carrierName.isNotBlank() &&
                imsi.matches(Regex("\\d{15}")) &&
                imsi.startsWith(operatorCode) &&
                iccid.matches(Regex("\\d{18,22}")) &&
                phoneNumber.matches(Regex("\\+?[0-9][0-9 ()-]{5,19}"))
    }

    private fun randomDigits(length: Int): String {
        val random = SecureRandom()
        return buildString(length) {
            repeat(length) {
                append(random.nextInt(10))
            }
        }
    }

    companion object {
        fun start(context: Context, userId: Int) {
            val intent = Intent(context, DeviceSpoofingActivity::class.java)
            intent.putExtra("userID", userId)
            context.startActivity(intent)
        }
    }
}
