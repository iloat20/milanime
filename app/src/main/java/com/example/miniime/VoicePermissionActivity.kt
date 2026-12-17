package com.example.miniime

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle

/** 透明权限页：用户点键盘麦克风时申请 RECORD_AUDIO，grant 后回到离线语音识别；不申请任何网络权限。 */
class VoicePermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ImeService.voicePermissionResult(true)
            finish()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            ImeService.voicePermissionResult(granted)
        }
        finish()
    }

    companion object {
        private const val REQ_MIC = 41
    }
}