package app.grapheneos.camera.ui.activities

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.util.Range
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModelProvider
import app.grapheneos.camera.R
import app.grapheneos.camera.databinding.ReceiveFileBinding
import app.grapheneos.camera.receive.DecoderClient
import app.grapheneos.camera.receive.ExposureController
import app.grapheneos.camera.receive.ReceiveSession
import app.grapheneos.camera.receive.ReceiveViewModel
import app.grapheneos.camera.receive.ReceivedFileStore
import app.grapheneos.camera.receive.TransferAnalyzer
import com.google.android.material.snackbar.Snackbar
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class ReceiveFileActivity : AppCompatActivity() {
    private lateinit var binding: ReceiveFileBinding
    private lateinit var model: ReceiveViewModel
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "qr-camera") }
    private val exposure = AtomicReference<ExposureController?>(null)
    private var provider: ProcessCameraProvider? = null
    private var config: SessionConfig? = null
    private var analysis: ImageAnalysis? = null
    private var analyzer: TransferAnalyzer? = null
    private var camera: Camera? = null
    private var started = false
    private var bindingCamera = false
    private var cameraRequest = 0
    private var focusLocked = false
    private var permissionPending = false

    private val permission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        permissionPending = false
        if (it) bindCamera() else finish()
    }

    private val openInFiles = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode != RESULT_OK) launchDirectly(share = false)
    }

    private val shareInFiles = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode != RESULT_OK) launchDirectly(share = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ReceiveFileBinding.inflate(layoutInflater)
        setContentView(binding.root)
        model = ViewModelProvider(this, ReceiveViewModel.Factory(applicationContext))[
            ReceiveViewModel::class.java
        ]
        setSupportActionBar(binding.appBar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.appBar.setNavigationIcon(R.drawable.back)
        binding.appBar.setNavigationOnClickListener { finish() }
        binding.preview.implementationMode = PreviewView.ImplementationMode.PERFORMANCE
        binding.preview.scaleType = PreviewView.ScaleType.FIT_CENTER
        binding.preview.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                focus(event.x, event.y)
                view.performClick()
            }
            true
        }
        binding.preview.setOnClickListener {
            if (!binding.preview.isInTouchMode) {
                focus(binding.preview.width / 2f, binding.preview.height / 2f)
            }
        }
        binding.detail.setOnClickListener {
            stopCamera()
            model.toggleDetail()
        }
        binding.restart.setOnClickListener { restart() }
        binding.another.setOnClickListener { restart() }
        binding.done.setOnClickListener { finish() }
        binding.showDetails.setOnClickListener { model.toggleDetails() }
        binding.retry.setOnClickListener { retry() }
        binding.open.setOnClickListener { launchSavedFile(share = false) }
        binding.share.setOnClickListener { launchSavedFile(share = true) }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutouts = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                maxOf(bars.left, cutouts.left), 0,
                maxOf(bars.right, cutouts.right), maxOf(bars.bottom, cutouts.bottom)
            )
            binding.appBar.setPadding(0, maxOf(bars.top, cutouts.top), 0, 0)
            insets
        }
        model.state.observe(this, ::render)
    }

    override fun onStart() {
        super.onStart()
        started = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (hasPermission()) {
            bindCamera()
        } else if (!permissionPending) {
            permissionPending = true
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onStop() {
        started = false
        stopCamera()
        model.decoder.release()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }

    override fun onDestroy() {
        stopCamera()
        dispatcher.shutdown()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        stopCamera()
        binding.appBar.setTitle(R.string.receive_file)
        render(model.state.value!!)
        ViewCompat.requestApplyInsets(binding.root)
        binding.root.post { bindCamera() }
    }

    private fun hasPermission(): Boolean = ContextCompat.checkSelfPermission(
        this, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    private fun bindCamera() {
        if (!started || !hasPermission() || bindingCamera) return
        val state = model.state.value!!
        if (state.transfer.done != null || state.cameraFailed ||
            state.decoder == DecoderClient.Status.FAILED) return
        if (config?.let { provider?.isBound(it) } == true) return
        stopCamera()
        bindingCamera = true
        val ticket = ++cameraRequest
        model.decoder.connect()
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!started || ticket != cameraRequest) return@addListener
            try {
                provider = future.get()
                startSession(provider!!)
            } catch (_: Exception) {
                stopCamera()
                model.setCameraFailed(true)
            } finally {
                if (ticket == cameraRequest) bindingCamera = false
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startSession(provider: ProcessCameraProvider) {
        val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }
        val target = if (model.state.value!!.detail) DETAIL_SIZE else STANDARD_SIZE
        val rotation = binding.preview.display?.rotation ?: Surface.ROTATION_0
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(
                        target, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    ))
                    .build()
            )
            .setTargetRotation(rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_BLOCK_PRODUCER)
            .setImageQueueDepth(model.workers + 2)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
        this.analysis = analysis
        val decoder = TransferAnalyzer(
            model.workers, model.decoder, model.session::submit, model.session::reportCapture
        ) { exposure.get()?.onFrame(it) }
        analyzer = decoder
        analysis.setAnalyzer(dispatcher, decoder)
        val preview = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build())
            .setTargetRotation(rotation)
            .build()
        preview.setSurfaceProvider(binding.preview.surfaceProvider)
        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                exposure.get()?.onCaptureResult(result)
            }
        }
        fun sessionConfig(rate: Range<Int>?): SessionConfig =
            SessionConfig.Builder(preview, analysis)
                .apply { if (rate != null) setFrameRateRange(rate) }
                .camera2Interop { setRepeatingCaptureCallback(Executor { it.run() }, callback) }
                .build()
        val plain = sessionConfig(null)
        val ranges = runCatching {
            provider.getCameraInfo(selector).getSupportedFrameRateRanges(plain)
        }.getOrNull().orEmpty()
        val usable = ranges.filter { it.upper in 24..60 }
        var rate = usable.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
        config = rate?.let { sessionConfig(it) } ?: plain
        val bound = try {
            provider.bindToLifecycle(this, selector, config!!)
        } catch (_: Exception) {
            unbindSession()
            rate = null
            config = plain
            provider.bindToLifecycle(this, selector, plain)
        }
        camera = bound
        exposure.set(runCatching { ExposureController.create(bound, rate) }.getOrNull())
        focusLocked = false
        binding.focusHint.setText(R.string.receive_focus_hint)
    }

    private fun unbindSession() {
        exposure.getAndSet(null)?.release()
        val ownConfig = config
        config = null
        camera = null
        if (ownConfig != null) provider?.unbind(ownConfig)
    }

    private fun stopCamera() {
        cameraRequest++
        bindingCamera = false
        analyzer?.shutdown()
        analyzer = null
        analysis?.clearAnalyzer()
        analysis = null
        unbindSession()
        focusLocked = false
    }

    private fun focus(x: Float, y: Float) {
        val camera = camera ?: return
        val point = binding.preview.meteringPointFactory.createPoint(x, y)
        val result = camera.cameraControl.startFocusAndMetering(
            FocusMeteringAction.Builder(
                point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            ).disableAutoCancel().build()
        )
        val ticket = cameraRequest
        result.addListener({
            if (ticket != cameraRequest) return@addListener
            focusLocked = runCatching { result.get().isFocusSuccessful }.getOrDefault(false)
            binding.focusHint.setText(if (focusLocked) R.string.receive_focus_locked else
                R.string.receive_focus_hint)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun restart() {
        stopCamera()
        model.restart()
        if (model.state.value!!.decoder == DecoderClient.Status.FAILED) model.decoder.retry()
        bindCamera()
    }

    private fun retry() {
        val state = model.state.value!!
        when {
            state.saveFailed -> model.retrySave()
            state.transfer.error != null -> restart()
            state.decoder == DecoderClient.Status.FAILED -> model.decoder.retry()
            else -> {
                stopCamera()
                model.setCameraFailed(false)
                bindCamera()
            }
        }
    }

    private fun render(state: ReceiveViewModel.State) {
        val transfer = state.transfer
        if (transfer.done != null) {
            stopCamera()
            model.decoder.release()
        } else if (state.decoder == DecoderClient.Status.FAILED) {
            stopCamera()
        } else {
            bindCamera()
        }
        val failure = when {
            state.saveFailed -> R.string.receive_error_save
            transfer.error != null -> when (transfer.error) {
                ReceiveSession.Error.MALFORMED_HEADER -> R.string.receive_error_header
                ReceiveSession.Error.CHECKSUM_MISMATCH -> R.string.receive_error_checksum
                ReceiveSession.Error.DECOMPRESSION_FAILED -> R.string.receive_error_decompress
                ReceiveSession.Error.DECODING_FAILED -> R.string.receive_error_assemble
            }
            transfer.done != null -> null
            state.decoder == DecoderClient.Status.FAILED -> R.string.receive_error_decoder
            state.cameraFailed -> R.string.receive_error_camera
            else -> null
        }
        val saved = state.saved
        binding.title.text = when {
            saved != null -> getString(R.string.receive_done_title)
            transfer.hasStream -> transfer.fileName?.takeIf { it.isNotEmpty() }
                ?: getString(R.string.receive_receiving)
            transfer.announced != null -> transfer.announced.fileName.ifEmpty {
                getString(R.string.receive_file)
            }
            else -> getString(R.string.receive_point_camera)
        }
        val message = when {
            failure != null -> failure
            transfer.done != null && saved == null -> R.string.receive_saving
            transfer.solving -> R.string.receive_solving
            !transfer.hasStream && transfer.announced != null -> R.string.receive_waiting
            !transfer.hasStream -> R.string.receive_point_camera_hint
            else -> null
        }
        binding.message.isVisible = message != null
        if (message != null) binding.message.setText(message)
        binding.retry.isVisible = failure != null
        binding.progress.isVisible = transfer.hasStream && saved == null && failure == null
        binding.progress.isIndeterminate = transfer.solving || state.saving
        if (!binding.progress.isIndeterminate) {
            binding.progress.setProgressCompat((transfer.progress * 1000).toInt(), true)
        }
        binding.fileSize.isVisible = transfer.hasStream && saved == null
        binding.incoming.isVisible = transfer.hasStream && transfer.done == null
        val size = if (transfer.originalSize > 0) fileSize(transfer.originalSize.toLong()) else
            getString(R.string.receive_unknown_value)
        binding.fileSize.text = row(R.string.receive_file_size, if (transfer.compressed) {
            getString(R.string.receive_file_size_packed, size)
        } else size)
        binding.incoming.text = row(R.string.receive_incoming, rate(transfer.bytesPerSecond))
        binding.completed.isVisible = saved != null
        if (saved != null) {
            val done = transfer.done!!
            binding.savedPath.text = getString(R.string.receive_saved_path, saved.name)
            binding.verified.text = getString(
                R.string.receive_verified, fileSize(done.size.toLong()), done.seconds,
                rate(if (done.seconds > 0.0) done.size / done.seconds else 0.0)
            )
        }
        binding.controls.isVisible = transfer.done == null
        binding.detail.text = if (state.detail) {
            getString(R.string.receive_detail, DETAIL_SIZE.width)
        } else {
            getString(R.string.receive_standard, STANDARD_SIZE.width)
        }
        binding.focusHint.setText(if (focusLocked) R.string.receive_focus_locked else
            R.string.receive_focus_hint)
        binding.showDetails.setText(if (state.detailsShown) R.string.receive_hide_details else
            R.string.receive_show_details)
        binding.details.isVisible = state.detailsShown
        if (state.detailsShown) renderDetails(transfer)
    }

    private fun renderDetails(state: ReceiveSession.State) {
        val capture = state.capture
        binding.details.text = listOf(
            row(R.string.receive_symbols, if (state.solving) {
                getString(R.string.receive_solving)
            } else {
                getString(R.string.receive_symbols_value, state.codesNew, state.blockCount)
            }),
            row(R.string.receive_repeated, state.codesRepeated.toString()),
            row(R.string.receive_camera, if (capture.width == 0) {
                getString(R.string.receive_camera_starting)
            } else {
                getString(R.string.receive_camera_value,
                    capture.width, capture.height, capture.cameraFps)
            }),
            row(R.string.receive_decoding, resources.getQuantityString(
                R.plurals.receive_decoding_value, capture.workers,
                capture.decodesPerSecond, capture.decodeMillis, capture.workers
            )),
            row(R.string.receive_codes_per_frame,
                getString(R.string.receive_codes_per_frame_value, capture.codesPerCapture)),
            row(R.string.receive_skipped,
                getString(R.string.receive_skipped_value, capture.skipped * 100f))
        ).joinToString("\n")
    }

    private fun row(label: Int, value: String): String = "${getString(label)}: $value"
    private fun fileSize(bytes: Long): String = Formatter.formatFileSize(this, bytes)
    private fun rate(bytes: Double): String =
        getString(R.string.receive_rate, fileSize(bytes.toLong().coerceAtLeast(0)))

    private fun launchSavedFile(share: Boolean) {
        val saved = model.state.value?.saved ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val options = ActivityOptionsCompat.makeBasic().setShareIdentityEnabled(true)
            val launcher = if (share) shareInFiles else openInFiles
            try {
                launcher.launch(ReceivedFileStore.documentsUiIntent(saved, share), options)
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        launchDirectly(share)
    }

    private fun launchDirectly(share: Boolean) {
        val saved = model.state.value?.saved ?: return
        val fallback = if (share) {
            Intent.createChooser(
                ReceivedFileStore.shareIntent(saved), getText(R.string.receive_share)
            )
        } else {
            ReceivedFileStore.openIntent(saved)
        }
        if (!tryLaunch(fallback)) {
            Snackbar.make(binding.root, R.string.receive_error_open, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun tryLaunch(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private companion object {
        val STANDARD_SIZE = Size(1280, 960)
        val DETAIL_SIZE = Size(1920, 1440)
    }
}
