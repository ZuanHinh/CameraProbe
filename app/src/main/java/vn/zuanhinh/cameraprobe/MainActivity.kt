package vn.zuanhinh.cameraprobe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.atan
import kotlin.math.hypot

/**
 * Camera Probe: kiểm tra xem một máy Android 10 có thể chạy 2 luồng camera (chọn theo ID:
 * 0 chính, 2 siêu rộng, 3 tele, 4 đen trắng — bảng của Huawei P50 Pro) trong CÙNG một phiên
 * chụp hay không (để chuyển ống kính không bị đen màn hình), đồng thời đo thời gian chuyển
 * theo cách đóng/mở camera truyền thống.
 */
class MainActivity : Activity() {

    private lateinit var cameraManager: CameraManager
    private lateinit var camThread: HandlerThread
    private lateinit var camHandler: Handler
    private lateinit var camExecutor: Executor
    private val main = Handler(Looper.getMainLooper())

    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var tv1: TextureView
    private lateinit var tv2: TextureView
    private lateinit var label1: TextView
    private lateinit var label2: TextView
    private val log = StringBuilder()
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // Camera state (only touched on camHandler thread).
    private var dev1: CameraDevice? = null
    private var dev2: CameraDevice? = null
    private var sess1: CameraCaptureSession? = null
    private var sess2: CameraCaptureSession? = null
    private var surf1: Surface? = null
    private var surf2: Surface? = null
    private var dualMode = false
    private var dualPhysId: String? = null
    private var dualLogicalId: String? = null
    private var target = Target.STREAM1
    private var zoomIndex = 0
    private val zooms = floatArrayOf(1f, 2f, 3.5f, 5f, 8f)
    private var lastActivePhys: String? = null
    private var failCount = 0
    private var lastFailLog = 0L

    // Frame timing (written on main thread by TextureView callbacks).
    @Volatile private var awaiting1 = 0L
    @Volatile private var awaiting2 = 0L
    @Volatile private var awaitLabel1 = ""
    @Volatile private var awaitLabel2 = ""
    private var frames1 = 0
    private var frames2 = 0
    private var lastFrame1 = 0L
    private var lastFrame2 = 0L

    enum class Target { STREAM1, STREAM2, BOTH }

    // ID đa luồng: mỗi luồng chọn một ID camera theo bảng của Huawei P50 Pro (xem ID_NAMES).
    @Volatile private var id1 = MAIN_ID
    @Volatile private var id2 = "2"
    private lateinit var btnId1: Button
    private lateinit var btnId2: Button

    companion object {
        /**
         * Bảng ID camera Huawei P50 Pro:
         *  0 = camera chính 1x (mặc định toàn máy), 2 = siêu rộng 0.6x,
         *  3 = tele 3.5x, 4 = đen trắng (B/W) 1x. Mọi số khác chỉ nhận camera chính (ID 0).
         */
        val ID_NAMES = linkedMapOf(
            "0" to "camera chính 1x",
            "2" to "siêu rộng 0.6x",
            "3" to "tele 3.5x",
            "4" to "đen trắng 1x"
        )
        const val MAIN_ID = "0"

        /** Đổi số người dùng nhập thành ID thật: ngoài 0/2/3/4 hoặc nhập sai → "0". */
        fun mapId(raw: String): String {
            val n = raw.trim().toIntOrNull()?.toString() ?: return MAIN_ID
            return if (n in ID_NAMES) n else MAIN_ID
        }

        fun idLabel(id: String) = "ID $id (${ID_NAMES[id] ?: ID_NAMES.getValue(MAIN_ID)})"
    }

    data class Lens(
        val id: String,
        val isPhysicalOnly: Boolean,
        val facing: Int?,
        val focal: Float?,
        val hFov: Double?,
        val dFov: Double?
    )

