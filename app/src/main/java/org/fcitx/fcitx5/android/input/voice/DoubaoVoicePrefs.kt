/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.content.SharedPreferences

/**
 * Private preferences for the built-in Volcengine / Doubao cloud streaming ASR provider.
 *
 * Stored in app-private MODE_PRIVATE SharedPreferences only (never written to external
 * storage or Rime sync directories).
 */
object DoubaoVoicePrefs {
    private const val PREF_NAME = "doubao_voice_prefs"

    const val KEY_AUTH_MODE = "auth_mode"
    const val KEY_API_KEY = "api_key"
    const val KEY_APP_KEY = "app_key"
    const val KEY_ACCESS_KEY = "access_key"
    const val KEY_RESOURCE_ID = "resource_id"
    const val KEY_ENDPOINT_MODE = "endpoint_mode"
    const val KEY_ENABLE_PUNC = "enable_punc"
    const val KEY_ENABLE_ITN = "enable_itn"
    const val KEY_ENABLE_DDC = "enable_ddc"
    const val KEY_UID = "uid"

    const val AUTH_MODE_API_KEY = "api_key"
    const val AUTH_MODE_LEGACY = "legacy"

    const val ENDPOINT_STREAMING = "bigmodel"
    const val ENDPOINT_ASYNC = "bigmodel_async"

    const val DEFAULT_RESOURCE_ID = "volc.bigasr.sauc.duration"
    const val SEED_ASR_RESOURCE_ID = "volc.seedasr.sauc.duration"

    const val WS_URL_STREAMING = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel"
    const val WS_URL_ASYNC = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async"

    data class Config(
        val authMode: String,
        val apiKey: String,
        val appKey: String,
        val accessKey: String,
        val resourceId: String,
        val endpointMode: String,
        val enablePunc: Boolean,
        val enableItn: Boolean,
        val enableDdc: Boolean,
        val uid: String,
    ) {
        val wsUrl: String
            get() = if (endpointMode == ENDPOINT_ASYNC) WS_URL_ASYNC else WS_URL_STREAMING

        val hasCredentials: Boolean
            get() = when (authMode) {
                AUTH_MODE_LEGACY -> appKey.isNotBlank() && accessKey.isNotBlank()
                else -> apiKey.isNotBlank()
            }

        val effectiveResourceId: String
            get() = resourceId.trim().ifEmpty { DEFAULT_RESOURCE_ID }
    }

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): Config {
        val p = prefs(context)
        return Config(
            authMode = p.getString(KEY_AUTH_MODE, AUTH_MODE_API_KEY) ?: AUTH_MODE_API_KEY,
            apiKey = p.getString(KEY_API_KEY, "")?.trim().orEmpty(),
            appKey = p.getString(KEY_APP_KEY, "")?.trim().orEmpty(),
            accessKey = p.getString(KEY_ACCESS_KEY, "")?.trim().orEmpty(),
            resourceId = p.getString(KEY_RESOURCE_ID, DEFAULT_RESOURCE_ID)?.trim()
                .orEmpty().ifEmpty { DEFAULT_RESOURCE_ID },
            endpointMode = p.getString(KEY_ENDPOINT_MODE, ENDPOINT_STREAMING) ?: ENDPOINT_STREAMING,
            enablePunc = p.getBoolean(KEY_ENABLE_PUNC, true),
            enableItn = p.getBoolean(KEY_ENABLE_ITN, true),
            enableDdc = p.getBoolean(KEY_ENABLE_DDC, false),
            uid = p.getString(KEY_UID, "fcitx5-android-fx")?.trim()
                .orEmpty().ifEmpty { "fcitx5-android-fx" },
        )
    }

    fun hasCredentials(context: Context): Boolean = load(context).hasCredentials
}
