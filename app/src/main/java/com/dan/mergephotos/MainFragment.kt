package com.dan.mergephotos

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Parcelable
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import android.view.*
import android.widget.AdapterView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.documentfile.provider.DocumentFile
import com.dan.mergephotos.databinding.MainFragmentBinding
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.video.Video.calcOpticalFlowPyrLK
import org.opencv.imgproc.Imgproc
import org.opencv.imgproc.Imgproc.INTER_LANCZOS4
import org.opencv.imgproc.Imgproc.INTER_NEAREST
import org.opencv.photo.Photo
import org.opencv.utils.Converters
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap

class MainFragment(activity: MainActivity) : AppFragment(activity) {
    companion object {
        private const val INTENT_OPEN_IMAGES = 2

        private const val CACHE_IMAGES = "Big"
        private const val CACHE_IMAGES_SMALL = "Small"
        private const val CACHE_IMAGES_ALIGNED_SUFFIX = ".Aligned"
        private const val CACHE_MASK_SUFFIX = ".Mask"
        private const val CACHE_IMAGES_AVERAGE_SUFFIX = ".Average"
        private const val LOG_TAG = "MainFragment"

        private fun makePanorama(images: List<Mat>, panorama: Mat, projection: Int): Boolean {
            val imagesMat = Converters.vector_Mat_to_Mat(images)
            return try {
                makePanoramaNative(imagesMat.nativeObj, panorama.nativeObj, projection)
            } finally {
                imagesMat.release()
            }
        }

        private fun makeLongExposureNearest(
            images: List<Mat>,
            averageImage: Mat,
            outputImage: Mat
        ): Boolean {
            if (images.size < 3) return false
            val imagesMat = Converters.vector_Mat_to_Mat(images)
            return try {
                makeLongExposureNearestNative(
                    imagesMat.nativeObj,
                    averageImage.nativeObj,
                    outputImage.nativeObj
                )
            } finally {
                imagesMat.release()
            }
        }

        private fun makeLongExposureLightOrDark(
            images: List<Mat>,
            outputImage: Mat,
            light: Boolean
        ): Boolean {
            if (images.size < 2) return false
            val imagesMat = Converters.vector_Mat_to_Mat(images)
            return try {
                makeLongExposureLightOrDarkNative(
                    imagesMat.nativeObj,
                    outputImage.nativeObj,
                    light
                )
            } finally {
                imagesMat.release()
            }
        }

        private fun makeFocusStack(
            images: List<Mat>,
            outputImage: Mat
        ): Boolean {
            if (images.size < 2) return false
            val imagesMat = Converters.vector_Mat_to_Mat(images)
            return try {
                makeFocusStackNative(
                    imagesMat.nativeObj,
                    outputImage.nativeObj
                )
            } finally {
                imagesMat.release()
            }
        }

        private external fun makePanoramaNative(images: Long, panorama: Long, projection: Int): Boolean
        private external fun makeLongExposureNearestNative(images: Long, averageImage: Long, outputImage: Long): Boolean
        private external fun makeLongExposureLightOrDarkNative(images: Long, outputImage: Long, light: Boolean): Boolean
        private external fun makeFocusStackNative(images: Long, outputImage: Long): Boolean

        fun show(activity: MainActivity) {
            activity.pushView("Merge Photos", MainFragment(activity))
        }
    }

