package com.vvtool.vitremote

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

/** Invisible activity that shows the system "start screen capture" consent dialog. */
class ProjectionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val cloud = intent.getBooleanExtra("cloud", false)
            if (cloud && CloudWebRtcCaptureService.instance != null) { finish(); return }
            if (cloud) CaptureService.stop(this) else CloudWebRtcCaptureService.stop(this)
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            android.os.Handler(mainLooper).postDelayed({ if (!isFinishing) startActivityForResult(mpm.createScreenCaptureIntent(), 1) }, 600)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && data != null) {
            val cloud = intent.getBooleanExtra("cloud", false)
            if (cloud) CloudWebRtcCaptureService.start(this, resultCode, data)
            else { CloudWebRtcCaptureService.stop(this); CaptureService.start(this, resultCode, data) }
        } else RemoteService.instance?.notifyAll("err", "Screen capture was denied on the phone")
        finish()
    }
}
