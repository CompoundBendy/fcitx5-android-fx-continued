/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/**
 * Settings activity for the built-in in-process Volcengine / Doubao cloud ASR provider.
 */
class DoubaoVoiceSettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.doubao_voice_settings_title)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(android.R.id.content, SettingsFragment())
                .commit()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.sharedPreferencesName = "doubao_voice_prefs"
            preferenceManager.sharedPreferencesMode = Context.MODE_PRIVATE

            val ctx = requireContext()
            val screen = preferenceManager.createPreferenceScreen(ctx)

            val authMode = ListPreference(ctx).apply {
                key = DoubaoVoicePrefs.KEY_AUTH_MODE
                title = getString(R.string.doubao_auth_mode_title)
                entries = arrayOf(
                    getString(R.string.doubao_auth_mode_api_key),
                    getString(R.string.doubao_auth_mode_legacy),
                )
                entryValues = arrayOf(
                    DoubaoVoicePrefs.AUTH_MODE_API_KEY,
                    DoubaoVoicePrefs.AUTH_MODE_LEGACY,
                )
                setDefaultValue(DoubaoVoicePrefs.AUTH_MODE_API_KEY)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            }

            val apiKey = secretPref(DoubaoVoicePrefs.KEY_API_KEY, R.string.doubao_api_key_title)
            val appKey = EditTextPreference(ctx).apply {
                key = DoubaoVoicePrefs.KEY_APP_KEY
                title = getString(R.string.doubao_app_key_title)
                summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            }
            val accessKey = secretPref(DoubaoVoicePrefs.KEY_ACCESS_KEY, R.string.doubao_access_key_title)

            val resourceId = EditTextPreference(ctx).apply {
                key = DoubaoVoicePrefs.KEY_RESOURCE_ID
                title = getString(R.string.doubao_resource_id_title)
                dialogMessage = getString(R.string.doubao_resource_id_hint)
                setDefaultValue(DoubaoVoicePrefs.DEFAULT_RESOURCE_ID)
                summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            }

            val endpointMode = ListPreference(ctx).apply {
                key = DoubaoVoicePrefs.KEY_ENDPOINT_MODE
                title = getString(R.string.doubao_endpoint_mode_title)
                entries = arrayOf(
                    getString(R.string.doubao_endpoint_streaming),
                    getString(R.string.doubao_endpoint_async),
                )
                entryValues = arrayOf(
                    DoubaoVoicePrefs.ENDPOINT_STREAMING,
                    DoubaoVoicePrefs.ENDPOINT_ASYNC,
                )
                setDefaultValue(DoubaoVoicePrefs.ENDPOINT_STREAMING)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            }

            val enablePunc = SwitchPreferenceCompat(ctx).apply {
                key = DoubaoVoicePrefs.KEY_ENABLE_PUNC
                title = getString(R.string.doubao_enable_punc_title)
                setDefaultValue(true)
                isIconSpaceReserved = false
            }
            val enableItn = SwitchPreferenceCompat(ctx).apply {
                key = DoubaoVoicePrefs.KEY_ENABLE_ITN
                title = getString(R.string.doubao_enable_itn_title)
                setDefaultValue(true)
                isIconSpaceReserved = false
            }
            val enableDdc = SwitchPreferenceCompat(ctx).apply {
                key = DoubaoVoicePrefs.KEY_ENABLE_DDC
                title = getString(R.string.doubao_enable_ddc_title)
                setDefaultValue(false)
                isIconSpaceReserved = false
            }

            val useNow = Preference(ctx).apply {
                key = "doubao_use_as_default"
                title = getString(R.string.doubao_use_now_title)
                summary = getString(R.string.doubao_use_now_summary)
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    val kbd = AppPrefs.getInstance().keyboard
                    kbd.showVoiceInputButton.setValue(true)
                    kbd.preferredVoiceInput.setValue(DoubaoCloudVoiceProvider.PROVIDER_ID)
                    kbd.spaceKeyLongPressBehavior.setValue(
                        org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior.HoldToTalk
                    )
                    Toast.makeText(ctx, R.string.doubao_use_now_done, Toast.LENGTH_SHORT).show()
                    true
                }
            }

            val testConn = Preference(ctx).apply {
                key = "doubao_test_connection"
                title = getString(R.string.doubao_test_title)
                summary = getString(R.string.doubao_test_summary)
                isIconSpaceReserved = false
                setOnPreferenceClickListener { pref ->
                    pref.summary = getString(R.string.doubao_test_running)
                    pref.isEnabled = false
                    viewLifecycleOwner.lifecycleScope.launch {
                        val res = withContext(Dispatchers.IO) {
                            DoubaoCloudVoiceProvider.testConnection(ctx)
                        }
                        pref.isEnabled = true
                        val msg = res.getOrElse { it.message ?: "连接失败" }
                        pref.summary = msg
                        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                    }
                    true
                }
            }

            fun updateAuthVisibility(mode: String?) {
                val legacy = mode == DoubaoVoicePrefs.AUTH_MODE_LEGACY
                apiKey.isVisible = !legacy
                appKey.isVisible = legacy
                accessKey.isVisible = legacy
            }

            authMode.setOnPreferenceChangeListener { _, newValue ->
                updateAuthVisibility(newValue as? String)
                true
            }

            listOf(
                authMode, apiKey, appKey, accessKey, resourceId,
                endpointMode, enablePunc, enableItn, enableDdc,
                testConn, useNow,
            ).forEach { screen.addPreference(it) }

            preferenceScreen = screen
            updateAuthVisibility(authMode.value ?: DoubaoVoicePrefs.AUTH_MODE_API_KEY)
        }

        private fun secretPref(key: String, titleRes: Int): EditTextPreference =
            EditTextPreference(requireContext()).apply {
                this.key = key
                title = getString(titleRes)
                isIconSpaceReserved = false
                setOnBindEditTextListener { edit ->
                    edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                summaryProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
                    val v = pref.text.orEmpty()
                    if (v.isBlank()) getString(R.string.doubao_secret_unset)
                    else "•••••• (${v.length} chars)"
                }
            }
    }
}
