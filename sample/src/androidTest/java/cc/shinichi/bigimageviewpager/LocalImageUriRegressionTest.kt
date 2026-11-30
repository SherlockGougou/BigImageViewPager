package cc.shinichi.bigimageviewpager

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import androidx.core.content.FileProvider
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.shinichi.library.ImagePreview
import cc.shinichi.library.R as LibraryR
import cc.shinichi.library.model.ImageInfo
import cc.shinichi.library.model.Type
import cc.shinichi.library.ui.ImagePreviewActivity
import cc.shinichi.library.ui.subsampling.SubsamplingScaleImageView
import com.bumptech.glide.Glide
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class LocalImageUriRegressionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var activity: ImagePreviewActivity? = null
    private val files = mutableListOf<File>()

    @Before
    fun setUp() {
        ImagePreview.instance.reset()
        Glide.get(context).clearDiskCache()
        instrumentation.runOnMainSync { Glide.get(context).clearMemory() }
    }

    @After
    fun tearDown() {
        closePreview()
        files.forEach { file ->
            file.setReadable(true, true)
            file.delete()
        }
        files.clear()
        ImagePreview.instance.reset()
        Glide.get(context).clearDiskCache()
        instrumentation.runOnMainSync { Glide.get(context).clearMemory() }
    }

    @Test
    fun contentUriJpegLoadsThroughSubsampling() {
        val file = createFile("content-jpeg", ".jpg", jpeg(37, 21))
        val uri = FileProvider.getUriForFile(context, AUTHORITY, file)

        openPreview(uri.toString())

        awaitUi("content:// JPEG did not load") {
            selectedImage()?.let { it.isImageLoaded && it.sWidth == 37 } == true
        }
        assertTrue(currentProgress()?.visibility == View.GONE)
    }

    @Test
    fun contentUriGifLoadsThroughPhotoView() {
        val gif = Base64.decode(
            "R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==",
            Base64.DEFAULT
        )
        val file = createFile("content-gif", ".gif", gif)
        val uri = FileProvider.getUriForFile(context, AUTHORITY, file)

        openPreview(uri.toString())

        awaitUi("content:// GIF did not load") {
            selectedPhoto()?.drawable != null && currentProgress()?.visibility == View.GONE
        }
    }

    @Test
    fun fileUriJpegLoads() {
        val file = createFile("file-uri", ".jpg", jpeg(29, 17))

        openPreview(Uri.fromFile(file).toString())

        awaitUi("file:// JPEG did not load") {
            selectedImage()?.let { it.isImageLoaded && it.sWidth == 29 } == true
        }
    }

    @Test
    fun contentUriViewOriginalLoadsOriginUri() {
        val thumbnailFile = createFile("content-thumb", ".jpg", jpeg(16, 16))
        val originFile = createFile("content-origin", ".jpg", jpeg(41, 23))
        val thumbnail = FileProvider.getUriForFile(context, AUTHORITY, thumbnailFile).toString()
        val origin = FileProvider.getUriForFile(context, AUTHORITY, originFile).toString()

        openPreview(thumbnail, origin)
        awaitUi("content:// thumbnail did not load") {
            selectedImage()?.let { it.isImageLoaded && it.sWidth == 16 } == true
        }

        instrumentation.runOnMainSync {
            activity!!.findViewById<View>(LibraryR.id.btn_show_origin).performClick()
        }
        awaitUi("content:// origin did not load") {
            selectedImage()?.let { it.isImageLoaded && it.sWidth == 41 } == true
        }
    }

    @Test
    fun contentUriVideoPrepares() {
        val video = instrumentation.context.assets.open("content-uri-test.mp4").use { it.readBytes() }
        val file = createFile("content-video", ".mp4", video)
        val uri = FileProvider.getUriForFile(context, AUTHORITY, file).toString()

        ImagePreview.instance
            .setMediaInfoList(mutableListOf(ImageInfo(type = Type.VIDEO, thumbnailUrl = uri, originUrl = uri)))
            .setVideoPlayPolicy(ImagePreview.VideoPlayPolicy.Manual)
            .setEnableClickClose(false)
            .setEnableDragClose(false)
        activity = instrumentation.startActivitySync(
            Intent(context, ImagePreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as ImagePreviewActivity
        instrumentation.waitForIdleSync()

        awaitUi("content:// video did not prepare") {
            val player = selectedPlayer()?.player
            player?.playbackState == Player.STATE_READY || player?.playerError != null
        }
        var playerError: Throwable? = null
        var playbackState = Player.STATE_IDLE
        instrumentation.runOnMainSync {
            selectedPlayer()?.player?.let { player ->
                playerError = player.playerError
                playbackState = player.playbackState
            }
        }
        assertNull("content:// video failed: $playerError", playerError)
        assertEquals(Player.STATE_READY, playbackState)
    }

    @Test
    fun unreadableRawPathEndsLoadingWithErrorState() {
        val file = createFile("unreadable", ".jpg", jpeg(20, 20))
        assertTrue("Unable to remove read permission for test file", file.setReadable(false, false))
        assertFalse(file.canRead())

        openPreview(file.absolutePath)

        awaitUi("Unreadable local path left the progress indicator visible") {
            currentProgress()?.visibility == View.GONE &&
                selectedImage()?.visibility == View.VISIBLE
        }
    }

    private fun openPreview(url: String) {
        ImagePreview.instance
            .setImage(url)
            .setEnableClickClose(false)
            .setEnableDragClose(false)
            .setShowErrorToast(false)
        activity = instrumentation.startActivitySync(
            Intent(context, ImagePreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as ImagePreviewActivity
        instrumentation.waitForIdleSync()
    }

    private fun openPreview(thumbnail: String, origin: String) {
        ImagePreview.instance
            .setMediaInfoList(mutableListOf(ImageInfo.createImage(thumbnail, origin)))
            .setLoadStrategy(ImagePreview.LoadStrategy.Default)
            .setEnableClickClose(false)
            .setEnableDragClose(false)
            .setShowErrorToast(false)
        activity = instrumentation.startActivitySync(
            Intent(context, ImagePreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as ImagePreviewActivity
        instrumentation.waitForIdleSync()
    }

    private fun closePreview() {
        activity?.let { preview -> instrumentation.runOnMainSync { preview.finish() } }
        activity = null
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync { Glide.get(context).clearMemory() }
    }

    private fun selectedImage(): SubsamplingScaleImageView? {
        val preview = activity ?: return null
        return preview.supportFragmentManager.fragments.mapNotNull {
            it.view?.findViewById<SubsamplingScaleImageView>(LibraryR.id.static_view)
        }.firstOrNull { view -> view.isGloballyVisibleIn(preview) }
    }

    private fun selectedPhoto(): ImageView? {
        val preview = activity ?: return null
        return preview.supportFragmentManager.fragments.mapNotNull {
            it.view?.findViewById<ImageView>(LibraryR.id.anim_view)
        }.firstOrNull { view -> view.visibility == View.VISIBLE && view.isGloballyVisibleIn(preview) }
    }

    private fun currentProgress(): ProgressBar? {
        val preview = activity ?: return null
        val fragments = preview.supportFragmentManager.fragments
        val activeView = fragments.mapNotNull { it.view }.firstOrNull { root ->
            listOf(
                root.findViewById<View>(LibraryR.id.static_view),
                root.findViewById<View>(LibraryR.id.anim_view),
                root.findViewById<View>(LibraryR.id.video_view_container)
            ).any { view -> view.visibility == View.VISIBLE && view.isGloballyVisibleIn(preview) }
        }
        return activeView?.findViewById(LibraryR.id.progress_view)
            ?: fragments.mapNotNull { it.view?.findViewById<ProgressBar>(LibraryR.id.progress_view) }
                .firstOrNull { progress -> progress.visibility == View.VISIBLE }
    }

    private fun selectedPlayer(): PlayerView? {
        val preview = activity ?: return null
        return preview.supportFragmentManager.fragments.mapNotNull { fragment ->
            val container = fragment.view?.findViewById<ViewGroup>(LibraryR.id.video_view_container)
                ?: return@mapNotNull null
            val playerView = container.getChildAt(0) as? PlayerView
                ?: return@mapNotNull null
            playerView.takeIf { container.isGloballyVisibleIn(preview) }
        }.firstOrNull()
    }

    private fun View.isGloballyVisibleIn(activity: ImagePreviewActivity): Boolean {
        val bounds = Rect()
        return getGlobalVisibleRect(bounds) && bounds.width() > activity.window.decorView.width * 0.8f
    }

    private fun awaitUi(message: String, condition: () -> Boolean) {
        val ready = AtomicBoolean(false)
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.runOnMainSync { ready.set(condition()) }
            if (ready.get()) return
            SystemClock.sleep(50)
        }
        throw AssertionError(message)
    }

    private fun createFile(prefix: String, suffix: String, bytes: ByteArray): File {
        return File(context.cacheDir, "$prefix-${UUID.randomUUID()}$suffix").apply {
            writeBytes(bytes)
            files += this
        }
    }

    private fun jpeg(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.GREEN)
        return ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output))
            bitmap.recycle()
            output.toByteArray()
        }
    }

    private companion object {
        const val AUTHORITY = "cc.shinichi.bigimageviewpager.fileprovider"
    }
}
