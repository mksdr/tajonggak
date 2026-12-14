package com.mksdr.tajonggak

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
                val bells by viewModel.bells.collectAsStateWithLifecycle(initialValue = emptyList())
                val pendingIds by viewModel.pendingIds.collectAsStateWithLifecycle()
                BellScreen(
                    bells = bells,
                    needsAccess = pendingIds.isNotEmpty(),
                    onAdd = viewModel::add,
                    onUpdate = viewModel::update,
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
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:$packageName".toUri()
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
