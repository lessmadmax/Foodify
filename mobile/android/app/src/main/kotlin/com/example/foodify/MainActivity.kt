package com.example.foodify

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import android.content.Intent
import com.example.foodify.ar.ArDiagnosticActivity

class MainActivity : FlutterActivity() {
    private var classifier: com.example.foodify.local.FoodClassifierBridge? = null
    private var segmentation: com.example.foodify.local.SegmentationBridge? = null
    private var arResearch: com.example.foodify.ar.ArResearchBridge? = null
    private var captureResult: MethodChannel.Result? = null
    private var capturePurpose = com.example.foodify.ar.ArCaptureQuality.PHOTO
    @Deprecated("Android activity result bridge")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 7401) return
        val pending = captureResult ?: return
        captureResult = null
        if (data?.getBooleanExtra("fallback", false) == true) { pending.success(mapOf("fallback" to true)); return }
        data?.getStringExtra("qualityError")?.let { pending.error("AR_CAPTURE_QUALITY", it, null); return }
        val directory = data?.getStringExtra("directory")
        if (resultCode != RESULT_OK || directory == null) { pending.success(null); return }
        val purpose = capturePurpose
        Thread {
            try {
                val exported = com.example.foodify.ar.ArCaptureExport.export(java.io.File(filesDir, "ar-diagnostics"), directory, purpose)
                runOnUiThread { pending.success(exported) }
            } catch (e: Exception) { runOnUiThread { pending.error("AR_EXPORT_FAILED", e.message, null) } }
        }.start()
    }
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        arResearch = com.example.foodify.ar.ArResearchBridge(this, flutterEngine.dartExecutor.binaryMessenger)
        classifier = com.example.foodify.local.FoodClassifierBridge(this, flutterEngine.dartExecutor.binaryMessenger)
        segmentation = com.example.foodify.local.SegmentationBridge(this, flutterEngine.dartExecutor.binaryMessenger)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "foodify/ar")
            .setMethodCallHandler { call, result ->
                if (call.method == "captureMeal") {
                    if (captureResult != null) { result.error("AR_BUSY", "AR 촬영 중입니다.", null); return@setMethodCallHandler }
                    try { capturePurpose = com.example.foodify.ar.ArCaptureQuality.purpose(call.argument<String>("purpose") ?: if(call.argument<Boolean>("research")==true) com.example.foodify.ar.ArCaptureQuality.FOOD else com.example.foodify.ar.ArCaptureQuality.PHOTO) }
                    catch(e:IllegalArgumentException) {result.error("AR_PURPOSE",e.message,null);return@setMethodCallHandler}
                    captureResult = result
                    try { startActivityForResult(Intent(this, ArDiagnosticActivity::class.java).putExtra("mealCapture", true).putExtra("researchCapture", call.argument<Boolean>("research") == true).putExtra("capturePurpose",capturePurpose), 7401) }
                    catch (e: Exception) { captureResult = null; result.error("AR_UNAVAILABLE", e.message, null) }
                    return@setMethodCallHandler
                }
                // Experimental diagnostics/capability screens were removed (12/01); only meal capture remains.
                result.notImplemented()
            }
    }
    override fun onDestroy() {
        classifier?.dispose()
        segmentation?.dispose()
        arResearch?.dispose()
        super.onDestroy()
    }
}
