package com.github.pcremote

import android.content.Context

data class RelayConfig(
    val url: String,
    val token: String
) {
    val isConfigured: Boolean
        get() = url.isNotEmpty() && token.isNotEmpty()

    companion object {
        private const val PREFS_NAME = "pc_remote_cfg"
        private const val KEY_URL = "url"
        private const val KEY_TOKEN = "token"
        const val MIN_TOKEN_LENGTH = 32

        fun load(context: Context): RelayConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return RelayConfig(
                url = (prefs.getString(KEY_URL, "") ?: "").trim().trimEnd('/'),
                token = (prefs.getString(KEY_TOKEN, "") ?: "").trim()
            )
        }

        fun save(context: Context, config: RelayConfig) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_URL, config.url)
                .putString(KEY_TOKEN, config.token)
                .apply()
        }

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
        }

        fun validate(url: String, token: String): String? = when {
            url.isEmpty() -> "请输入中继服务器地址"
            !url.startsWith("https://", ignoreCase = true) -> "仅支持 HTTPS 安全地址"
            token.isEmpty() -> "请输入访问密钥 (RELAY_TOKEN)"
            token.length < MIN_TOKEN_LENGTH -> "密钥长度至少需要 $MIN_TOKEN_LENGTH 位"
            else -> null
        }
    }
}
