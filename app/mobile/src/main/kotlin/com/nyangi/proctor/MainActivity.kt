package com.nyangi.proctor

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.ui.NyangiApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { NyangiApp(SetupState(layout = Samples.small), Samples.alert, Samples.NoActions) {} }
    }
}
