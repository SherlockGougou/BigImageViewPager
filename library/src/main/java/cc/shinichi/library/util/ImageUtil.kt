package cc.shinichi.library.util

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.TextUtils
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import kotlin.math.max

/**
 * @author 工藤
 * @email qinglingou@gmail.com
 * cc.shinichi.drawlongpicturedemo.util
 * create at 2018/8/28  10:46
 * description:
 */
object ImageUtil {
    private const val TAG = "ImageUtil"
    private const val ANIMATED_WEBP_PROBE_SIZE = 4 * 1024

    /**
     * 文件路径与 content:// 共用的图片元数据。
     * width/height 保持文件原始方向，显示尺寸由 displayWidth/displayHeight 提供。
     */
    internal data class ImageMetadata(
        val width: Int,
        val height: Int,
        val orientation: Int,
        val mimeType: String
    ) {
        val displayWidth: Int
            get() = if (orientation == 90 || orientation == 270) height else width

        val displayHeight: Int
            get() = if (orientation == 90 || orientation == 270) width else height

        val isSizeValid: Boolean
            get() = width > 0 && height > 0

        val subtype: String
            get() = mimeType.substringAfter('/', "").substringBefore(';').lowercase(Locale.ROOT)

        fun matchesType(vararg types: String): Boolean {
            return subtype in types
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun Uri.refresh(
        resolver: ContentResolver,
    ) {
        val imageValues = ContentValues()
        // Android Q添加了IS_PENDING状态，为0时其他应用才可见
        imageValues.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(this, imageValues, null, null)
    }

    fun getBitmapDegree(path: String): Int {
        var degree = 0
        try {
            val exifInterface = ExifInterface(path)
            val orientation = exifInterface.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
            degree = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (e: IOException) {
            e.printStackTrace()
        }
        return degree
    }

    /**
     * 通过 ContentResolver 读取元数据，兼容 content://、file:// 和原始文件路径转换后的 URI。
     * URI 无法读取时会抛出异常，由预览页统一展示加载失败状态。
     */
    internal fun readMetadata(context: Context, uri: Uri): ImageMetadata {
        val resolver = context.contentResolver
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val stream = resolver.openInputStream(uri)
            ?: throw FileNotFoundException("Unable to open image: $uri")
        stream.use {
            BitmapFactory.decodeStream(it, null, options)
        }

        val mimeType = options.outMimeType
            ?.takeIf { it.isNotBlank() }
            ?: runCatching { resolver.getType(uri) }.getOrNull().orEmpty()
        return ImageMetadata(
            width = options.outWidth,
            height = options.outHeight,
            orientation = readOrientation(context, uri),
            mimeType = mimeType.lowercase(Locale.ROOT)
        )
    }

    internal fun isAnimatedWebp(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(ANIMATED_WEBP_PROBE_SIZE)
                var total = 0
                while (total < buffer.size) {
                    val count = input.read(buffer, total, buffer.size - total)
                    if (count <= 0) break
                    total += count
                }
                total > 0 &&
                    String(buffer, 0, total, Charsets.ISO_8859_1).contains("ANIM")
            } ?: false
        } catch (e: Exception) {
            SLog.w(TAG, "Unable to inspect WebP animation flag: $uri", e)
            false
        }
    }

    private fun rotateBitmapByDegree(bm: Bitmap, degree: Int): Bitmap {
        var returnBm: Bitmap? = null
        val matrix = Matrix()
        matrix.postRotate(degree.toFloat())
        try {
            returnBm = Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, matrix, true)
        } catch (e: OutOfMemoryError) {
            e.printStackTrace()
        }
        if (returnBm == null) {
            returnBm = bm
        }
        if (bm != returnBm) {
            bm.recycle()
        }
        return returnBm
    }

