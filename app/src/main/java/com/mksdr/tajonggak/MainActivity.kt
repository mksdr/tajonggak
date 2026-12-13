package com.mksdr.tajonggak

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.mksdr.tajonggak.ui.theme.타종각Theme

class MainActivity : ComponentActivity() {
    private val viewModel: BellViewModel by viewModels()
    private val alarmSettings = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { viewModel.onSettingsResult() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            타종각Theme {
                val bells by viewModel.bells.collectAsState()
                val needsAccess by viewModel.needsAccess.collectAsState()
                BellScreen(
                    bells = bells,
                    needsAccess = needsAccess,
                    onAdd = viewModel::add,
                    onToggle = viewModel::setEnabled,
                    onDelete = viewModel::delete,
                    onSettings = ::openAlarmSettings,
                    onDismiss = viewModel::dismissAccess
                )
            }
        }
    }

    private fun openAlarmSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")
            )
            try {
                alarmSettings.launch(intent)
            } catch (_: ActivityNotFoundException) {
                viewModel.dismissAccess()
                Toast.makeText(this, "설정에서 알람 및 리마인더 권한을 허용해 주세요.", Toast.LENGTH_LONG).show()
            }
        }
    }
}
