package com.cosmos.unreddit.ui.mediaviewer

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.navigation.fragment.navArgs
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.cosmos.unreddit.R
import com.cosmos.unreddit.data.model.GalleryMedia
import com.cosmos.unreddit.data.model.MediaType
import com.cosmos.unreddit.data.model.Resource
import com.cosmos.unreddit.data.worker.MediaDownloadWorker
import com.cosmos.unreddit.databinding.FragmentMediaViewerBinding
import com.cosmos.unreddit.ui.common.FullscreenBottomSheetFragment
import com.cosmos.unreddit.util.extension.betterSmoothScrollToPosition
import com.cosmos.unreddit.util.extension.clearWindowInsetsListener
import com.cosmos.unreddit.util.extension.getRecyclerView
import com.cosmos.unreddit.util.extension.isPermissionGranted
import com.cosmos.unreddit.util.extension.launchRepeat
import com.cosmos.unreddit.util.extension.parcelableArrayList
import com.cosmos.unreddit.util.extension.serializable
import com.cosmos.unreddit.util.extension.showWithAlpha
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.cosmos.unreddit.util.LinkUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.buffer
import okio.sink
import java.io.File
import java.io.IOException

@AndroidEntryPoint
class MediaViewerFragment : FullscreenBottomSheetFragment() {

    private var _binding: FragmentMediaViewerBinding? = null
    private val binding get() = _binding!!

    private val viewerViewModel: MediaViewerViewModel by viewModels()

    private val args: MediaViewerFragmentArgs by navArgs()

    // Flag to check if fragment was open from FragmentManager or Navigation
    private var isLegacyNavigation: Boolean = false

    private lateinit var mediaAdapter: MediaViewerAdapter
    private lateinit var thumbnailAdapter: MediaViewerThumbnailAdapter

    private var wasPlaying: Boolean = false