    private fun getOrientation(imagePath: String): Int {
        try {
            val exifInterface = ExifInterface(imagePath)
            return when (exifInterface.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return 0
    }

    private fun readOrientation(context: Context, uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                when (ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (e: Exception) {
            0
        }
    }

    fun getWidthHeight(imagePath: String): IntArray {
        if (imagePath.isEmpty()) {
            return intArrayOf(0, 0)
        }
        var srcWidth = -1
        var srcHeight = -1

        // 使用第一种方式获取原始图片的宽高
        val options = BitmapFactory.Options()
        options.inJustDecodeBounds = true
        try {
            val originBitmap = BitmapFactory.decodeFile(imagePath, options)
            srcWidth = options.outWidth
            srcHeight = options.outHeight
            if (originBitmap != null && !originBitmap.isRecycled) {
                originBitmap.recycle()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 使用第二种方式获取原始图片的宽高
        if (srcWidth <= 0 || srcHeight <= 0) {
            try {
                val exifInterface = ExifInterface(imagePath)
                srcHeight = exifInterface.getAttributeInt(
                    ExifInterface.TAG_IMAGE_LENGTH,
                    ExifInterface.ORIENTATION_NORMAL
                )
                srcWidth = exifInterface.getAttributeInt(
                    ExifInterface.TAG_IMAGE_WIDTH,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } catch (e: IOException) {
                e.printStackTrace()
            }
        }

        // 使用第三种方式获取原始图片的宽高
        if (srcWidth <= 0 || srcHeight <= 0) {
            val bitmap2 = BitmapFactory.decodeFile(imagePath)
            if (bitmap2 != null) {
                srcWidth = bitmap2.width
                srcHeight = bitmap2.height
                try {
                    if (!bitmap2.isRecycled) {
                        bitmap2.recycle()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        val orient = getOrientation(imagePath)
        return if (orient == 90 || orient == 270) {
            intArrayOf(srcHeight, srcWidth)
        } else intArrayOf(srcWidth, srcHeight)
    }

    private fun isTablet(context: Context): Boolean {
        return context.resources.configuration.screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK >= Configuration.SCREENLAYOUT_SIZE_LARGE
    }

    private fun isLandscape(context: Context): Boolean {
        val phoneRatio = PhoneUtil.getPhoneRatio()
        return phoneRatio <= 1f
    }

    fun isTabletOrLandscape(context: Context): Boolean {
        return isTablet(context) or isLandscape(context)
    }

    /**
     * 判断是否为长图（高/宽 >= 3）
     * 使用缓存避免重复计算
     */
    fun isLongImage(imagePath: String): Boolean {
        val size = ImageSizeCache.getImageSize(imagePath)
        val isLongImage = size.isLongImage
        SLog.d(TAG, "isLongImage = $isLongImage")
        return isLongImage
    }

    /**
     * 判断是否为宽图（宽/高 >= 3）
     * 使用缓存避免重复计算
     */
    fun isWideImage(imagePath: String): Boolean {
        val size = ImageSizeCache.getImageSize(imagePath)
        val isWideImage = size.isWideImage
        SLog.d(TAG, "isWideImage = $isWideImage")
        return isWideImage
    }

    fun getStandardImageMaxZoomScale(context: Context, imagePath: String): Float {
        val wh = getWidthHeight(imagePath)
        return getStandardImageMaxZoomScale(context, wh[0])
    }

    internal fun getStandardImageMaxZoomScale(context: Context, imageWidth: Int): Float {
        val imageWid = imageWidth.toFloat()
        val phoneWid = PhoneUtil.getPhoneWid().toFloat()
        if (imageWid <= 0f) return 4f
        return (phoneWid * 4f / imageWid).coerceAtLeast(4f)
    }

    fun getStandardImageDoubleScale(context: Context, imagePath: String): Float {
        val widthHeight = getWidthHeight(imagePath)
        return getStandardImageDoubleScale(context, widthHeight[0], widthHeight[1])
    }

    internal fun getStandardImageDoubleScale(
        context: Context,
        imageWidth: Int,
        imageHeight: Int
    ): Float {
        if (imageWidth <= 0 || imageHeight <= 0) return 1f
        val imageWid = imageWidth.toFloat()
        val imageHei = imageHeight.toFloat()
        val phoneHei = PhoneUtil.getPhoneHei().toFloat()
        if (imageWid > imageHei) {
            // 宽图，双击放大到高度铺满
            return phoneHei / imageHei
        } else {
            return getStandardImageMaxZoomScale(context, imageWidth) / 2f
        }
    }

    fun getLongImageMaxZoomScale(context: Context, imagePath: String): Float {
        val wh = getWidthHeight(imagePath)
        return getLongImageMaxZoomScale(context, wh[0], wh[1])
    }

    internal fun getLongImageMaxZoomScale(
        context: Context,
        imageWidth: Int,
        imageHeight: Int
    ): Float {
        if (imageWidth <= 0 || imageHeight <= 0) return 1f
        val imageWid = imageWidth.toFloat()
        val imageHei = imageHeight.toFloat()
        val phoneWid = PhoneUtil.getPhoneWid().toFloat()
        return max(imageHei / imageWid, phoneWid * 2f / imageWid)
    }

    fun getLongImageDoubleZoomScale(context: Context, imagePath: String): Float {
        val wh = getWidthHeight(imagePath)
        return getLongImageDoubleZoomScale(context, wh[0])
    }

    internal fun getLongImageDoubleZoomScale(context: Context, imageWidth: Int): Float {
        if (imageWidth <= 0) return 1f
        val imageWid = imageWidth.toDouble()
        val phoneWid = PhoneUtil.getPhoneWid().toDouble()
        return (phoneWid / imageWid).toFloat()
    }

    fun getLongImageFillWidthScale(context: Context, imagePath: String): Float {
        val wh = getWidthHeight(imagePath)
        return getLongImageFillWidthScale(context, wh[0])
    }

    internal fun getLongImageFillWidthScale(context: Context, imageWidth: Int): Float {
        if (imageWidth <= 0) return 1f
        val imageWid = imageWidth.toDouble()
        val phoneWid = PhoneUtil.getPhoneWid().toDouble()
        return (phoneWid / imageWid).toFloat()
    }

    fun getWideImageMaxZoomScale(context: Context, imagePath: String): Float {
        val wh = getWidthHeight(imagePath)
        return getWideImageMaxZoomScale(context, wh[0], wh[1])
    }

    internal fun getWideImageMaxZoomScale(
        context: Context,
        imageWidth: Int,
        imageHeight: Int
    ): Float {
        if (imageWidth <= 0 || imageHeight <= 0) return 1f
        val imageWid = imageWidth.toFloat()
        val imageHei = imageHeight.toFloat()
        val phoneHei = PhoneUtil.getPhoneHei().toFloat()
        return max(imageWid / imageHei, phoneHei * 2f / imageHei)
    }

    fun getWideImageDoubleScale(context: Context, imagePath: String): Float {
        val wh = getWidthHeight(imagePath)
        return getWideImageDoubleScale(wh[1])
    }

    internal fun getWideImageDoubleScale(imageHeight: Int): Float {
        if (imageHeight <= 0) return 1f
        val imageHei = imageHeight.toFloat()
        val phoneHei = PhoneUtil.getPhoneHei().toFloat()
        return phoneHei / imageHei
    }

    fun getImageBitmap(srcPath: String?, degree: Int): Bitmap? {
        var degree = degree
        var isOOM = false
        val newOpts = BitmapFactory.Options()
        newOpts.inJustDecodeBounds = true
        var bitmap = BitmapFactory.decodeFile(srcPath, newOpts)
        newOpts.inJustDecodeBounds = false
        val be = 1f
        newOpts.inSampleSize = be.toInt()
        newOpts.inPreferredConfig = Bitmap.Config.RGB_565
        newOpts.inDither = false
        newOpts.inPurgeable = true
        newOpts.inInputShareable = true
        if (bitmap != null && !bitmap.isRecycled) {
            bitmap.recycle()
        }
        try {
            bitmap = BitmapFactory.decodeFile(srcPath, newOpts)
        } catch (e: OutOfMemoryError) {
            isOOM = true
            if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
            Runtime.getRuntime().gc()
        } catch (e: Exception) {
            isOOM = true
            Runtime.getRuntime().gc()
        }
        if (isOOM) {
            try {
                bitmap = BitmapFactory.decodeFile(srcPath, newOpts)
            } catch (e: Exception) {
                newOpts.inPreferredConfig = Bitmap.Config.RGB_565
                bitmap = BitmapFactory.decodeFile(srcPath, newOpts)
            }
        }
        if (bitmap != null) {
            if (degree == 90) {
                degree += 180
            }
            bitmap = rotateBitmapByDegree(bitmap, degree)
            val ttHeight = 1080 * bitmap.height / bitmap.width
            if (bitmap.width >= 1080) {
                bitmap = zoomBitmap(bitmap, 1080, ttHeight)
            }
        }
        return bitmap
    }

    private fun zoomBitmap(bitmap: Bitmap, width: Int, height: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val matrix = Matrix()
        val scaleWidth = width.toFloat() / w
        val scaleHeight = height.toFloat() / h
        matrix.postScale(scaleWidth, scaleHeight)
        return Bitmap.createBitmap(bitmap, 0, 0, w, h, matrix, true)
    }

    fun getImageTypeWithMime(path: String): String {
        val options = BitmapFactory.Options()
        options.inJustDecodeBounds = true
        BitmapFactory.decodeFile(path, options)
        var type = options.outMimeType
        SLog.d(TAG, "getImageTypeWithMime: path = $path, type1 = $type")
        // ”image/png”、”image/jpeg”、”image/gif”
        type = if (TextUtils.isEmpty(type)) {
            ""
        } else {
            type.substring(6)
        }
        SLog.d(TAG, "getImageTypeWithMime: path = $path, type2 = $type")
        return type
    }

    fun isAnimWebp(url: String, path: String): Boolean {
        if (!isWebpImageWithMime(url, path)) {
            return false
        }
        var result = false
        try {
            val br: BufferedReader
            var line: String
            // 读取path为InputStream
            val `is`: InputStream = FileInputStream(path)
            br = BufferedReader(InputStreamReader(`is`))
            var count = 0
            while (br.readLine().also { line = it } != null) {
                // 读取5行，如果其中包含"ANIM"则为动图
                if (line.contains("ANIM")) {
                    result = true
                }
                if (count++ >= 5) {
                    break
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        SLog.d(TAG, "isAnimWebp: result = $result")
        return result
    }

    fun isAnimImageWithMime(url: String, path: String): Boolean {
        return "gif".equals(
            getImageTypeWithMime(path),
            ignoreCase = true
        ) || url.lowercase(Locale.CHINA).endsWith("gif")
                || isAnimWebp(url, path)
    }

    fun isPngImageWithMime(url: String, path: String): Boolean {
        return "png".equals(
            getImageTypeWithMime(path),
            ignoreCase = true
        ) || url.lowercase(Locale.CHINA).endsWith("png")
    }

    fun isJpegImageWithMime(url: String, path: String): Boolean {
        return ("jpeg".equals(getImageTypeWithMime(path), ignoreCase = true) || "jpg".equals(
            getImageTypeWithMime(path),
            ignoreCase = true
        )
                || url.lowercase(Locale.CHINA).endsWith("jpeg") || url.lowercase(Locale.CHINA)
            .endsWith("jpg"))
    }

    fun isBmpImageWithMime(url: String, path: String): Boolean {
        return "bmp".equals(
            getImageTypeWithMime(path),
            ignoreCase = true
        ) || url.lowercase(Locale.CHINA).endsWith("bmp")
    }

    fun isWebpImageWithMime(url: String, path: String): Boolean {
        return "webp".equals(getImageTypeWithMime(path), ignoreCase = true) || url.lowercase(
            Locale.CHINA
        ).endsWith("webp")
    }

    fun isHeifImageWithMime(url: String, path: String): Boolean {
        return "heif".equals(getImageTypeWithMime(path), ignoreCase = true)
                || url.lowercase(Locale.CHINA).endsWith("heif") || url.lowercase(Locale.CHINA)
            .endsWith("heic")
    }

    fun isAvifImageWithMime(url: String, path: String): Boolean {
        return "avif".equals(getImageTypeWithMime(path), ignoreCase = true)
                || url.lowercase(Locale.CHINA).endsWith("avif") || url.lowercase(Locale.CHINA)
            .endsWith("avif")
    }

    fun isResourceImage(url: String): Boolean {
        return url.startsWith("android.resource://")
    }

    fun isLoadWithSubsampling(url: String, path: String): Boolean {
        if (isResourceImage(url)) {
            SLog.d(TAG, "isLoadWithSubsampling: isResourceImage = true")
            return false
        }
        val isWebpImageWithMime = isWebpImageWithMime(url, path)
        SLog.d(TAG, "isLoadWithSubsampling: isWebpImageWithMime = $isWebpImageWithMime")
        if (isWebpImageWithMime) {
            val animWebp = isAnimWebp(url, path)
            SLog.d(TAG, "isLoadWithSubsampling: animWebp = $animWebp")
            return !animWebp
        }
        val jpegImageWithMime = isJpegImageWithMime(url, path)
        SLog.d(TAG, "isLoadWithSubsampling: jpegImageWithMime = $jpegImageWithMime")
        val pngImageWithMime = isPngImageWithMime(url, path)
        SLog.d(TAG, "isLoadWithSubsampling: pngImageWithMime = $pngImageWithMime")
        val bmpImageWithMime = isBmpImageWithMime(url, path)
        SLog.d(TAG, "isLoadWithSubsampling: bmpImageWithMime = $bmpImageWithMime")
        val heifImageWithMime = isHeifImageWithMime(url, path)
        SLog.d(TAG, "isLoadWithSubsampling: heifImageWithMime = $heifImageWithMime")
        val avifImageWithMime = isAvifImageWithMime(url, path)
        SLog.d(TAG, "isLoadWithSubsampling: avifImageWithMime = $avifImageWithMime")
        val animImageWithMime = isAnimImageWithMime(url, path)
        SLog.d(TAG, "isLoadWithSubsampling: animImageWithMime = $animImageWithMime")
        return (jpegImageWithMime || pngImageWithMime || bmpImageWithMime || heifImageWithMime) && (!animImageWithMime || !avifImageWithMime)
    }
}
