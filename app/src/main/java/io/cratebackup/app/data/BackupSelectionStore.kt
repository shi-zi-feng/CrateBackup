package io.cratebackup.app.data

import android.content.Context
import io.cratebackup.app.domain.ExtendedDataType

/**
 * 在应用私有 SharedPreferences 中记住上次备份勾选的应用与扩展数据类型。
 * 保存应用多用户唯一键和枚举名称，不缓存应用列表或临时扫描结果，读取未知枚举时安全忽略。
 *
 * @property context 用于取得应用私有 SharedPreferences 的上下文。
 */
internal class BackupSelectionStore(context: Context) {

    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    /**
     * 读取最近一次保存的应用与扩展数据选择。
     *
     * @return 已解析的选择快照；缺失或损坏字段分别回退为空集合。
     */
    fun load(): BackupSelectionSnapshot {
        val selectedAppKeys = preferences.getStringSet(KEY_SELECTED_APPS, emptySet())
            .orEmpty()
            .filterTo(LinkedHashSet()) { it.isNotBlank() }
        val selectedExtendedTypes = decodeExtendedTypes(
            preferences.getStringSet(KEY_SELECTED_EXTENDED_TYPES, emptySet()).orEmpty()
        )
        return BackupSelectionSnapshot(selectedAppKeys, selectedExtendedTypes)
    }

    /**
     * 持久化当前勾选集合；空集合会覆盖旧值，使手动清空在重启后仍然生效。
     *
     * @param selectedAppKeys 应用多用户唯一键集合。
     * @param selectedExtendedTypes 当前勾选的扩展数据类型集合。
     */
    fun save(selectedAppKeys: Set<String>, selectedExtendedTypes: Set<ExtendedDataType>) {
        preferences.edit()
            .putStringSet(KEY_SELECTED_APPS, selectedAppKeys.filterTo(LinkedHashSet()) { it.isNotBlank() })
            .putStringSet(KEY_SELECTED_EXTENDED_TYPES, selectedExtendedTypes.mapTo(LinkedHashSet()) { it.name })
            .apply()
    }

    companion object {
        private const val PREFERENCES_NAME = "cratebackup_last_backup_selection"
        private const val KEY_SELECTED_APPS = "selected_app_keys"
        private const val KEY_SELECTED_EXTENDED_TYPES = "selected_extended_types"

        /**
         * 安全解析扩展数据名称，并兼容旧版合并相册类型。
         *
         * @param serializedTypes SharedPreferences 中保存的枚举名称集合。
         * @return 只包含当前可执行类型的去重集合。
         */
        internal fun decodeExtendedTypes(serializedTypes: Set<String>): Set<ExtendedDataType> =
            serializedTypes.asSequence()
                .mapNotNull(ExtendedDataType::fromSerializedNameOrNull)
                .flatMap { ExtendedDataType.expandLegacyType(it).asSequence() }
                .filterNot { it.isLegacyAlias }
                .toCollection(LinkedHashSet())
    }
}

/**
 * 表示最近一次备份前用户勾选的持久化选择。
 *
 * @property selectedAppKeys 应用多用户唯一键集合。
 * @property selectedExtendedTypes 已勾选的扩展数据类型集合。
 */
internal data class BackupSelectionSnapshot(
    val selectedAppKeys: Set<String>,
    val selectedExtendedTypes: Set<ExtendedDataType>
)