    private val requestStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            downloadMedia()
        } else {
            Snackbar.make(
                binding.root,
                R.string.snackbar_permission_storage_denied_message,
                Snackbar.LENGTH_SHORT
            ).show()
        }
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Download media regardless of the result
        downloadMedia()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleArguments()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentMediaViewerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        behavior?.skipCollapsed = true

        showSystemBars(false)

        applyInsets()

        initRecyclerView()
        initViewPager()
        bindViewModel()
        binding.run {
            buttonDownload.setOnClickListener { requestMediaDownload() }
            buttonShare.setOnClickListener { showShareDialog() }
            infoRetry.setActionClickListener { retry() }
        }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { rootView, windowInsets ->
            windowInsets.displayCutout?.let { cutout ->
                binding.run {
                    infoRetry.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        topMargin += cutout.safeInsetTop
                    }

                    controls.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        topMargin += cutout.safeInsetTop
                    }

                    pageCounter.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        topMargin += cutout.safeInsetTop
                    }
                }
            }

            rootView.clearWindowInsetsListener()

            windowInsets
        }
    }

    private fun bindViewModel() {
        launchRepeat(Lifecycle.State.STARTED) {
            launch {
                viewerViewModel.media.collect {
                    binding.loadingCradle.isVisible = it is Resource.Loading
                    when (it) {
                        is Resource.Success -> bindMedia(it.data)
                        is Resource.Error -> handleError(it.code)
                        is Resource.Loading -> {
                            // ignore
                        }
                    }
                }
            }

            launch {
                viewerViewModel.selectedPage.collect {
                    binding.listThumbnails.betterSmoothScrollToPosition(it)
                    thumbnailAdapter.selectItem(it)
                    binding.textPageCurrent.text = it.plus(1).toString()
                }
            }
        }
    }

    private fun initRecyclerView() {
        thumbnailAdapter = MediaViewerThumbnailAdapter(this::onThumbnailClick)
        binding.listThumbnails.apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            adapter = thumbnailAdapter
        }
    }

    private fun initViewPager() {
        val muteVideo = runBlocking(kotlinx.coroutines.Dispatchers.IO) { viewerViewModel.isVideoMuted.first() }

        mediaAdapter = MediaViewerAdapter(
            requireContext(),
            muteVideo,
            onMediaClick = {
                viewerViewModel.hideControls = !viewerViewModel.hideControls
                showControls(!viewerViewModel.hideControls)
            },
            showControls = { show ->
                if (!show || !viewerViewModel.hideControls) {
                    showControls(show)
                }
            },
            hasAudio = {
                binding.buttonMute.isVisible = it
            }
        )

        binding.buttonMute.run {
            isChecked = muteVideo
            setOnCheckedChangeListener { _, isMuted -> muteAudio(isMuted) }
        }

        binding.viewPager.apply {
            adapter = mediaAdapter
            getRecyclerView()?.overScrollMode = RecyclerView.OVER_SCROLL_NEVER
            getRecyclerView()?.isNestedScrollingEnabled = false
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    super.onPageSelected(position)
                    viewerViewModel.setSelectedPage(position)
                    mediaAdapter.setActivePage(position)
                }
            })
        }
    }

    private fun onThumbnailClick(position: Int) {
        binding.viewPager.currentItem = position
    }

    private fun handleArguments() {
        if (args.images != null) {
            viewerViewModel.setMedia(args.images!!.toList())
        } else if (args.link != null && args.type != MediaType.NO_MEDIA) {
            viewerViewModel.loadMedia(args.link!!, args.type)
        } else {
            arguments?.let { bundle ->
                if (bundle.containsKey(BUNDLE_KEY_IMAGES)) {
                    val images = bundle.parcelableArrayList<GalleryMedia>(BUNDLE_KEY_IMAGES)
                    if (images != null) {
                        viewerViewModel.setMedia(images.toList())
                    }
                } else if (bundle.containsKey(BUNDLE_KEY_LINK)) {
                    val link = bundle.getString(BUNDLE_KEY_LINK, "")
                    val type = bundle.serializable(BUNDLE_KEY_TYPE) ?: MediaType.LINK
                    viewerViewModel.loadMedia(link, type)
                }
                isLegacyNavigation = true
            }
        }
    }

    private fun bindMedia(media: List<GalleryMedia>) {
        if (media.size > 1) {
            thumbnailAdapter.submitData(media)
            binding.textPageCount.text = media.size.toString()
        }
        mediaAdapter.submitData(media)
    }

    private fun muteAudio(shouldMute: Boolean) {
        val currentItemPosition = viewerViewModel.selectedPage.value
        val videoViewHolder = binding.viewPager
            .getRecyclerView()
            ?.findViewHolderForAdapterPosition(currentItemPosition)
                as? MediaViewerAdapter.VideoViewHolder

        videoViewHolder?.muteAudio(shouldMute)

        mediaAdapter.muteVideo = shouldMute

        viewerViewModel.setMuted(shouldMute)
    }

    private fun requestMediaDownload() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestNotificationPermission()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // No need to request storage permission on Android 10+
            downloadMedia()
        } else {
            requestStoragePermission()
        }
    }

    private fun requestStoragePermission() {
        when {
            isPermissionGranted(Manifest.permission.WRITE_EXTERNAL_STORAGE) -> {
                downloadMedia()
            }
            shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE) -> {
                Snackbar.make(
                    binding.root,
                    R.string.snackbar_permission_storage_request_message,
                    Snackbar.LENGTH_INDEFINITE
                ).setAction(R.string.ok) {
                    requestStoragePermissionLauncher
                        .launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }.show()
            }
            else -> {
                requestStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun requestNotificationPermission() {
        if (!isPermissionGranted(Manifest.permission.POST_NOTIFICATIONS) ||
            shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            downloadMedia()
        }
    }

    private fun downloadMedia() {
        val page = viewerViewModel.selectedPage.value

        val media = mediaAdapter.getItem(page)
        media?.let {
            MediaDownloadWorker.enqueueWork(
                requireContext().applicationContext,
                it.url,
                it.type
            )

            Toast.makeText(
                requireContext(),
                R.string.toast_download_started,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun showShareDialog() {
        val options = arrayOf(
            getString(R.string.share_option_file),
            getString(R.string.share_option_link)
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.share_dialog_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> shareMediaFileDirectly()
                    1 -> shareMediaLink()
                }
            }
            .show()
    }

    private fun shareMediaLink() {
        val page = viewerViewModel.selectedPage.value
        val media = mediaAdapter.getItem(page) ?: return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, media.url)
        }
        startActivity(Intent.createChooser(shareIntent, getString(R.string.share_dialog_title)))
    }

    private fun shareMediaFileDirectly() {
        val page = viewerViewModel.selectedPage.value
        val media = mediaAdapter.getItem(page) ?: return

        binding.loadingCradle.isVisible = true

        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val resolved = LinkUtil.resolveMediaUrls(media.url, Dispatchers.IO)
                    val videoUrl = resolved.videoUrl
                    val audioUrl = resolved.audioUrl

                    val tempShareDir = File(requireContext().cacheDir, "temp_share")
                    if (!tempShareDir.exists()) {
                        tempShareDir.mkdirs()
                    } else {
                        tempShareDir.listFiles()?.forEach { it.delete() }
                    }

                    val extension = MimeTypeMap.getFileExtensionFromUrl(videoUrl).ifEmpty {
                        if (audioUrl != null || media.type == GalleryMedia.Type.VIDEO) "mp4" else "jpg"
                    }
                    val finalFile = File(tempShareDir, "share_${System.currentTimeMillis()}.$extension")

                    val client = OkHttpClient()
                    if (audioUrl != null) {
                        val tempVideoFile = File(tempShareDir, "temp_video.mp4")
                        val tempAudioFile = File(tempShareDir, "temp_audio.mp4")
                        try {
                            val videoRequest = Request.Builder().url(videoUrl).header("User-Agent", LinkUtil.USER_AGENT).build()
                            client.newCall(videoRequest).execute().use { response ->
                                if (!response.isSuccessful) throw IOException("Failed to download video")
                                tempVideoFile.sink().buffer().use { sink ->
                                    response.body?.source()?.let { source -> sink.writeAll(source) }
                                }
                            }

                            val audioRequest = Request.Builder().url(audioUrl).header("User-Agent", LinkUtil.USER_AGENT).build()
                            client.newCall(audioRequest).execute().use { response ->
                                if (!response.isSuccessful) throw IOException("Failed to download audio")
                                tempAudioFile.sink().buffer().use { sink ->
                                    response.body?.source()?.let { source -> sink.writeAll(source) }
                                }
                            }

                            LinkUtil.muxAudioVideo(tempVideoFile, tempAudioFile, finalFile)
                        } finally {
                            tempVideoFile.delete()
                            tempAudioFile.delete()
                        }
                    } else {
                        val request = Request.Builder().url(videoUrl).header("User-Agent", LinkUtil.USER_AGENT).build()
                        client.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) throw IOException("Failed to download media")
                            finalFile.sink().buffer().use { sink ->
                                response.body?.source()?.let { source -> sink.writeAll(source) }
                            }
                        }
                    }

                    val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
                    finalFile to mimeType
                }
            }

            binding.loadingCradle.isVisible = false

            result.onSuccess { (file, mimeType) ->
                runCatching {
                    val authority = "${requireContext().packageName}.fileprovider"
                    val uri = FileProvider.getUriForFile(requireContext(), authority, file)
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.share_dialog_title)))
                }.onFailure {
                    Toast.makeText(requireContext(), R.string.share_error_failed, Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                Toast.makeText(requireContext(), R.string.share_error_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleError(code: Int?) {
        when (code) {
            403, 404 -> showNotFoundDialog()
            else -> showRetryBar()
        }
    }

    private fun retry() {
        if (args.link != null) {
            viewerViewModel.loadMedia(args.link!!, args.type, true)
        } else {
            val link = arguments?.getString(BUNDLE_KEY_LINK)
            val type = arguments?.serializable<MediaType>(BUNDLE_KEY_TYPE)
            if (link != null && type != null) {
                viewerViewModel.loadMedia(link, type, true)
            }
        }
    }

    private fun showRetryBar() {
        if (!binding.infoRetry.isVisible) {
            binding.infoRetry.show()
        }
    }

    private fun showNotFoundDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_media_not_found_title)
            .setMessage(R.string.dialog_media_not_found_body)
            .setPositiveButton(R.string.dialog_ok) { _, _ -> dismiss() }
            .setCancelable(false)
            .show()
    }

    private fun showSystemBars(show: Boolean) {
        dialog?.window?.let { window ->
            val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)

            windowInsetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

            if (show) {
                windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
            } else {
                windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun showControls(show: Boolean) {
        val duration = 250L

        binding.run {
            controls.isVisible = true

            if (viewerViewModel.isMultiMedia.value) {
                if (pageCounter.isVisible != show) {
                    pageCounter.showWithAlpha(show, duration)
                }

                if (listThumbnails.isVisible != show) {
                    listThumbnails.showWithAlpha(show, duration)
                }
            }
        }
    }

    override fun getTheme(): Int {
        return R.style.ThemeOverlay_App_BottomSheetDialog_MediaViewer
    }

    override fun onPause() {
        super.onPause()
        if (_binding != null) {
            val currentItemPosition = viewerViewModel.selectedPage.value
            val videoViewHolder = binding.viewPager
                .getRecyclerView()
                ?.findViewHolderForAdapterPosition(currentItemPosition)
                    as? MediaViewerAdapter.VideoViewHolder

            wasPlaying = videoViewHolder?.isPlaying() == true
            mediaAdapter.pauseAll()
        }
    }

    override fun onResume() {
        super.onResume()
        if (wasPlaying && _binding != null) {
            val currentItemPosition = viewerViewModel.selectedPage.value
            val videoViewHolder = binding.viewPager
                .getRecyclerView()
                ?.findViewHolderForAdapterPosition(currentItemPosition)
                    as? MediaViewerAdapter.VideoViewHolder
            videoViewHolder?.play()
            wasPlaying = false
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        showSystemBars(true)
        mediaAdapter.clear()
        wasPlaying = false
        _binding = null
    }

    companion object {
        const val TAG = "ImageViewerFragment"

        private const val BUNDLE_KEY_IMAGES = "BUNDLE_KEY_IMAGES"
        private const val BUNDLE_KEY_LINK = "BUNDLE_KEY_LINK"
        private const val BUNDLE_KEY_TYPE = "BUNDLE_KEY_TYPE"

        fun newInstance(images: List<GalleryMedia>) = MediaViewerFragment().apply {
            arguments = Bundle().apply {
                putParcelableArrayList(BUNDLE_KEY_IMAGES, ArrayList(images))
            }
        }

        fun newInstance(link: String, type: MediaType) = MediaViewerFragment().apply {
            arguments = bundleOf(
                BUNDLE_KEY_LINK to link,
                BUNDLE_KEY_TYPE to type
            )
        }
    }
}
