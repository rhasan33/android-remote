package com.rakib.tv_remote

import android.view.KeyEvent
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/** Lets the phone's volume buttons change the TV volume while the remote screen is open. */
class MainActivity : FlutterActivity() {
    private var channel: MethodChannel? = null
    private var volumeKeysToTv = false

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "tv_remote/volume_keys").apply {
            setMethodCallHandler { call, result ->
                if (call.method == "enable") {
                    volumeKeysToTv = call.arguments as? Boolean ?: false
                    result.success(null)
                } else result.notImplemented()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (volumeKeysToTv) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> { channel?.invokeMethod("up", null); return true }
                KeyEvent.KEYCODE_VOLUME_DOWN -> { channel?.invokeMethod("down", null); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