    private lateinit var binding: MainFragmentBinding
    private val cache = mutableMapOf<String, MutableList<Mat>>()
    private val processingThread = HandlerThread(
        "MergePhotos",
        Process.THREAD_PRIORITY_BACKGROUND
    ).apply { start() }
    private val processingHandler = Handler(processingThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var outputName = Settings.DEFAULT_NAME
    private var firstSourceUri: Uri? = null
    private var activeWorkCount = 0
    @Volatile private var hasImages = false
    @Volatile private var imageGeneration = 0
    @Volatile private var previewGeneration = 0
    private var maskEditing = false

    private data class MergeOptions(
        val mergeMode: Int,
        val panoramaProjection: Int,
        val panoramaProjectionName: String,
        val longExposureAlgorithm: Int,
        val longExposureAlgorithmName: String,
        val alignImages: Boolean
    )

    private class ImageSizeMismatchException(operation: String) :
        IllegalArgumentException(
            "$operation requires input images with the same size and type"
        )

    private fun captureMergeOptions() = MergeOptions(
        mergeMode = binding.spinnerMerge.selectedItemPosition,
        panoramaProjection = binding.panoramaProjection.selectedItemPosition,
        panoramaProjectionName = binding.panoramaProjection.selectedItem.toString(),
        longExposureAlgorithm = binding.longexposureAlgorithm.selectedItemPosition,
        longExposureAlgorithmName = binding.longexposureAlgorithm.selectedItem.toString(),
        alignImages = binding.checkBoxAlign.isChecked
    )

    private fun beginWorkerOperation(title: String) {
        if (activeWorkCount++ == 0) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        BusyDialog.show(requireFragmentManager(), title)
    }

    private fun finishWorkerOperation(
        action: (() -> Unit)? = null,
        onDiscard: (() -> Unit)? = null
    ) {
        mainHandler.post {
            try {
                if (isAdded && view != null) {
                    action?.invoke()
                } else {
                    onDiscard?.invoke()
                }
            } finally {
                if (isAdded) {
                    BusyDialog.dismiss()
                    if (activeWorkCount > 0) activeWorkCount--
                    if (activeWorkCount == 0) {
                        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }
    }

    private fun postToUi(action: () -> Unit) {
        mainHandler.post {
            if (isAdded && view != null) action()
        }
    }

    override fun onDestroy() {
        hasImages = false
        imageGeneration++
        previewGeneration++
        processingHandler.removeCallbacksAndMessages(null)
        processingHandler.post {
            try {
                clearImageCache()
            } finally {
                processingThread.quitSafely()
            }
        }
        if (activeWorkCount > 0) {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activeWorkCount = 0
            BusyDialog.dismiss(all = true)
        }
        super.onDestroy()
    }

    private val listenerOnItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>, view: View, position: Int, id: Long) {
            when(parent) {
                binding.spinnerMerge -> {
                    binding.panoramaOptions.isVisible = Settings.MERGE_PANORAMA == position
                    binding.longexposureOptions.isVisible = Settings.MERGE_LONG_EXPOSURE == position
                    binding.alignOptions.isVisible = Settings.MERGE_PANORAMA != position
                }
            }

            mergePhotosSmall()
        }

        override fun onNothingSelected(parent: AdapterView<*>) {
        }
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        inflater.inflate(R.menu.main_menu, menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when(item.itemId) {
            R.id.loadImages -> {
                startActivityToOpenImages()
                return true
            }

            R.id.save -> {
                mergePhotosBig()
                return true
            }

            R.id.settings -> {
                SettingsFragment.show(activity)
                return true
            }
        }

        return super.onOptionsItemSelected(item)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (resultCode == AppCompatActivity.RESULT_OK && requestCode == INTENT_OPEN_IMAGES) {
            val uriList = mutableListOf<Uri>()
            data?.clipData?.let { clipData ->
                for (i in 0 until clipData.itemCount) {
                    uriList.add(clipData.getItemAt(i).uri)
                }
            }
            if (uriList.isEmpty()) data?.data?.let { uriList.add(it) }
            loadImages(uriList.toList())
        }
    }

    private fun loadImages( uriList: List<Uri> ) {
        if (uriList.isEmpty()) return

        hasImages = false
        val generation = ++imageGeneration
        previewGeneration++
        maskEditing = false
        binding.imageView.setBitmap(null)
        val resolver = activity.contentResolver
        val appContext = activity.applicationContext
        beginWorkerOperation("Loading images")

        processingHandler.post {
            clearImageCache()
            val imagesBig = mutableListOf<Mat>()
            val imagesSmall = mutableListOf<Mat>()
            var sourceUri: Uri? = null
            var loadedName = Settings.DEFAULT_NAME
            var nameFound = false
            var loadError: Exception? = null

            try {
                for (uri in uriList) {
                    if (generation != imageGeneration) break
                    val image = try {
                        loadImage(uri, resolver)
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Could not load image $uri", e)
                        continue
                    } ?: continue

                    if (sourceUri == null) sourceUri = uri
                    if (!nameFound) {
                        try {
                            DocumentFile.fromSingleUri(appContext, uri)?.name?.let { name ->
                                if (name.isNotEmpty()) {
                                    loadedName = name.substringBefore('.')
                                    nameFound = true
                                }
                            }
                        } catch (e: RuntimeException) {
                            Log.w(LOG_TAG, "Could not read the selected image name", e)
                        }
                    }
                    imagesBig.add(image)
                }

                if (imagesBig.size >= 2 && generation == imageGeneration) {
                    imagesBig.forEach { imagesSmall.add(createSmallImage(it)) }
                    cache[CACHE_IMAGES] = imagesBig
                    cache[CACHE_IMAGES_SMALL] = imagesSmall
                    outputName = loadedName
                    firstSourceUri = sourceUri
                    hasImages = true
                }
            } catch (e: Exception) {
                loadError = e
                Log.e(LOG_TAG, "Could not load selected images", e)
            } finally {
                if (!hasImages) releaseMatrices(imagesBig + imagesSmall)
            }

            finishWorkerOperation {
                if (generation == imageGeneration) {
                    if (!hasImages && loadError == null) {
                        showNotEnoughImagesToast()
                    } else if (!hasImages) {
                        showToast("Failed to load images: ${loadError?.localizedMessage ?: "unexpected error"}")
                    }
                }
            }
            mainHandler.post {
                if (generation == imageGeneration && hasImages) {
                    mergePhotosSmall()
                }
            }
        }
    }

    private fun showNotEnoughImagesToast() {
        showToast("You must select at least 2 images")
    }

    private fun startActivityToOpenImages() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .putExtra("android.content.extra.SHOW_ADVANCED", true)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .putExtra(Intent.EXTRA_TITLE, "Select images")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/*")
        startActivityForResult(intent, INTENT_OPEN_IMAGES)
    }

    private fun releaseMatrices(matrices: Iterable<Mat>) {
        val released = Collections.newSetFromMap(IdentityHashMap<Mat, Boolean>())
        matrices.forEach { matrix ->
            if (released.add(matrix)) matrix.release()
        }
    }

    private fun cachedMatrices(): Set<Mat> {
        val matrices = Collections.newSetFromMap(IdentityHashMap<Mat, Boolean>())
        cache.values.forEach { matrices.addAll(it) }
        return matrices
    }

    private fun releaseUncachedOutputs(matrices: Iterable<Mat>) {
        val cached = cachedMatrices()
        releaseMatrices(matrices.filterNot { cached.contains(it) })
    }

    private fun clearImageCache() {
        hasImages = false
        releaseMatrices(cache.values.flatten())
        cache.clear()
        outputName = Settings.DEFAULT_NAME
        firstSourceUri = null
    }

    private fun removeCacheEntriesAndRelease(keys: List<String>) {
        val removed = keys.flatMap { cache.remove(it) ?: emptyList() }
        val stillCached = cachedMatrices()
        releaseMatrices(removed.filterNot { stillCached.contains(it) })
    }

    private fun createSmallImage(image: Mat, nearest: Boolean = false) : Mat {
        val widthSmall: Int
        val heightSmall: Int

        if (image.rows() < image.cols()) {
            widthSmall = Settings.IMG_SIZE_SMALL
            heightSmall = Settings.IMG_SIZE_SMALL * image.rows() / image.cols()
        } else {
            widthSmall = Settings.IMG_SIZE_SMALL * image.cols() / image.rows()
            heightSmall = Settings.IMG_SIZE_SMALL
        }

        if (image.cols() <= widthSmall && image.rows() <= heightSmall) return image

        val imageSmall = Mat()
        return try {
            Imgproc.resize(
                image, imageSmall,
                Size(widthSmall.toDouble(), heightSmall.toDouble()),
                0.0, 0.0,
                if (nearest) INTER_NEAREST else INTER_LANCZOS4
            )
            imageSmall
        } catch (e: Exception) {
            imageSmall.release()
            throw e
        }
    }

    private fun loadImage(uri: Uri, resolver: ContentResolver): Mat? {
        val inputStream = resolver.openInputStream(uri) ?: return null
        val bitmap = inputStream.use { BitmapFactory.decodeStream(it) } ?: return null
        var image: Mat? = null
        var imageRGB: Mat? = null
        try {
            val decodedImage = Mat()
            image = decodedImage
            Utils.bitmapToMat(bitmap, decodedImage)
            if (decodedImage.empty()) return null

            val convertedImage = Mat()
            imageRGB = convertedImage
            Imgproc.cvtColor(decodedImage, convertedImage, Imgproc.COLOR_RGBA2RGB)
            if (convertedImage.empty()) {
                convertedImage.release()
                imageRGB = null
                return null
            }
            imageRGB = null
            return convertedImage
        } catch (e: Exception) {
            imageRGB?.release()
            throw e
        } finally {
            image?.release()
            bitmap.recycle()
        }
    }

    private fun mergePanorama(prefix: String, options: MergeOptions): Pair<List<Mat>, String> {
        val inputImages = cache[prefix] ?: return Pair(emptyList(), "")
        val output = Mat()
        try {
            makePanorama(inputImages, output, options.panoramaProjection)
            if (output.empty()) {
                output.release()
                return Pair(emptyList(), "panorama_${options.panoramaProjectionName}")
            }
            return Pair(listOf(output), "panorama_${options.panoramaProjectionName}")
        } catch (e: Exception) {
            output.release()
            throw e
        }
    }

    private fun requireMatchingImageSize(inputImages: List<Mat>, operation: String) {
        if (inputImages.size < 2) return

        val referenceImage = inputImages[0]
        if (inputImages.any {
                it.rows() != referenceImage.rows() ||
                    it.cols() != referenceImage.cols() ||
                    it.type() != referenceImage.type()
            }
        ) {
            throw ImageSizeMismatchException(operation)
        }
    }

    private fun alignImages(prefix: String): Pair<List<Mat>, String> {
        val inputImages = cache[prefix] ?: return Pair(emptyList(), "align")
        if (inputImages.size < 2) return Pair(inputImages, "align")

        val cacheKey = prefix + CACHE_IMAGES_ALIGNED_SUFFIX
        cache[cacheKey]?.let { return Pair(it, "align") }

        val cachedMasks = cache[prefix + CACHE_MASK_SUFFIX]
        val mask = cachedMasks?.firstOrNull() ?: Mat()
        val ownsMask = cachedMasks.isNullOrEmpty()
        val generatedImages = mutableListOf<Mat>()
        var cachedResult = false
        val firstFramePts = MatOfPoint()
        val firstFrameGray = Mat()
        val firstFramePts2f = MatOfPoint2f()

        try {
            Imgproc.cvtColor(inputImages[0], firstFrameGray, Imgproc.COLOR_RGB2GRAY)
            Imgproc.goodFeaturesToTrack(firstFrameGray, firstFramePts, 200, 0.01, 30.0, mask)
            firstFramePts2f.fromList(firstFramePts.toList())

            for (imageIndex in 1 until inputImages.size) {
                val frameGray = Mat()
                val framePts2f = MatOfPoint2f()
                val status = MatOfByte()
                val err = MatOfFloat()
                val firstFramePtsMat = MatOfPoint2f()
                val framePtsMat = MatOfPoint2f()
                val alignedFrame = Mat()
                var transformation: Mat? = null
                var keepAlignedFrame = false

                try {
                    Imgproc.cvtColor(inputImages[imageIndex], frameGray, Imgproc.COLOR_RGB2GRAY)
                    calcOpticalFlowPyrLK(
                        firstFrameGray,
                        frameGray,
                        firstFramePts2f,
                        framePts2f,
                        status,
                        err
                    )

                    val referencePoints = firstFramePts2f.toList()
                    val trackedPoints = framePts2f.toList()
                    val statusList = status.toList()
                    val validReferencePoints = mutableListOf<Point>()
                    val validTrackedPoints = mutableListOf<Point>()

                    for (index in referencePoints.indices) {
                        if (statusList[index] != 0.toByte()) {
                            validReferencePoints.add(referencePoints[index])
                            validTrackedPoints.add(trackedPoints[index])
                        }
                    }

                    firstFramePtsMat.fromList(validReferencePoints)
                    framePtsMat.fromList(validTrackedPoints)
                    val transform = Calib3d.estimateAffinePartial2D(
                        framePtsMat,
                        firstFramePtsMat
                    )
                    transformation = transform
                    if (transform.empty()) continue

                    Imgproc.warpAffine(
                        inputImages[imageIndex],
                        alignedFrame,
                        transform,
                        inputImages[0].size(),
                        INTER_LANCZOS4
                    )
                    if (alignedFrame.empty()) continue

                    generatedImages.add(alignedFrame)
                    keepAlignedFrame = true
                } finally {
                    frameGray.release()
                    framePts2f.release()
                    status.release()
                    err.release()
                    firstFramePtsMat.release()
                    framePtsMat.release()
                    transformation?.release()
                    if (!keepAlignedFrame) alignedFrame.release()
                }
            }

            val alignedImages = mutableListOf(inputImages[0]).apply {
                addAll(generatedImages)
            }
            cache[cacheKey] = alignedImages
            cachedResult = true
            return Pair(alignedImages, "align")
        } finally {
            firstFramePts.release()
            firstFrameGray.release()
            firstFramePts2f.release()
            if (ownsMask) mask.release()
            if (!cachedResult) releaseMatrices(generatedImages)
        }
    }

    private fun calculateAverage(prefix: String, alignImages: Boolean): List<Mat> {
        val cacheKey = prefix + CACHE_IMAGES_AVERAGE_SUFFIX
        cache[cacheKey]?.let { return it }

        val averageImages = mutableListOf<Mat>()
        val inputImages = if (alignImages) alignImages(prefix).first else cache[prefix].orEmpty()
        val output = Mat()
        try {
            if (inputImages.size >= 2) {
                requireMatchingImageSize(inputImages, "Long exposure average")

                val floatMat = Mat()
                val emptyMask = Mat()
                try {
                    inputImages[0].convertTo(floatMat, CvType.CV_16UC3)
                    for (imageIndex in 1 until inputImages.size) {
                        Core.add(floatMat, inputImages[imageIndex], floatMat, emptyMask, CvType.CV_16UC3)
                    }
                    floatMat.convertTo(
                        output,
                        inputImages[0].type(),
                        1.0 / inputImages.size.toDouble()
                    )
                } finally {
                    floatMat.release()
                    emptyMask.release()
                }
            }

            if (!output.empty()) {
                averageImages.add(output)
            } else {
                output.release()
            }
            cache[cacheKey] = averageImages
            return averageImages
        } catch (e: Exception) {
            output.release()
            throw e
        }
    }

    private fun mergeLongExposure(prefix: String, options: MergeOptions): Pair<List<Mat>, String> {
        var resultImages: List<Mat> = listOf()

        when (options.longExposureAlgorithm) {
            Settings.LONG_EXPOSURE_AVERAGE -> {
                val averageImages = calculateAverage(prefix, options.alignImages)
                resultImages = averageImages
            }

            Settings.LONG_EXPOSURE_NEAREST_TO_AVERAGE -> {
                val averageImages = calculateAverage(prefix, options.alignImages)
                if (averageImages.isNotEmpty()) {
                    val inputImages = if (options.alignImages) {
                        cache[prefix + CACHE_IMAGES_ALIGNED_SUFFIX]
                    } else {
                        cache[prefix]
                    }
                    if (!inputImages.isNullOrEmpty()) {
                        val outputImage = Mat()
                        var keepOutput = false
                        try {
                            if (makeLongExposureNearest(inputImages, averageImages[0], outputImage) &&
                                !outputImage.empty()
                            ) {
                                resultImages = listOf(outputImage)
                                keepOutput = true
                            }
                        } finally {
                            if (!keepOutput) outputImage.release()
                        }
                    }
                }
            }

            Settings.LONG_EXPOSURE_LIGHT, Settings.LONG_EXPOSURE_DARK -> {
                val inputImages = if (options.alignImages) alignImages(prefix).first else cache[prefix].orEmpty()
                if (inputImages.isNotEmpty()) {
                    requireMatchingImageSize(inputImages, "Long exposure light/dark")
                    val outputImage = Mat()
                    var keepOutput = false
                    try {
                        if (makeLongExposureLightOrDark(
                                inputImages,
                                outputImage,
                                Settings.LONG_EXPOSURE_LIGHT == options.longExposureAlgorithm
                            ) && !outputImage.empty()
                        ) {
                            resultImages = listOf(outputImage)
                            keepOutput = true
                        }
                    } finally {
                        if (!keepOutput) outputImage.release()
                    }
                }
            }
        }

        return Pair(
            resultImages,
            "longexposure_${options.longExposureAlgorithmName}"
        )
    }

    private fun mergeHdr(prefix: String, align: Boolean): Pair<List<Mat>, String> {
        val inputImages = if (align) alignImages(prefix).first else cache[prefix].orEmpty()
        val output = Mat()

        try {
            if (inputImages.size >= 2) {
                requireMatchingImageSize(inputImages, "HDR")
                val hdrMat = Mat()
                val mergeMertens = Photo.createMergeMertens()
                try {
                    mergeMertens.process(inputImages, hdrMat)
                    if (!hdrMat.empty()) {
                        hdrMat.convertTo(output, inputImages[0].type(), 255.0)
                    }
                } finally {
                    hdrMat.release()
                    mergeMertens.clear()
                }
            }

            return if (output.empty()) {
                output.release()
                Pair(emptyList(), "hdr")
            } else {
                Pair(listOf(output), "hdr")
            }
        } catch (e: Exception) {
            output.release()
            throw e
        }
    }

    private fun mergeFocusStack(prefix: String, align: Boolean): Pair<List<Mat>, String> {
        val inputImages = if (align) alignImages(prefix).first else cache[prefix].orEmpty()
        val output = Mat()
        try {
            requireMatchingImageSize(inputImages, "Focus stacking")
            val success = inputImages.size >= 2 && makeFocusStack(inputImages, output)
            if (!success || output.empty()) {
                output.release()
                return Pair(emptyList(), "focusstack_")
            }
            return Pair(listOf(output), "focusstack_")
        } catch (e: Exception) {
            output.release()
            throw e
        }
    }

    private fun mergeImages(prefix: String, options: MergeOptions): Pair<List<Mat>, String> {
        return when (options.mergeMode) {
            Settings.MERGE_PANORAMA -> mergePanorama(prefix, options)
            Settings.MERGE_LONG_EXPOSURE -> mergeLongExposure(prefix, options)
            Settings.MERGE_HDR -> mergeHdr(prefix, options.alignImages)
            Settings.MERGE_ALIGN -> alignImages(prefix)
            Settings.MERGE_FOCUS_STACK -> mergeFocusStack(prefix, options.alignImages)
            else -> Pair(emptyList(), "")
        }
    }

    private fun requireMatchingOriginalImageSizeForPreview(options: MergeOptions) {
        if (options.alignImages) return

        val operation = when {
            options.mergeMode == Settings.MERGE_LONG_EXPOSURE &&
                options.longExposureAlgorithm in listOf(
                    Settings.LONG_EXPOSURE_AVERAGE,
                    Settings.LONG_EXPOSURE_NEAREST_TO_AVERAGE
                ) -> "Long exposure average"
            options.mergeMode == Settings.MERGE_LONG_EXPOSURE &&
                options.longExposureAlgorithm in listOf(
                    Settings.LONG_EXPOSURE_LIGHT,
                    Settings.LONG_EXPOSURE_DARK
                ) -> "Long exposure light/dark"
            options.mergeMode == Settings.MERGE_HDR -> "HDR"
            options.mergeMode == Settings.MERGE_FOCUS_STACK -> "Focus stacking"
            else -> return
        }
        requireMatchingImageSize(cache[CACHE_IMAGES].orEmpty(), operation)
    }

    private fun mergePhotosSmall() {
        if (!hasImages || maskEditing) return

        val options = captureMergeOptions()
        val sourceGeneration = imageGeneration
        val requestGeneration = ++previewGeneration
        beginWorkerOperation("Merging photos ...")
        processingHandler.post {
            if (sourceGeneration != imageGeneration || requestGeneration != previewGeneration) {
                finishWorkerOperation()
                return@post
            }

            var outputImages: List<Mat> = emptyList()
            var previewBitmap: Bitmap? = null
            var mergeError: Exception? = null

            try {
                requireMatchingOriginalImageSizeForPreview(options)
                outputImages = mergeImages(CACHE_IMAGES_SMALL, options).first
                outputImages.firstOrNull()?.let { outputImage ->
                    val bitmap = Bitmap.createBitmap(
                        outputImage.cols(),
                        outputImage.rows(),
                        Bitmap.Config.ARGB_8888
                    )
                    previewBitmap = bitmap
                    Utils.matToBitmap(outputImage, bitmap)
                }
            } catch (e: Exception) {
                mergeError = e
                Log.e(LOG_TAG, "Failed to generate merged preview", e)
                previewBitmap?.recycle()
                previewBitmap = null
            } finally {
                releaseUncachedOutputs(outputImages)
            }

            finishWorkerOperation(
                action = {
                    if (sourceGeneration == imageGeneration &&
                        requestGeneration == previewGeneration
                    ) {
                        if (mergeError is ImageSizeMismatchException) {
                            showToast(
                                mergeError.localizedMessage
                                    ?: "Input images must have the same size and type"
                            )
                            binding.imageView.setBitmap(null)
                        } else if (mergeError != null || previewBitmap == null) {
                            setBitmap(null)
                        } else {
                            setBitmap(previewBitmap)
                        }
                        if (options.mergeMode == Settings.MERGE_ALIGN && outputImages.size < 2) {
                            showToast("Failed to align images !")
                        }
                    } else {
                        previewBitmap?.recycle()
                    }
                },
                onDiscard = {
                    previewBitmap?.recycle()
                }
            )
        }
    }

    private fun mergePhotosBig() {
        if (!hasImages || maskEditing) return

        val options = captureMergeOptions()
        settings.mergeMode = options.mergeMode
        settings.panoramaProjection = options.panoramaProjection
        settings.longexposureAlgorithm = options.longExposureAlgorithm
        settings.saveProperties()

        val resolver = activity.contentResolver
        beginWorkerOperation("Merging and saving")
        processingHandler.post {
            var outputImages: List<Mat> = emptyList()
            val messages = mutableListOf<String>()
            try {
                val result = mergeImages(CACHE_IMAGES, options)
                outputImages = result.first
                if (outputImages.isEmpty()) {
                    messages.add("Failed to merge photos")
                }
                for (outputImage in outputImages) {
                    try {
                        val fileName = nextOutputFileName("${outputName}_${result.second}", resolver)
                        saveOutputImage(outputImage, fileName, resolver)
                        messages.add("Saved to: $fileName")
                    } catch (e: IOException) {
                        Log.e(LOG_TAG, "Failed to save merged image", e)
                        messages.add("Save failed: ${e.localizedMessage ?: "I/O error"}")
                    } catch (e: RuntimeException) {
                        Log.e(LOG_TAG, "Failed to save merged image", e)
                        messages.add("Save failed: ${e.localizedMessage ?: "unexpected error"}")
                    }
                }
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Failed to merge photos", e)
                messages.add("Merge failed: ${e.localizedMessage ?: "unexpected error"}")
            } finally {
                releaseUncachedOutputs(outputImages)
                finishWorkerOperation {
                    messages.forEach(::showToast)
                }
            }
        }
    }

    private fun nextOutputFileName(baseName: String, resolver: ContentResolver): String {
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
            "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?)"

        fun exists(displayName: String): Boolean {
            val cursor = resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                arrayOf(
                    displayName,
                    Settings.SAVE_RELATIVE_PATH,
                    "${Settings.SAVE_RELATIVE_PATH}/"
                ),
                null
            ) ?: throw IOException("Could not check for existing images")

            return cursor.use { it.moveToFirst() }
        }

        var candidate = "$baseName.${Settings.EXT_JPEG}"
        if (!exists(candidate)) return candidate

        for (counter in 1..998) {
            candidate = "${baseName}_${"%03d".format(counter)}.${Settings.EXT_JPEG}"
            if (!exists(candidate)) return candidate
        }

        throw IOException("Could not find an available filename")
    }

    private fun saveOutputImage(outputImage: Mat, fileName: String, resolver: ContentResolver) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Settings.SAVE_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create an image in Pictures")
        var published = false

        try {
            val bitmap = Bitmap.createBitmap(
                outputImage.width(),
                outputImage.height(),
                Bitmap.Config.ARGB_8888
            )
            try {
                Utils.matToBitmap(outputImage, bitmap)
                val outputStream = resolver.openOutputStream(uri)
                    ?: throw IOException("Could not open the new image for writing")
                outputStream.use {
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, settings.jpegQuality, it)) {
                        throw IOException("Could not encode the merged image")
                    }
                }
            } finally {
                bitmap.recycle()
            }

            firstSourceUri?.let { sourceUri ->
                ExifTools.copyExif(resolver, sourceUri, uri)
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, publishValues, null, null) != 1) {
                throw IOException("Could not publish the merged image")
            }
            published = true
        } finally {
            if (!published) {
                resolver.delete(uri, null, null)
            }
        }
    }

    private fun setBitmap(bitmap: Bitmap?) {
        if (null != bitmap) {
            binding.imageView.setBitmap(bitmap)
        } else {
            showToast("Failed to merge photos")
            binding.imageView.setBitmap(null)
        }
    }

    private fun cleanUpAlignedImages() {
        processingHandler.post {
            removeCacheEntriesAndRelease(
                listOf(
                    CACHE_IMAGES + CACHE_IMAGES_ALIGNED_SUFFIX,
                    CACHE_IMAGES_SMALL + CACHE_IMAGES_ALIGNED_SUFFIX,
                    CACHE_IMAGES + CACHE_IMAGES_AVERAGE_SUFFIX,
                    CACHE_IMAGES_SMALL + CACHE_IMAGES_AVERAGE_SUFFIX
                )
            )
        }
    }

    private fun editMask() {
        if (!hasImages || !binding.checkBoxAlign.isChecked || maskEditing) return
        maskEditing = true
        previewGeneration++
        val sourceGeneration = imageGeneration

        processingHandler.post {
            try {
                if (sourceGeneration != imageGeneration) {
                    postToUi { maskEditing = false }
                    return@post
                }

                val images = cache[CACHE_IMAGES]
                if (images.isNullOrEmpty()) {
                    postToUi { maskEditing = false }
                    return@post
                }

                val maskKey = CACHE_IMAGES + CACHE_MASK_SUFFIX
                val smallMaskKey = CACHE_IMAGES_SMALL + CACHE_MASK_SUFFIX
                val oldMask = cache[maskKey]?.firstOrNull()
                val hadReusableMask = oldMask != null && !oldMask.empty()
                val mask = if (oldMask == null || oldMask.empty()) {
                    Mat.zeros(images[0].rows(), images[0].cols(), CvType.CV_8UC1)
                } else {
                    oldMask
                }
                if (mask !== oldMask) {
                    val smallMask = createSmallImage(mask, true)
                    val oldEntries = (cache[maskKey] ?: emptyList()) +
                        (cache[smallMaskKey] ?: emptyList())
                    cache[maskKey] = mutableListOf(mask)
                    cache[smallMaskKey] = mutableListOf(smallMask)
                    releaseMatrices(oldEntries.filterNot { it === mask || it === smallMask })
                }

                var imageBitmap: Bitmap? = null
                var maskBitmap: Bitmap? = null
                try {
                    val createdImageBitmap = Bitmap.createBitmap(
                        images[0].cols(),
                        images[0].rows(),
                        Bitmap.Config.ARGB_8888
                    )
                    imageBitmap = createdImageBitmap
                    val createdMaskBitmap = Bitmap.createBitmap(
                        mask.cols(),
                        mask.rows(),
                        Bitmap.Config.ARGB_8888
                    )
                    maskBitmap = createdMaskBitmap
                    Utils.matToBitmap(images[0], createdImageBitmap)
                    Utils.matToBitmap(mask, createdMaskBitmap)
                } catch (e: Exception) {
                    imageBitmap?.recycle()
                    maskBitmap?.recycle()
                    throw e
                }

                val preparedImageBitmap = checkNotNull(imageBitmap)
                val preparedMaskBitmap = checkNotNull(maskBitmap)
                mainHandler.post {
                    if (isAdded && view != null && sourceGeneration == imageGeneration) {
                        MaskEditFragment.show(
                            activity,
                            images[0],
                            preparedImageBitmap,
                            preparedMaskBitmap,
                            onOKListener = { editedMaskBitmap ->
                                val accepted = processingHandler.post {
                                    var updateSucceeded = false
                                    try {
                                        updateMaskFromBitmap(
                                            editedMaskBitmap,
                                            images[0],
                                            mask,
                                            maskKey,
                                            smallMaskKey
                                        )
                                        updateSucceeded = true
                                    } catch (e: Exception) {
                                        Log.e(LOG_TAG, "Could not apply edited mask", e)
                                        if (!editedMaskBitmap.isRecycled) editedMaskBitmap.recycle()
                                    } finally {
                                        mainHandler.post {
                                            maskEditing = false
                                            if (updateSucceeded && isAdded && view != null) {
                                                cleanUpAlignedImages()
                                                mergePhotosSmall()
                                            } else if (isAdded && view != null) {
                                                showToast("Could not save edited mask")
                                            }
                                        }
                                    }
                                }
                                if (!accepted && !editedMaskBitmap.isRecycled) {
                                    editedMaskBitmap.recycle()
                                }
                            },
                            onCancelListener = {
                                if (!hadReusableMask) {
                                    processingHandler.post {
                                        removeCacheEntriesAndRelease(listOf(maskKey, smallMaskKey))
                                    }
                                }
                                maskEditing = false
                            }
                        )
                    } else {
                        maskEditing = false
                        preparedImageBitmap.recycle()
                        preparedMaskBitmap.recycle()
                    }
                }
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Could not open mask editor", e)
                postToUi {
                    maskEditing = false
                    showToast("Could not open mask editor")
                }
            }
        }
    }

    private fun updateMaskFromBitmap(
        bitmap: Bitmap,
        image: Mat,
        mask: Mat,
        maskKey: String,
        smallMaskKey: String
    ) {
        val maskRgba = Mat()
        val channels = mutableListOf<Mat>()
        try {
            Utils.bitmapToMat(bitmap, maskRgba)
            Core.split(maskRgba, channels)
            val maskChannel = channels[0]
            if (Core.countNonZero(maskChannel) == 0) {
                removeCacheEntriesAndRelease(listOf(maskKey, smallMaskKey))
            } else {
                if (mask.empty()) mask.create(image.rows(), image.cols(), CvType.CV_8UC1)
                maskChannel.copyTo(mask)

                val oldSmallMask = cache[smallMaskKey].orEmpty()
                val smallMask = createSmallImage(mask, true)
                cache[smallMaskKey] = mutableListOf(smallMask)
                releaseMatrices(oldSmallMask.filterNot { it === mask || it === smallMask })
            }
        } finally {
            releaseMatrices(channels)
            maskRgba.release()
            bitmap.recycle()
        }
    }

    override fun onDestroyView() {
        if (::binding.isInitialized) binding.imageView.setBitmap(null)
        super.onDestroyView()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = MainFragmentBinding.inflate(inflater)

        binding.spinnerMerge.onItemSelectedListener = listenerOnItemSelectedListener
        binding.panoramaProjection.onItemSelectedListener = listenerOnItemSelectedListener
        binding.longexposureAlgorithm.onItemSelectedListener = listenerOnItemSelectedListener

        binding.spinnerMerge.setSelection( if (settings.mergeMode >= binding.spinnerMerge.adapter.count) 0 else settings.mergeMode )
        binding.panoramaProjection.setSelection( if (settings.panoramaProjection >= binding.panoramaProjection.adapter.count) 0 else settings.panoramaProjection )
        binding.longexposureAlgorithm.setSelection( if (settings.longexposureAlgorithm >= binding.longexposureAlgorithm.adapter.count) 0 else settings.longexposureAlgorithm )

        binding.checkBoxAlign.setOnCheckedChangeListener { _, isChecked ->
            binding.btnEditMask.isEnabled = isChecked
            cleanUpAlignedImages()
            mergePhotosSmall()
        }
        binding.btnEditMask.setOnClickListener { editMask() }

        if (activity.intent?.action == Intent.ACTION_SEND_MULTIPLE && activity.intent.type?.startsWith("image/") == true) {
            activity.intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)?.let { list ->
                val uriList = mutableListOf<Uri>()
                list.forEach { uriList.add( it as Uri) }
                loadImages( uriList.toList() )
            }
        }

        setHasOptionsMenu(true)

        return binding.root
    }
}