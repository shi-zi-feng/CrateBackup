package io.cratebackup.app.extended

import java.util.Locale

/**
 * 根据目标设备的厂商标识解析录音恢复目录。
 *
 * 此对象根据调用方传入的设备标识和 Root 模式选择目标目录，不读取系统属性或执行 I/O。
 */
internal object RecordingRestoreDestinationResolver {
    /** OPPO 系设备录音文件的目标相对目录。 */
    const val OPPO_RELATIVE_PATH = "Music/Recordings/"

    /** vivo 系设备录音文件的目标相对目录。 */
    const val VIVO_RELATIVE_PATH = "Recordings/Record/"

    /** 小米录音机在主存储卷的外部应用目录，实际写入须经 Root。 */
    const val XIAOMI_RELATIVE_PATH = "Android/data/com.android.soundrecorder/files/"

    /** 未使用 Root 的小米设备与未知品牌使用的公共录音目录。 */
    const val GENERIC_RELATIVE_PATH = "Music/CrateBackup/Recordings/"

    /** OPPO 录音机默认的普通录音子目录。 */
    private const val OPPO_STANDARD_DIRECTORY = "Standard Recordings"

    /** OPPO 录音机使用的原生分类，普通录音在传入位置缺少分类时兜底。 */
    private val oppoCategories = listOf(
        OPPO_STANDARD_DIRECTORY,
        "Call Recordings",
        "Meeting Recordings",
        "Interview Recordings"
    )

    /**
     * 按目标设备的厂商、品牌和所选运行模式解析存储卷相对目录。
     *
     * @param manufacturer Android 提供的设备制造商标识，可空。
     * @param brand Android 提供的设备品牌标识，可空。
     * @param useRoot 是否允许通过 Root 写入小米录音机目录。
     * @return 以斜杠结尾的录音目录，小米私有目录只能由 Root 写入。
     */
    fun resolveRelativePath(manufacturer: String?, brand: String?, useRoot: Boolean = false): String {
        val normalizedManufacturer = manufacturer.orEmpty().trim().lowercase(Locale.ROOT)
        val normalizedBrand = brand.orEmpty().trim().lowercase(Locale.ROOT)
        val identifiers = listOf(normalizedManufacturer, normalizedBrand)

        return when {
            identifiers.any { it == "oppo" || it == "oplus" || it.startsWith("oppo ") } -> OPPO_RELATIVE_PATH
            identifiers.any { it == "vivo" || it.startsWith("vivo ") || it == "iqoo" } -> VIVO_RELATIVE_PATH
            useRoot && identifiers.any { it == "xiaomi" || it == "redmi" || it == "poco" } -> XIAOMI_RELATIVE_PATH
            else -> GENERIC_RELATIVE_PATH
        }
    }

    /**
     * 将 OPPO 录音归入原生分类目录，确保来自其他品牌或无分类的录音可在普通录音列表中索引。
     * 该映射仅处理归档相对路径，不访问文件系统。
     *
     * @param relativeParent 归档内录音的相对父目录，使用斜杠分隔。
     * @return OPPO 原生目录名，匹配不到已知分类时返回普通录音目录名。
     */
    fun oppoCategory(relativeParent: String): String =
        oppoCategories.firstOrNull { category ->
            relativeParent.split('/').any { it.equals(category, ignoreCase = true) }
        } ?: OPPO_STANDARD_DIRECTORY
}
