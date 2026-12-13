package com.example.foodify.ar

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.Image
import android.net.Uri
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.google.ar.core.*
import com.google.ar.core.exceptions.NotYetAvailableException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Local capture and geometry preflight. No upload or weight-accuracy claim. */
class ArDiagnosticActivity : Activity(), GLSurfaceView.Renderer {
    @Volatile private var session: Session? = null
    private lateinit var surface: GLSurfaceView
    private lateinit var status: TextView
    private lateinit var metrics: TextView
    private lateinit var guidance: TextView
    private val motionWindow = ArGuidance.MotionWindow() // GL thread only
    private lateinit var depthView: ImageView
    private lateinit var confidenceView: ImageView
    private lateinit var recordButton: Button
    private val background = CameraBackground()
    private val writer = Executors.newSingleThreadExecutor()
    private var installRequested = false
    private var permissionRequested = false
    private var resumed = false
    private var surfaceRunning = false
    private var viewportWidth = 1
    private var viewportHeight = 1
    private var lastUi = 0L
    private var lastDepthTimestamp = 0L
    private var lastNewDepthTime = 0L
    private var recording: CaptureRun? = null // GL thread only
    private var lastSavedDirectory: String? = null
    @Volatile private var savingCapture = false
    private var qualityFailure: String? = null
    private var trackingSince = 0L // GL thread only
    private val mealCapture get() = intent.getBooleanExtra("mealCapture", false)
    private val researchCapture get() = intent.getBooleanExtra("researchCapture", false)
    private val capturePurpose get() = intent.getStringExtra("capturePurpose") ?: if(researchCapture) ArCaptureQuality.FOOD else ArCaptureQuality.PHOTO
    private val measurementCapture get() = capturePurpose != ArCaptureQuality.PHOTO
    private var plainCamera = false