    // ---------------------------------------------------------------- UI

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraManager = getSystemService(CameraManager::class.java)
        camThread = HandlerThread("cam").also { it.start() }
        camHandler = Handler(camThread.looper)
        camExecutor = Executor { camHandler.post(it) }
        setContentView(buildUi())
        log("Camera Probe 1.1 (ID đa luồng P50 Pro) | ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) | Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT} | ${Build.DISPLAY}")
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
        main.postDelayed(fpsTicker, 1000)
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(6), dp(24), dp(6), dp(6))
        }
        val previews = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun preview(name: String): Triple<FrameLayout, TextureView, TextView> {
            val f = FrameLayout(this)
            val t = TextureView(this)
            val l = TextView(this).apply {
                text = name
                setTextColor(Color.YELLOW)
                setBackgroundColor(0x88000000.toInt())
                textSize = 11f
                setPadding(dp(4), dp(2), dp(4), dp(2))
            }
            f.addView(t, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            f.addView(l, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            return Triple(f, t, l)
        }
        val (f1, t1, l1) = preview("Luồng 1")
        val (f2, t2, l2) = preview("Luồng 2")
        tv1 = t1; tv2 = t2; label1 = l1; label2 = l2
        previews.addView(f1, LinearLayout.LayoutParams(0, dp(260), 1f).apply { marginEnd = dp(3) })
        previews.addView(f2, LinearLayout.LayoutParams(0, dp(260), 1f).apply { marginStart = dp(3) })
        root.addView(previews)

        tv1.surfaceTextureListener = frameListener(1)
        tv2.surfaceTextureListener = frameListener(2)

        fun row(vararg buttons: Pair<String, () -> Unit>): View {
            val h = HorizontalScrollView(this)
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            buttons.forEach { (text, action) ->
                r.addView(Button(this).apply {
                    this.text = text
                    isAllCaps = false
                    textSize = 12f
                    setOnClickListener { action() }
                })
            }
            h.addView(r)
            return h
        }
        root.addView(row(
            "1. Thông tin camera" to { camHandler.post { dumpCameras() } },
            "2. Thử phiên kép" to { camHandler.post { startDualSession() } },
            "3. Mở 2 camera" to { camHandler.post { startTwoDevices() } },
            "4. Đo đổi ID" to { camHandler.post { measureIdSwitch() } }
        ))
        fun idButton(stream: Int) = Button(this).apply {
            isAllCaps = false
            textSize = 12f
            setOnClickListener { askId(stream) }
        }
        btnId1 = idButton(1); btnId2 = idButton(2)
        refreshIdButtons()
        root.addView(HorizontalScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(btnId1); addView(btnId2)
            })
        })
        root.addView(row(
            "Luồng 1" to { camHandler.post { setTarget(Target.STREAM1) } },
            "Luồng 2" to { camHandler.post { setTarget(Target.STREAM2) } },
            "Cả hai" to { camHandler.post { setTarget(Target.BOTH) } },
            "Zoom logic" to { camHandler.post { cycleZoom() } },
            "Dừng" to { camHandler.post { closeAll(); log("Đã đóng camera") } },
            "Sao chép kết quả" to { copyLog() }
        ))

        logView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        logScroll = ScrollView(this).apply { addView(logView) }
        root.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun refreshIdButtons() {
        btnId1.text = "Luồng 1: ${idLabel(id1)}"
        btnId2.text = "Luồng 2: ${idLabel(id2)}"
    }

    /** Hộp nhập ID cho luồng [stream]; số ngoài 0/2/3/4 sẽ về camera chính (ID 0). */
    private fun askId(stream: Int) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(if (stream == 1) id1 else id2)
            setSelectAllOnFocus(true)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("ID camera cho luồng $stream")
            .setMessage(
                ID_NAMES.entries.joinToString("\n") { "${it.key} = ${it.value}" } +
                    "\nSố khác = camera chính (ID 0)"
            )
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val raw = input.text.toString()
                val id = mapId(raw)
                if (stream == 1) id1 = id else id2 = id
                refreshIdButtons()
                if (raw.trim() != id) {
                    Toast.makeText(this, "Số \"$raw\" không có trong bảng → dùng ID $id", Toast.LENGTH_SHORT).show()
                }
                log("Luồng $stream = ${idLabel(id)}")
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    private fun frameListener(index: Int) = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
            val now = SystemClock.elapsedRealtime()
            if (index == 1) {
                frames1++; lastFrame1 = now
                if (awaiting1 != 0L) { log("  → $awaitLabel1: khung hình đầu tiên sau ${now - awaiting1} ms"); awaiting1 = 0L }
            } else {
                frames2++; lastFrame2 = now
                if (awaiting2 != 0L) { log("  → $awaitLabel2: khung hình đầu tiên sau ${now - awaiting2} ms"); awaiting2 = 0L }
            }
        }
    }

    private val fpsTicker = object : Runnable {
        override fun run() {
            label1.text = "Luồng 1 · ${frames1} fps"
            label2.text = "Luồng 2 · ${frames2} fps"
            frames1 = 0; frames2 = 0
            main.postDelayed(this, 1000)
        }
    }

    private fun log(msg: String) {
        val line = "${time.format(Date())} $msg\n"
        main.post {
            log.append(line)
            logView.text = log
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun copyLog() {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Camera Probe", log.toString()))
        Toast.makeText(this, "Đã sao chép kết quả", Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        super.onPause()
        camHandler.post { closeAll() }
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacks(fpsTicker)
        camThread.quitSafely()
    }

    // ---------------------------------------------------------------- Camera info

    private fun chars(id: String): CameraCharacteristics? =
        try { cameraManager.getCameraCharacteristics(id) } catch (e: Exception) { null }

    private fun lensOf(id: String, physicalOnly: Boolean): Lens {
        val c = chars(id)
        val focal = c?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val size = c?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val h = if (focal != null && size != null) Math.toDegrees(2 * atan(size.width / (2.0 * focal))) else null
        val d = if (focal != null && size != null) Math.toDegrees(2 * atan(hypot(size.width.toDouble(), size.height.toDouble()) / (2.0 * focal))) else null
        return Lens(id, physicalOnly, c?.get(CameraCharacteristics.LENS_FACING), focal, h, d)
    }

    private fun capabilityNames(c: CameraCharacteristics): String {
        val names = mapOf(
            0 to "BACKWARD_COMPAT", 1 to "MANUAL_SENSOR", 2 to "MANUAL_POST", 3 to "RAW",
            4 to "PRIVATE_REPROCESS", 5 to "READ_SENSOR_SETTINGS", 6 to "BURST", 7 to "YUV_REPROCESS",
            8 to "DEPTH", 9 to "HIGH_SPEED_VIDEO", 10 to "MOTION_TRACKING", 11 to "LOGICAL_MULTI_CAMERA",
            12 to "MONOCHROME", 13 to "SECURE_IMAGE_DATA"
        )
        return c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.joinToString(",") { names[it] ?: it.toString() } ?: "?"
    }

    private fun levelName(l: Int?) = when (l) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "$l"
    }

    private fun describe(id: String, indent: String) {
        val c = chars(id) ?: run { log("${indent}ID $id: không đọc được thông số"); return }
        val lens = lensOf(id, false)
        val facing = when (lens.facing) { CameraCharacteristics.LENS_FACING_BACK -> "sau"; CameraCharacteristics.LENS_FACING_FRONT -> "trước"; else -> "khác" }
        val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val eis = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.joinToString(",")
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.joinToString(",")
        val zoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
        log("${indent}ID $id [$facing] ${levelName(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))} f=${lens.focal}mm " +
            "FOV ngang≈${lens.hFov?.let { "%.0f°".format(it) }} chéo≈${lens.dFov?.let { "%.0f°".format(it) }} " +
            "sensor=${pix?.width}x${pix?.height} maxZoom=$zoom EIS=[$eis] OIS=[$ois]")
        log("${indent}   caps: ${capabilityNames(c)}")
        val phys = c.physicalCameraIds
        if (phys.isNotEmpty()) {
            log("${indent}   ống kính vật lý bên trong: ${phys.joinToString(",")}  " +
                "sync=${c.get(CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE)}")
        }
    }

    private fun dumpCameras() {
        log("===== 1. THÔNG TIN CAMERA =====")
        val ids = cameraManager.cameraIdList.toList()
        log("Danh sách ID mở trực tiếp được: ${ids.joinToString(",")}")
        val listed = ids.toSet()
        ids.forEach { id ->
            describe(id, "")
            chars(id)?.physicalCameraIds?.forEach { p -> describe(p, "      ") }
        }
        // Probe hidden IDs that are not in the list.
        val hidden = (0..15).map { it.toString() }.filter { it !in listed && chars(it) != null }
        if (hidden.isNotEmpty()) log("ID ẩn (đọc được nhưng không có trong danh sách): ${hidden.joinToString(",")}")
        log("Bảng ID đa luồng: " + ID_NAMES.entries.joinToString(" | ") { "${it.key}=${it.value}" } + " | số khác → 0")
        ID_NAMES.keys.forEach { id ->
            log("  ID $id: ${if (chars(id) != null) "đọc được" else "KHÔNG đọc được"}, ${if (id in listed) "có trong danh sách" else "ID ẩn"}")
        }
        log("Đang chọn: luồng 1 = ${idLabel(id1)}, luồng 2 = ${idLabel(id2)}")
        findDualCandidate()?.let { (logical, uw) ->
            log("Ứng viên phiên kép: camera logic $logical + ống kính vật lý siêu rộng $uw")
        } ?: log("Không tìm thấy camera logic nào chứa ống kính siêu rộng")
    }

    /** Finds a back logical camera whose physical sub-cameras include a lens wider than itself. */
    private fun findDualCandidate(): Pair<String, String>? {
        for (id in cameraManager.cameraIdList) {
            val c = chars(id) ?: continue
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val phys = c.physicalCameraIds
            if (phys.isEmpty()) continue
            val widest = phys.map { lensOf(it, true) }.filter { it.hFov != null }.maxByOrNull { it.hFov!! } ?: continue
            val own = lensOf(id, false).hFov ?: 0.0
            if (widest.hFov!! > own + 5) return id to widest.id
        }
        return null
    }

    private fun previewSize(vararg ids: String): Size {
        val wanted = listOf(Size(1280, 720), Size(1920, 1080), Size(1440, 1080), Size(960, 720), Size(640, 480))
        for (s in wanted) {
            val ok = ids.all { id ->
                val map = chars(id)?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                map == null || map.getOutputSizes(SurfaceTexture::class.java)?.contains(s) == true
            }
            if (ok) return s
        }
        return Size(1280, 720)
    }

    private fun surfaceFor(tv: TextureView, size: Size): Surface? {
        val st = tv.surfaceTexture ?: return null
        st.setDefaultBufferSize(size.width, size.height)
        return Surface(st)
    }

    // ---------------------------------------------------------------- Common camera helpers

    private fun closeAll() {
        try { sess1?.close() } catch (_: Exception) {}
        try { sess2?.close() } catch (_: Exception) {}
        try { dev1?.close() } catch (_: Exception) {}
        try { dev2?.close() } catch (_: Exception) {}
        sess1 = null; sess2 = null; dev1 = null; dev2 = null
        surf1?.release(); surf2?.release(); surf1 = null; surf2 = null
        dualMode = false; dualPhysId = null; dualLogicalId = null
        lastActivePhys = null; zoomIndex = 0; failCount = 0; target = Target.STREAM1
    }

    private fun errorName(e: Int) = when (e) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "CAMERA_IN_USE"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "CAMERA_DISABLED"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "CAMERA_DEVICE"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "CAMERA_SERVICE"
        else -> "$e"
    }

    @SuppressLint("MissingPermission")
    private fun open(id: String, onOpened: (CameraDevice) -> Unit, onFail: (String) -> Unit) {
        try {
            cameraManager.openCamera(id, camExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) = onOpened(camera)
                override fun onDisconnected(camera: CameraDevice) { log("Camera $id bị ngắt kết nối"); camera.close() }
                override fun onError(camera: CameraDevice, error: Int) { onFail(errorName(error)); camera.close() }
            })
        } catch (e: Exception) {
            onFail(e.javaClass.simpleName + ": " + e.message)
        }
    }

    private val resultCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val active = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            if (active != null && active != lastActivePhys) {
                log("  ống kính vật lý đang hoạt động: $lastActivePhys → $active")
                lastActivePhys = active
            }
        }

        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            failCount++
            val now = SystemClock.elapsedRealtime()
            if (now - lastFailLog > 1000) {
                lastFailLog = now
                log("  ⚠ khung lỗi (reason=${failure.reason}, phys=${failure.physicalCameraId}), tổng $failCount")
            }
        }
    }

    // ---------------------------------------------------------------- Test 2: dual-stream session

    private fun startDualSession() {
        closeAll()
        log("===== 2. PHIÊN KÉP (luồng 1 = ${idLabel(id1)} mở làm camera logic, luồng 2 = ${idLabel(id2)} gán ống kính vật lý, cùng 1 phiên) =====")
        val logicalId = id1
        val uwId = id2
        if (logicalId == uwId) { log("Luồng 1 và luồng 2 đang cùng ID $logicalId → chọn 2 ID khác nhau"); return }
        val physIds = chars(logicalId)?.physicalCameraIds ?: emptySet<String>()
        if (uwId !in physIds) {
            log("ID $uwId không nằm trong ống kính vật lý của ID $logicalId (có: ${physIds.joinToString(",").ifEmpty { "không có" }}) → cặp này không chạy được phiên kép, thử '3. Mở 2 camera'")
            return
        }
        val size = previewSize(logicalId, uwId)
        val s1 = surfaceFor(tv1, size); val s2 = surfaceFor(tv2, size)
        if (s1 == null || s2 == null) { log("Màn hình xem trước chưa sẵn sàng, bấm lại"); return }
        surf1 = s1; surf2 = s2
        log("Mở camera logic $logicalId, luồng 2 gán vào ống kính vật lý $uwId, kích thước ${size.width}x${size.height}")
        val t0 = SystemClock.elapsedRealtime()
        open(logicalId, { device ->
            dev1 = device
            log("  mở camera xong sau ${SystemClock.elapsedRealtime() - t0} ms")
            val outLogical = OutputConfiguration(s1)
            val outUw = OutputConfiguration(s2).apply { setPhysicalCameraId(uwId) }
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    sess1 = session
                    dualMode = true; dualLogicalId = logicalId; dualPhysId = uwId
                    log("  ✔ PHIÊN KÉP ĐƯỢC CHẤP NHẬN (${SystemClock.elapsedRealtime() - t0} ms từ lúc mở)")
                    log("  Bấm 'Luồng 1' / 'Luồng 2' / 'Cả hai' để đổi luồng, 'Zoom logic' để thử zoom")
                    setTarget(Target.STREAM1)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    log("  ✘ PHIÊN KÉP BỊ TỪ CHỐI (onConfigureFailed)")
                }
            }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(outLogical, outUw), camExecutor, callback)
            try {
                val supported = device.isSessionConfigurationSupported(config)
                log("  isSessionConfigurationSupported = $supported")
            } catch (e: Exception) {
                log("  isSessionConfigurationSupported: ${e.javaClass.simpleName} ${e.message ?: ""}")
            }
            try {
                device.createCaptureSession(config)
            } catch (e: Exception) {
                log("  ✘ createCaptureSession lỗi: ${e.javaClass.simpleName} ${e.message}")
            }
        }, { err -> log("  ✘ Không mở được camera $logicalId: $err") })
    }

    private fun setTarget(t: Target) {
        val session = sess1; val device = dev1
        if (!dualMode || session == null || device == null) { log("Chưa có phiên kép, bấm '2. Thử phiên kép' trước"); return }
        val s1 = surf1 ?: return; val s2 = surf2 ?: return
        try {
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            if (t != Target.STREAM2) b.addTarget(s1)
            if (t != Target.STREAM1) b.addTarget(s2)
            applyZoom(b)
            val now = SystemClock.elapsedRealtime()
            if (t != Target.STREAM1 && target == Target.STREAM1) { awaitLabel2 = "Luồng 2 (${idLabel(dualPhysId ?: id2)})"; awaiting2 = now }
            if (t != Target.STREAM2 && target == Target.STREAM2) { awaitLabel1 = "Luồng 1 (${idLabel(dualLogicalId ?: id1)})"; awaiting1 = now }
            session.setRepeatingRequest(b.build(), resultCallback, camHandler)
            log("Chuyển luồng: $target → $t")
            target = t
        } catch (e: Exception) {
            log("  ✘ đổi luồng lỗi: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun applyZoom(b: CaptureRequest.Builder) {
        val id = dualLogicalId ?: return
        val active = chars(id)?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val z = zooms[zoomIndex]
        val w = (active.width() / z).toInt(); val h = (active.height() / z).toInt()
        val l = (active.width() - w) / 2; val top = (active.height() - h) / 2
        b.set(CaptureRequest.SCALER_CROP_REGION, Rect(l, top, l + w, top + h))
    }

    private fun cycleZoom() {
        if (!dualMode) { log("Chưa có phiên kép"); return }
        zoomIndex = (zoomIndex + 1) % zooms.size
        log("Zoom logic = ${zooms[zoomIndex]}x")
        setTarget(target)
    }

    // ---------------------------------------------------------------- Test 3: two devices at once

    private fun startTwoDevices() {
        closeAll()
        log("===== 3. MỞ 2 CAMERA CÙNG LÚC (${idLabel(id1)} + ${idLabel(id2)}) =====")
        val firstId = id1
        val secondId = id2
        if (firstId == secondId) { log("Luồng 1 và luồng 2 đang cùng ID $firstId → chọn 2 ID khác nhau"); return }
        val size = previewSize(firstId, secondId)
        val s1 = surfaceFor(tv1, size); val s2 = surfaceFor(tv2, size)
        if (s1 == null || s2 == null) { log("Màn hình xem trước chưa sẵn sàng, bấm lại"); return }
        surf1 = s1; surf2 = s2
        log("Camera 1 = ID $firstId, camera 2 = ID $secondId")
        open(firstId, { d1 ->
            dev1 = d1
            simpleSession(d1, s1, 1) {
                log("  camera 1 đang chạy, mở thêm camera 2…")
                val t0 = SystemClock.elapsedRealtime()
                open(secondId, { d2 ->
                    dev2 = d2
                    log("  ✔ mở được camera 2 sau ${SystemClock.elapsedRealtime() - t0} ms")
                    simpleSession(d2, s2, 2) { log("  ✔ HAI CAMERA CHẠY CÙNG LÚC (xem fps hai khung)") }
                }, { err -> log("  ✘ không mở được camera 2: $err") })
            }
        }, { err -> log("  ✘ không mở được camera 1: $err") })
    }

    private fun simpleSession(device: CameraDevice, surface: Surface, index: Int, onRunning: () -> Unit) {
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (index == 1) sess1 = session else sess2 = session
                try {
                    val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    b.addTarget(surface)
                    session.setRepeatingRequest(b.build(), resultCallback, camHandler)
                    onRunning()
                } catch (e: Exception) {
                    log("  ✘ luồng $index lỗi: ${e.javaClass.simpleName} ${e.message}")
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) { log("  ✘ phiên của luồng $index bị từ chối") }
        }
        try {
            device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(surface)), camExecutor, cb))
        } catch (e: Exception) {
            log("  ✘ tạo phiên luồng $index lỗi: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    // ---------------------------------------------------------------- Test 4: classic close/open switch

    private fun measureIdSwitch() {
        closeAll()
        log("===== 4. ĐO ĐỔI CAMERA KIỂU ĐÓNG/MỞ (${idLabel(id1)} → ${idLabel(id2)}) =====")
        val firstId = id1
        val secondId = id2
        if (firstId == secondId) { log("Luồng 1 và luồng 2 đang cùng ID $firstId → chọn 2 ID khác nhau"); return }
        val size = previewSize(firstId, secondId)
        val s1 = surfaceFor(tv1, size) ?: run { log("Màn hình xem trước chưa sẵn sàng, bấm lại"); return }
        surf1 = s1
        open(firstId, { d1 ->
            dev1 = d1
            simpleSession(d1, s1, 1) {
                log("  ID $firstId đang chạy, 1,5 giây nữa sẽ đổi sang ID $secondId")
                camHandler.postDelayed({
                    val t0 = SystemClock.elapsedRealtime()
                    try { sess1?.close() } catch (_: Exception) {}
                    try { dev1?.close() } catch (_: Exception) {}
                    sess1 = null; dev1 = null
                    awaitLabel1 = "Đổi ID $firstId → $secondId (tổng)"
                    awaiting1 = t0
                    open(secondId, { d2 ->
                        dev1 = d2
                        log("  mở ID $secondId xong sau ${SystemClock.elapsedRealtime() - t0} ms")
                        simpleSession(d2, s1, 1) {}
                    }, { err -> log("  ✘ không mở được ID $secondId: $err") })
                }, 1500)
            }
        }, { err -> log("  ✘ không mở được ID $firstId: $err") })
    }
}
