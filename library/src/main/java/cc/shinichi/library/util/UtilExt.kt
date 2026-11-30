package cc.shinichi.library.util

import android.net.Uri
import androidx.core.net.toUri
import java.io.File

/**
 * 仓库: <a href="http://git.xiaozhouintel.com/root/C-UI-App-Android">...</a>
 * 文件名: UtilExt.java
 * 作者: kirito
 * 描述: 常用扩展类
 * 创建时间: 2025/8/11
 */
object UtilExt {

    fun String.isLocalFile(): Boolean {
        return toLocalImageUri() != null
    }

    /**
     * 将库支持的本地地址统一转换为 Uri。
     * 原始文件路径必须通过 Uri.fromFile 转换，避免路径中的空格、# 等字符被误解析。
     */
    internal fun String.toLocalImageUri(): Uri? {
        val uri = this.toUri()
        val scheme = uri.scheme?.lowercase()

        return when {
            scheme == "file" -> uri
            scheme == "content" -> uri
            scheme == "android.resource" -> uri
            scheme == null && this.startsWith("/") -> Uri.fromFile(File(this))
            else -> null
        }
    }
}