    private class CaptureRun(val directory: File, val deadline: Long) {
        var count = 0
        var lastSampleTime = 0L
        var lastTimestamp = 0L
        var saved = 0 // writer thread only
        var failure: String? = null
        val tilts = mutableListOf<Double>()      // GL thread, per captured frame
        val speeds = mutableListOf<Double?>()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(12, 12, 12, 12)
            fitsSystemWindows = true
        }
        root.addView(text(if(researchCapture) "Foodify · AR 중량 자료 수집" else if(mealCapture) "Foodify · 음식 촬영" else "Foodify · AR 깊이 진단", 19f))
        root.addView(text(if(measurementCapture) "대상 그릇을 중앙에 두고 테두리 전체가 보이게 촬영하세요. 바로 위에서 수평(10° 이내)을 유지하며 5초 동안 천천히 옆으로 이동하세요. 저장 후 실제 기준면과 ${if(capturePurpose==ArCaptureQuality.EMPTY)"그릇 바닥" else "음식 표면"}의 복원 가능 여부를 검사합니다."
            else if(mealCapture) "음식 바로 위에서 휴대폰을 수평으로 들고 촬영을 누른 뒤 5초 동안 천천히 옆으로 움직여 주세요. 유리·광택 접시는 깊이가 잘 잡히지 않습니다."
            else "약 0.5m부터 시작해 밝은 곳에서 천천히 옆으로 이동하세요. 음식량 측정 전 실험 화면입니다.", 13f))
        status = text("카메라·AR 서비스 확인 중", 14f)
        root.addView(status)
        val cameraBox = FrameLayout(this)
        surface = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            preserveEGLContextOnPause = true
            setRenderer(this@ArDiagnosticActivity)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        cameraBox.addView(surface, FrameLayout.LayoutParams(-1, -1))
        cameraBox.addView(text("+", 32f), FrameLayout.LayoutParams(44, 60, Gravity.CENTER))
        root.addView(cameraBox, LinearLayout.LayoutParams(-1, 0, 1f))
        metrics = text("깊이 수집 대기", 13f)
        root.addView(metrics)
        if (mealCapture && !researchCapture) metrics.visibility = View.GONE
        val maps = LinearLayout(this)
        fun mapColumn(title: String): ImageView {
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            column.addView(text(title, 11f))
            val image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            column.addView(image, LinearLayout.LayoutParams(-1, (90 * resources.displayMetrics.density).toInt()))
            maps.addView(column, LinearLayout.LayoutParams(0, -2, 1f))
            return image
        }
        depthView = mapColumn("원본 깊이: 빨강 0.2m → 파랑 2m")
        confidenceView = mapColumn("원본 신뢰도: 검정 0 → 흰색 255")
        if (!mealCapture || researchCapture) {
            root.addView(maps)
            root.addView(text("지도는 센서 방향입니다. 검정 깊이=미확보. 신뢰도는 오차율이 아닙니다.", 11f))
        }
        guidance = text("", 15f)
        guidance.maxLines = 6
        guidance.movementMethod = android.text.method.ScrollingMovementMethod()
        guidance.isVerticalScrollBarEnabled = true
        root.addView(guidance)
        recordButton = Button(this).apply {
            text = if(mealCapture) "사진 촬영 · 5초" else "5초 진단 데이터 저장"
            isEnabled = false
            setOnClickListener {
                savingCapture = true
                lastSavedDirectory = null
                qualityFailure = null
                guidance.text = ""
                isEnabled = false
                text = "천천히 이동하세요 · 수집 중"
                surface.queueEvent {
                    val dir = File(filesDir, "ar-diagnostics/" + UUID.randomUUID().toString())
                    recording = CaptureRun(dir, SystemClock.elapsedRealtime() + 5000)
                }
            }
        }
        root.addView(recordButton)
        root.addView(text(if(measurementCapture) "기하 검사 통과 후 다음 화면으로 이동합니다. 실패 원인은 이 화면에 표시하며 중량 정확도를 보장하는 검사는 아닙니다." else if(mealCapture) "촬영 완료 후 대표 사진과 거리 정보를 자동으로 첨부합니다. 다음 화면에서 동의 후 분석합니다." else "사진·깊이는 앱 내부에만 저장됩니다. 서버·OpenAI 전송 없음.", 11f))
        val buttons = LinearLayout(this)
        if (mealCapture && !researchCapture) buttons.addView(Button(this).apply {
            text = "일반 사진으로 촬영"
            setOnClickListener { if (!savingCapture) { plainCamera = true; finish() } }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        buttons.addView(Button(this).apply {
            text = "권한 설정"
            setOnClickListener { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        buttons.addView(Button(this).apply {
            text = "돌아가기"
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(buttons)
        setContentView(root)
    }

    private fun text(value: String, size: Float) = TextView(this).apply {
        text = value; textSize = size; setTextColor(Color.WHITE)
        setPadding(4, 4, 4, 4)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        startSession()
    }

    private fun startSession() {
        if (!resumed || surfaceRunning) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.text = "카메라 권한이 필요합니다. 거부한 경우 권한 설정에서 허용해 주세요."
            if (!permissionRequested) {
                permissionRequested = true
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 400)
            }
            return
        }
        try {
            if (session == null) {
                if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true
                    status.text = "Google Play AR 서비스 설치·업데이트 후 돌아와 주세요."
                    return
                }
                val next = Session(this)
                if (!next.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                    next.close()
                    status.text = "이 기기·AR 서비스에서 Depth API를 사용할 수 없습니다."
                    return
                }
                next.configure(next.config.apply {
                    depthMode = Config.DepthMode.AUTOMATIC
                    focusMode = Config.FocusMode.AUTO
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                })
                session = next
            }
            session!!.resume()
            surface.onResume()
            surfaceRunning = true
            status.text = "ARCore Depth 활성화 · 천천히 움직여 추적을 시작하세요."
        } catch (e: Exception) {
            status.text = "AR 시작 실패: ${e.javaClass.simpleName}. 권한·AR 서비스·카메라 사용 상태를 확인하세요."
            session?.close()
            session = null
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 400) startSession()
    }

    override fun onPause() {
        resumed = false
        if (surfaceRunning) {
            surface.queueEvent { finishCapture("ACTIVITY_PAUSED"); motionWindow.clear(); trackingSince=0L }
            surface.onPause() // stop GL update before pausing camera session
            session?.pause()
            surfaceRunning = false
        }
        recordButton.isEnabled = false
        super.onPause()
    }

    override fun onDestroy() {
        session?.close()
        session = null
        writer.shutdown() // finish already copied file writes
        super.onDestroy()
    }

    override fun finish() {
        if (savingCapture) {
            Toast.makeText(this, "데이터 저장 완료 후 돌아가 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        setResult(RESULT_OK, Intent().putExtra("directory", lastSavedDirectory).putExtra("fallback", plainCamera)
            .putExtra("qualityError", qualityFailure))
        super.finish()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        try { background.create() } catch (e: Exception) { showFailure(e) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width; viewportHeight = height
        GLES20.glViewport(0, 0, width, height)
    }

    @Suppress("DEPRECATION")
    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val active = session ?: return
        val now = SystemClock.elapsedRealtime()
        if (recording != null && now >= recording!!.deadline) finishCapture("DURATION_COMPLETE")
        try {
            if (background.textureId == 0) return
            active.setCameraTextureName(background.textureId)
            active.setDisplayGeometry(windowManager.defaultDisplay.rotation, viewportWidth, viewportHeight)
            val frame = active.update()
            if (frame.timestamp == 0L) return
            background.draw(frame)
            if (now - lastUi < 200) return
            lastUi = now
            if (frame.camera.trackingState != TrackingState.TRACKING) {
                val failureReason = frame.camera.trackingFailureReason.toString()
                motionWindow.clear()
                trackingSince = 0L
                runOnUiThread {
                    if (!isDestroyed) {
                        if(qualityFailure==null)guidance.text = ""
                        status.text = "추적 대기: $failureReason · 밝은 곳에서 천천히 이동하세요."
                        metrics.text = "추적이 안정되면 깊이를 표시합니다."
                        recordButton.isEnabled = false
                        depthView.setImageDrawable(null); confidenceView.setImageDrawable(null)
                    }
                }
                return
            }
            sample(frame, now)
        } catch (_: NotYetAvailableException) {
            runOnUiThread {
                if (!isDestroyed) {
                    metrics.text = "깊이·카메라 데이터 준비 중 · 좌우로 천천히 이동하세요."
                    recordButton.isEnabled = false
                    depthView.setImageDrawable(null); confidenceView.setImageDrawable(null)
                }
            }
        } catch (e: Exception) {
            showFailure(e)
        }
    }

    private fun showFailure(e: Exception) {
        runOnUiThread {
            if (!isDestroyed) {
                status.text = "AR 처리 오류: ${e.javaClass.simpleName} · 화면을 나갔다 다시 열어 주세요."
                recordButton.isEnabled = false
            }
        }
    }

    private fun planeBytes(image: Image, bytes: Int): ByteArray {
        val p = image.planes[0]
        return DepthData.pack(p.buffer, image.width, image.height, p.rowStride, p.pixelStride, bytes)
    }

    private data class DepthSnapshot(val width:Int,val height:Int,val timestamp:Long,val confidenceTimestamp:Long,
                                     val depth:ByteArray,val confidence:ByteArray,val available:Boolean)
    private fun sample(frame: Frame, now: Long) {
        if(trackingSince==0L)trackingSince=now
        val pose=frame.camera.pose
        val tilt=ArGuidance.tiltDegrees(pose.zAxis)
        motionWindow.add(now,pose.translation)
        val speed=motionWindow.speed()
        val run=recording
        val advice=ArGuidance.advise(tilt,speed,recording=run!=null)
        val snapshot=try {
            frame.acquireRawDepthImage16Bits().use {depth->
                frame.acquireRawDepthConfidenceImage().use {confidence->
                    check(depth.width==confidence.width&&depth.height==confidence.height)
                    DepthSnapshot(depth.width,depth.height,depth.timestamp,confidence.timestamp,planeBytes(depth,2),planeBytes(confidence,1),true)
                }
            }
        }catch(e:NotYetAvailableException) {
            if(!measurementCapture)throw e
            // MVS can use fresh RGB/poses without raw depth; zero placeholders are explicitly unavailable.
            DepthSnapshot(2,2,0,0,ByteArray(8),ByteArray(4),false)
        }
        val d=snapshot.depth;val c=snapshot.confidence
        val stats=DepthData.stats(d,c)
        val fresh=snapshot.available&&snapshot.timestamp!=lastDepthTimestamp
        if(fresh)lastNewDepthTime=now
        lastDepthTimestamp=snapshot.timestamp
        val collectionReady=now-trackingSince>=1000&&ArCapturePolicy.maySave(tilt,speed)
        if(run!=null&&run.count<10&&now-run.lastSampleTime>=500&&
            (if(measurementCapture)collectionReady else snapshot.available&&stats.valid>0&&snapshot.timestamp!=run.lastTimestamp)) {
            try {
                if(capture(frame,snapshot,stats,run,tilt,speed,advice)) {
                    if(!measurementCapture)run.lastTimestamp=snapshot.timestamp
                    run.lastSampleTime=now
                }
            }catch(_:NotYetAvailableException) { /* next matching CPU image */ }
        }
        val points=runCatching {frame.acquirePointCloud().use {it.points.remaining()/4}}.getOrDefault(0)
        val message=String.format(Locale.KOREA,
            "AR 추적점 %d개 · 저장 %d/10장\n원본 깊이 %s · 신뢰도 ≥128 %.1f%%\n%s",
            points,run?.count?:0,if(snapshot.available)"확보" else "미확보 (사진 복원 검사 사용)",
            100.0*stats.confident/stats.total,
            if(points<12)"추적점 부족 주의 · 기준면/대상 복원 검사를 통과해야 합니다." else "배경의 점만으로 촬영 성공을 판정하지 않습니다.")
        val speedText=speed?.let {String.format(Locale.KOREA,"%.1f cm/s",it*100)}?:"확인 중"
        val hint=if(advice.messages.isEmpty())"기울기 ${"%.0f".format(tilt)}° · 이동 $speedText" else advice.messages.joinToString("\n")
        val bitmap=depthBitmap(d,snapshot.width,snapshot.height)
        val confidenceBitmap=Bitmap.createBitmap(IntArray(c.size) {i->val v=c[i].toInt() and 255;Color.rgb(v,v,v)},snapshot.width,snapshot.height,Bitmap.Config.ARGB_8888)
        runOnUiThread {
            if(!isDestroyed&&resumed) {
                if(qualityFailure==null)status.text=if(savingCapture&&run==null)"기준면·대상 복원 검사 중…" else "카메라 추적 중 · 측정 가능 여부는 별도 검사"
                metrics.text=message
                if(qualityFailure==null) {
                    guidance.text=hint
                    guidance.setTextColor(if(advice.messages.isEmpty())Color.rgb(120,220,120)else Color.rgb(255,200,80))
                }
                depthView.setImageBitmap(bitmap);confidenceView.setImageBitmap(confidenceBitmap)
                if(!savingCapture)recordButton.isEnabled=if(measurementCapture)
                    now-trackingSince>=1000&&advice.tiltOk&&advice.motion!=ArGuidance.Motion.FAST
                    else stats.valid>0
            }
        }
    }

    private fun depthBitmap(d: ByteArray, width: Int, height: Int): Bitmap {
        val pixels = IntArray(width*height) { i ->
            val mm = DepthData.millimetres(d,i)
            if (mm == 0) Color.BLACK else Color.HSVToColor(floatArrayOf(
                ((mm - 200) / 1800f).coerceIn(0f,1f)*240f, 1f, 1f))
        }
        return Bitmap.createBitmap(pixels,width,height,Bitmap.Config.ARGB_8888)
    }

    @Suppress("DEPRECATION")
    private fun capture(frame: Frame, depth: DepthSnapshot,
                        stats: DepthData.Stats, run: CaptureRun, tilt: Double, speed: Double?,
                        advice: ArGuidance.Advice):Boolean {
        frame.acquireCameraImage().use { cameraImage ->
            if(measurementCapture&&(cameraImage.timestamp==run.lastTimestamp||
                kotlin.math.abs(frame.timestamp.toDouble()-cameraImage.timestamp)/1e6>50))return false
            val files = linkedMapOf("depth.u16le" to depth.depth, "confidence.u8" to depth.confidence)
            var fullTimestamp:Long?=null
            var fullWidth:Int?=null;var fullHeight:Int?=null
            var fullError:String?=null
            try {
                frame.acquireDepthImage16Bits().use {full ->
                    files["full-depth.u16le"]=planeBytes(full,2)
                    fullTimestamp=full.timestamp;fullWidth=full.width;fullHeight=full.height
                }
            } catch(e:Exception) {fullError=e.javaClass.simpleName}
            // ARCore feature points (world metres + confidence, with ids): distance fallback when the plate
            // surface is too plain for depth (white bowls/desks).
            var pointCount=0;var pointError:String?=null
            try {
                frame.acquirePointCloud().use { cloud ->
                    val points=cloud.points;val ids=cloud.ids
                    pointCount=minOf(points.remaining()/4,ids.remaining())
                    val p=java.nio.ByteBuffer.allocate(pointCount*16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val q=java.nio.ByteBuffer.allocate(pointCount*4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    for(k in 0 until pointCount) {
                        for(j in 0 until 4) p.putFloat(points.get(points.position()+k*4+j))
                        q.putInt(ids.get(ids.position()+k))
                    }
                    files["point-cloud.f32le"]=p.array();files["point-cloud-ids.i32le"]=q.array()
                }
            } catch(e:Exception) {pointError=e.javaClass.simpleName;pointCount=0}
            val planeInfo = JSONArray()
            cameraImage.planes.forEachIndexed { i, p ->
                val w = if(i == 0) cameraImage.width else (cameraImage.width+1)/2
                val h = if(i == 0) cameraImage.height else (cameraImage.height+1)/2
                val name = listOf("camera-y.u8","camera-u.u8","camera-v.u8")[i]
                files[name] = DepthData.pack(p.buffer,w,h,p.rowStride,p.pixelStride,1)
                planeInfo.put(JSONObject().put("file",name).put("width",w).put("height",h))
            }
            val camera = frame.camera
            fun intrinsics(value: CameraIntrinsics) = JSONObject()
                .put("focalLength",JSONArray(value.focalLength.toList()))
                .put("principalPoint",JSONArray(value.principalPoint.toList()))
                .put("imageDimensions",JSONArray(value.imageDimensions.toList()))
            val corners = floatArrayOf(0f,0f,1f,0f,0f,1f,1f,1f)
            val imageCorners = FloatArray(8)
            frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED,corners,
                Coordinates2d.IMAGE_NORMALIZED,imageCorners)
            val meta = JSONObject().put("schemaVersion",1)
                .put("pairAcquisition","same_arcore_frame")
                .put("depthCoordinates","gpu_texture_normalized")
                .put("fullDepthTimestampNs",fullTimestamp?.toString() ?: JSONObject.NULL)
                .put("fullDepthWidth",fullWidth ?: JSONObject.NULL).put("fullDepthHeight",fullHeight ?: JSONObject.NULL)
                .put("fullDepthError",fullError ?: JSONObject.NULL)
                .put("pointCloudPoints",pointCount)
                .put("pointCloudCoordinates","arcore_world_metres_xyz_confidence")
                .put("pointCloudError",pointError ?: JSONObject.NULL)
                .put("frameTimestampNs",frame.timestamp.toString())
                .put("depthTimestampNs",depth.timestamp.toString())
                .put("confidenceTimestampNs",depth.confidenceTimestamp.toString())
                .put("rawDepthAvailable",depth.available)
                .put("cameraTimestampNs",cameraImage.timestamp.toString())
                .put("displayRotation",windowManager.defaultDisplay.rotation)
                .put("viewportWidth",viewportWidth).put("viewportHeight",viewportHeight)
                .put("depthMatchesFrameTimestamp",depth.timestamp == frame.timestamp)
                .put("depthWidth",depth.width).put("depthHeight",depth.height)
                .put("depthUnit","millimetres_camera_z").put("invalidDepthValue",0)
                .put("confidenceThreshold",DepthData.CONFIDENCE_THRESHOLD)
                .put("confidentPixels",stats.confident).put("validPixels",stats.valid)
                .put("trackingState",camera.trackingState.name)
                .put("translationMetres",JSONArray(camera.pose.translation.toList()))
                .put("rotationQuaternionXyzw",JSONArray(camera.pose.rotationQuaternion.toList()))
                .put("cpuIntrinsics",intrinsics(camera.imageIntrinsics))
                .put("gpuIntrinsics",intrinsics(camera.textureIntrinsics))
                .put("depthNormalizedCorners",JSONArray(corners.toList()))
                .put("correspondingCpuImageNormalizedCorners",JSONArray(imageCorners.toList()))
                .put("cameraFormat",cameraImage.format).put("cameraPlanes",planeInfo)
                .put("cameraCrop",cameraImage.cropRect.toShortString())
                .put("device",android.os.Build.MODEL).put("androidSdk",android.os.Build.VERSION.SDK_INT)
                .put("volumeValidated",false)
                .put("guidanceVersion",ArGuidance.VERSION)
                .put("cameraTiltDegrees",tilt)
                .put("cameraSpeedMps",speed ?: JSONObject.NULL)
                .put("guidanceTiltOk",advice.tiltOk)
                .put("guidanceMotion",advice.motion.name)
            if(measurementCapture)run.lastTimestamp=cameraImage.timestamp
            run.tilts.add(tilt); run.speeds.add(speed)
            val name = "frame-%02d".format(Locale.ROOT,run.count++)
            writer.execute {
                try {
                    val root = File(filesDir,"ar-diagnostics")
                    val existing = if(root.exists()) root.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
                    check(existing + files.values.sumOf { it.size.toLong() } < 1024L*1024*1024) { "LOCAL_STORAGE_LIMIT" }
                    val dir = File(run.directory,name)
                    check(dir.mkdirs()) { "DIRECTORY_CREATE_FAILED" }
                    for((filename,bytes) in files) File(dir,filename).writeBytes(bytes)
                    File(dir,"metadata.json").writeText(meta.toString(2))
                    run.saved++
                } catch(e: Exception) { run.failure = e.message ?: e.javaClass.simpleName }
            }
        }
        return true
    }

    private fun finishCapture(reason: String) {
        val run=recording?:return
        recording=null
        val tilts=run.tilts.toList()
        val motions=run.speeds.map {ArGuidance.motion(it)}
        runOnUiThread {if(!isDestroyed) {recordButton.text="기준면·대상 검사 중…";recordButton.isEnabled=false}}
        writer.execute {
            var quality:Map<String,Any?> = mapOf("version" to ArCapturePolicy.VERSION,"status" to "NOT_REQUIRED","purpose" to capturePurpose)
            try {
                run.directory.mkdirs()
                if(measurementCapture) {
                    try {
                        require(reason=="DURATION_COMPLETE"&&run.failure==null) {"[CAPTURE_INTERRUPTED] 촬영 또는 저장이 중단되었습니다. ${run.failure.orEmpty()}"}
                        val segmenter=SamSegmenter(applicationContext)
                        try {quality=ArCaptureQuality.inspect(run.directory,capturePurpose,segmenter)}finally {segmenter.close()}
                    }catch(e:Exception) {
                        run.failure=e.message?:e.javaClass.simpleName
                        quality=mapOf("version" to ArCapturePolicy.VERSION,"status" to "FAIL","purpose" to capturePurpose,"reason" to run.failure)
                    }
                }
                File(run.directory,"session.json").writeText(JSONObject()
                    .put("schemaVersion",2).put("stopReason",reason)
                    .put("attemptedFrames",run.count).put("savedFrames",run.saved)
                    .put("error",run.failure?:JSONObject.NULL)
                    .put("device",android.os.Build.MODEL).put("createdAtEpochMs",System.currentTimeMillis())
                    .put("guidanceVersion",ArGuidance.VERSION).put("captureQuality",JSONObject(quality))
                    .put("maxTiltDegrees",tilts.maxOrNull()?:JSONObject.NULL)
                    .put("framesWithinTilt",tilts.count {it<=ArGuidance.MAX_TILT_DEGREES})
                    .put("framesMotionOk",motions.count {it==ArGuidance.Motion.OK})
                    .put("framesStill",motions.count {it==ArGuidance.Motion.STILL})
                    .put("framesFast",motions.count {it==ArGuidance.Motion.FAST})
                    .put("volumeValidated",false).toString(2))
            }catch(e:Exception) {run.failure=e.message?:e.javaClass.simpleName}
            runOnUiThread {
                if(!isDestroyed) {
                    savingCapture=false
                    val success=run.failure==null&&run.saved>0&&(!measurementCapture||ArCapturePolicy.exportable(quality,capturePurpose))
                    lastSavedDirectory=if(success)run.directory.name else null
                    qualityFailure=if(success)null else run.failure?:"[CAPTURE_FRAMES] 촬영 사진을 저장하지 못했습니다."
                    recordButton.text=if(mealCapture)"다시 촬영 · 5초"else "5초 진단 데이터 저장"
                    recordButton.isEnabled=false // next live tracking sample determines readiness
                    if(!success) {
                        status.text="측정용 촬영 품질 검사 실패"
                        guidance.text="${qualityFailure}\n다시 촬영하거나 돌아가기를 눌러 주세요."
                        guidance.setTextColor(Color.rgb(255,200,80))
                    } else {
                        Toast.makeText(this,if(measurementCapture)"기하 검사 통과"else "${run.saved}프레임 저장 완료",Toast.LENGTH_LONG).show()
                        if(mealCapture&&resumed)finish()
                    }
                }
            }
        }
    }
}
