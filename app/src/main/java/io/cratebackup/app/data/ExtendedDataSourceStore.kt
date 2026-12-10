package io.cratebackup.app.data

import android.content.Context
import android.net.Uri
import io.cratebackup.app.domain.ExtendedDataType

/** 存储用户通过 SAF 选择的笔记与录音来源文件夹配置。 */
object ExtendedDataSourceStore {
    private const val PREFERENCES_NAME = "extended_data_sources"

    fun treeUri(context: Context, type: ExtendedDataType): Uri? =
        preferences(context).getString(uriKey(type), null)?.let { Uri.parse(it) }

    fun displayName(context: Context, type: ExtendedDataType): String? =
        preferences(context).getString(nameKey(type), null)

    fun save(context: Context, type: ExtendedDataType, uri: Uri, displayName: String) {
        preferences(context).edit()
            .putString(uriKey(type), uri.toString())
            .putString(nameKey(type), displayName)
            .apply()
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun uriKey(type: ExtendedDataType) = "${type.name.lowercase()}_tree_uri"

    private fun nameKey(type: ExtendedDataType) = "${type.name.lowercase()}_tree_name"
}
