package com.victor.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private val perms: Array<String> by lazy {
        val l = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= 33) l.add(Manifest.permission.POST_NOTIFICATIONS)
        l.toTypedArray()
    }

    private fun allGranted() = perms.all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val b = Button(this)
        b.text = "Victor Start Karo"
        b.textSize = 22f
        b.setOnClickListener {
            if (allGranted()) startVictor() else requestPermissions(perms, 1)
        }
        setContentView(b)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (allGranted()) startVictor()
        else Toast.makeText(this, "Sab permissions allow karo", Toast.LENGTH_LONG).show()
    }

    private fun startVictor() {
        ContextCompat.startForegroundService(this, Intent(this, CallService::class.java))
        Toast.makeText(this, "Victor chalu ho gaya", Toast.LENGTH_SHORT).show()
    }
}
