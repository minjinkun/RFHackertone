package com.nyangi.proctor.capture

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/** 카메라 권한이 있으면 [content]를, 없으면 권한을 묻고 버튼을 보여 준다. */
@Composable
internal fun WithCamera(modifier: Modifier, content: @Composable () -> Unit) {
    val context = LocalContext.current
    var allowed by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(RequestPermission()) { allowed = it }
    if (allowed) return content()
    LaunchedEffect(Unit) { ask.launch(Manifest.permission.CAMERA) }
    Box(modifier, contentAlignment = Alignment.Center) {
        Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("카메라 허용") }
    }
}
