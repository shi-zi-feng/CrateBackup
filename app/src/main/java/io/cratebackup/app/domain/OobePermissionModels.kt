package io.cratebackup.app.domain

/**
 * OOBE 运行模式权限校验未通过时的引导动作类型。
 *
 * 供引导页根据缺失的具体权限展示对应的修复按钮，避免 UI 层硬编码权限判断分支。
 */
enum class OobePermissionAction {
    /** 当前模式已满足权限要求，无需额外引导动作。 */
    NONE,

    /** 提示用户前往 Root 管理器授权后重新检测 `su` 权限。 */
    REFRESH_ROOT,

    /** 提示用户先启动 Shizuku 服务后重新检测服务状态。 */
    REFRESH_SHIZUKU,

    /** Shizuku 服务已运行但未授权本应用，可直接发起 Shizuku 权限弹窗。 */
    REQUEST_SHIZUKU
}

/**
 * OOBE 运行模式权限校验结果。
 *
 * @property isAllowed 是否已真实具备所选模式所需的运行权限，仅当为 `true` 时允许进入下一步或完成设置。
 * @property reason 校验未通过时展示给用户的中文说明文案；校验通过时为 `null`。
 * @property actionType 建议 UI 展示的修复操作类型。
 */
data class OobeModePermissionCheck(
    val isAllowed: Boolean,
    val reason: String? = null,
    val actionType: OobePermissionAction = OobePermissionAction.NONE
)

/**
 * 新引导只依据最近一次超级用户检测决定是否放行，无 I/O 或状态写入。
 * @param rootAvailable 是否已确认 su 返回超级用户身份。
 * @return 授权结果与可展示的重试提示。
 */
fun checkRootPermission(rootAvailable: Boolean): OobeModePermissionCheck =
    if (rootAvailable) OobeModePermissionCheck(isAllowed = true)
    else OobeModePermissionCheck(
        isAllowed = false,
        reason = "请在 Magisk、KernelSU 或 APatch 中授予 CrateBackup Root 权限后重新检测。",
        actionType = OobePermissionAction.REFRESH_ROOT
    )

/**
 * 兼容旧版模式判定接口。当前引导只调用 [checkRootPermission]。
 *
 * 判定规则：
 * - [BackupMode.ROOT]：必须已检测到可用的 `su`（`uid=0`）权限；
 * - [BackupMode.SHIZUKU]：必须同时满足 Shizuku 服务在线且本应用已获授权，防止仅“服务运行中”就被误放行；
 * - [BackupMode.NON_ROOT]：无需额外提权权限，始终允许通过。
 *
 * @param mode 用户当前选择的运行模式。
 * @param rootAvailable 当前是否已通过 `su` 检测到可用 Root 权限。
 * @param shizukuAvailable 当前是否检测到存活的 Shizuku Binder 服务。
 * @param shizukuGranted 当前应用是否已获得 Shizuku 授权。
 * @return 包含放行状态、失败原因与建议操作类型的 [OobeModePermissionCheck]。
 */
fun evaluateOobeModePermission(
    mode: BackupMode,
    rootAvailable: Boolean,
    shizukuAvailable: Boolean,
    shizukuGranted: Boolean
): OobeModePermissionCheck = when (mode) {
    BackupMode.ROOT -> checkRootPermission(rootAvailable)

    BackupMode.SHIZUKU -> when {
        !shizukuAvailable -> OobeModePermissionCheck(
            isAllowed = false,
            reason = "Shizuku 服务未运行。请先启动 Shizuku 后点击重新检测，或改用无 Root 轻享模式。",
            actionType = OobePermissionAction.REFRESH_SHIZUKU
        )

        !shizukuGranted -> OobeModePermissionCheck(
            isAllowed = false,
            reason = "已检测到 Shizuku 服务，但尚未授予本应用权限。请先点击授权，确认允许后再进入下一步。",
            actionType = OobePermissionAction.REQUEST_SHIZUKU
        )

        else -> OobeModePermissionCheck(isAllowed = true)
    }

    BackupMode.NON_ROOT -> OobeModePermissionCheck(isAllowed = true)
}

/**
 * 根据当前已确认拥有的权限推荐 OOBE 默认选中的运行模式。
 *
 * 仅自动选中已经真正具备权限的最高模式（Root -> 已授权 Shizuku -> 无 Root），
 * 避免在 Shizuku 仅运行但尚未授权时将其设为默认选中项导致无法直接点击下一步。
 *
 * @param rootAvailable 当前是否已检测到可用 Root 权限。
 * @param shizukuAvailable 当前是否检测到存活的 Shizuku Binder 服务。
 * @param shizukuGranted 当前应用是否已获得 Shizuku 授权。
 * @return 当前已具备权限的默认推荐 [BackupMode]。
 */
fun resolveInitialOobeMode(
    rootAvailable: Boolean,
    shizukuAvailable: Boolean,
    shizukuGranted: Boolean
): BackupMode = when {
    rootAvailable -> BackupMode.ROOT
    shizukuAvailable && shizukuGranted -> BackupMode.SHIZUKU
    else -> BackupMode.NON_ROOT
}
