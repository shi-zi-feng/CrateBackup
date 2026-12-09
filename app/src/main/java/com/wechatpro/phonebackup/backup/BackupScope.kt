package com.wechatpro.phonebackup.backup

/** What can be backed up. Root scopes are gated on RootChecker; non-root scopes use system providers. */
enum class BackupScope(val label: String, val needsRoot: Boolean) {
    PHOTOS("照片 / 视频", false),
    CONTACTS("联系人", false),
    SMS("短信", false),
    CALL_LOG("通话记录", false),
    CALENDAR("日历", false),
    FILES("文件（本地目录）", false),
    APP_DATA("应用数据（Root）", true),
    WECHAT("微信数据（Root + WCDB）", true),
    APK("已安装应用 APK", true);

    companion object {
        val all: List<BackupScope> = entries
        val rootOnly: List<BackupScope> = entries.filter { it.needsRoot }
        val noRoot: List<BackupScope> = entries.filter { !it.needsRoot }
    }
}
