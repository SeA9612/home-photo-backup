package com.homephotobackup.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.homephotobackup.app.ui.AppScreen
import com.homephotobackup.app.ui.AppTheme
import com.homephotobackup.app.ui.AppViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            // 앱 고유 색(숲 초록·황토·미색)을 쓴다. 휴대폰 배경화면 색(Material You)은 따르지 않는다.
            AppTheme {
                val vm: AppViewModel = viewModel()
                AppScreen(vm)
            }
        }
    }
}
