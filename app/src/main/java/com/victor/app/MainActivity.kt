package com.victor.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private lateinit var keyBox: EditText

    private val perms: Array<String> by lazy {
        val l = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.CALL_PHONE,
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
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(40, 80, 40, 40)

        keyBox = EditText(this)
        keyBox.hint = "Groq API key yahan paste karo"
        keyBox.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyBox.setText(getSharedPreferences("victor", MODE_PRIVATE).getString("groq", ""))
        layout.addView(keyBox)

        val b = Button(this)
        b.text = "Victor Start Karo"
        b.textSize = 22f
        b.setOnClickListener {
            getSharedPreferences("victor", MODE_PRIVATE)
                .edit().putString("groq", keyBox.text.toString().trim()).apply()
            if (allGranted()) startVictor() else requestPermissions(perms, 1)
        }
        layout.addView(b)
        setContentView(layout)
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
