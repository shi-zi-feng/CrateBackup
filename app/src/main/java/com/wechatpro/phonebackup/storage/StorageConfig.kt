package com.wechatpro.phonebackup.storage

/** Remote storage configuration. Never commit real values: keep them on the
 *  device only (Android Keystore-sealed), never in code, config files or git. */
data class WebDavConfig(
    val serverUrl: String,   // e.g. https://dav.example.com/phonebackup
    val username: String,
    val password: CharArray,
    val basePath: String = "/PhoneBackup"
)

data class NasConfig(
    val host: String,        // e.g. 192.168.1.10 or nas.local
    val share: String,       // SMB share name, e.g. backup
    val username: String,
    val password: CharArray,
    val domain: String = "",
    val basePath: String = "PhoneBackup"
)
