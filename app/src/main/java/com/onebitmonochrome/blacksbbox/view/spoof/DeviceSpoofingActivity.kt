package com.onebitmonochrome.blacksbbox.view.spoof

import android.content.Context
import android.content.Intent
import android.os.Bundle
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

class DeviceSpoofingActivity : BaseActivity() {

    private val viewBinding: ActivityDeviceSpoofingBinding by inflate()
    private var selectedCountryPreset = "us"
    private val countryPresetCodes = listOf("us", "gb", "de", "fr", "ca", "au", "jp", "ae", "custom")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(viewBinding.root)
        initToolbar(viewBinding.toolbarLayout.toolbar, R.string.device_spoofing, true)
        bindCurrentProfile()
        initActions()
    }

    private fun bindCurrentProfile() {
        fillFields(DeviceSpoofManager.getProfile(currentUserID()))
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
            fillFields(DeviceSpoofManager.getProfile(currentUserID()))
            toast(R.string.device_spoofing_saved)
        }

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
