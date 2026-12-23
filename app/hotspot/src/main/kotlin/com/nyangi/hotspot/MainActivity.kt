package com.nyangi.hotspot

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.SignalScanner
import com.nyangi.proctor.scan.scanProblems
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CollectorModel(app: Application) : AndroidViewModel(app) {
    private val root = File(app.filesDir, "sessions")
    private val exports = File(app.cacheDir, "export")
    val session = MutableStateFlow<Session?>(null)
    val saved = MutableStateFlow<List<String>>(emptyList())

    init { refresh() }

    fun refresh() {
        viewModelScope.launch { saved.value = withContext(Dispatchers.IO) { root.list().orEmpty().sortedDescending() } }
    }

    fun start(setup: Setup) {
        val app = getApplication<Application>()
        session.value?.close()
        session.value = Session(
            ScannerFeed(SignalScanner.wifiOnly(app)), setup,
            PhoneInfo(Build.MODEL, Build.VERSION.SDK_INT, BuildConfig.VERSION_NAME), root,
            SystemClock::elapsedRealtime, throttled = { app.wifiThrottled() },
        ).also { it.resumeScan() }
    }

    fun leave() {
        session.value?.close()
        session.value = null
        refresh()
    }

    /** [id]가 지금 세션이면 라벨까지 반영하고, 지난 세션이면 저장된 파일을 그대로 묶는다. */
    suspend fun export(id: String): File {
        val current = session.value?.takeIf { it.id == id }
        return current?.export(exports) ?: withContext(Dispatchers.IO) { SessionFiles(File(root, id)).zipInto(exports) }
    }

    override fun onCleared() {
        session.value?.close()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val model: CollectorModel = viewModel()
            val session by model.session.collectAsStateWithLifecycle()
            val saved by model.saved.collectAsStateWithLifecycle()
            var problems by remember { mutableStateOf(wifiProblems(this)) }
            var message by remember { mutableStateOf<String?>(null) }
            val scope = rememberCoroutineScope()

            val owner = LocalLifecycleOwner.current
            LaunchedEffect(owner) {
                owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) { problems = wifiProblems(this@MainActivity); delay(2_000) }
                }
            }
            LifecycleStartEffect(session) {
                session?.resumeScan()
                onStopOrDispose { session?.leaveScreen() }
            }
            val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
                problems = wifiProblems(this)
                // 두 번 거절하면 안드로이드가 더 묻지 않는다.
                if (granted[ACCESS_FINE_LOCATION] != true && !shouldShowRequestPermissionRationale(ACCESS_FINE_LOCATION)) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
            }
            var savingId by remember { mutableStateOf<String?>(null) }
            val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
                val id = savingId
                if (uri != null && id != null) scope.launch {
                    message = runCatching {
                        val zip = model.export(id)
                        withContext(Dispatchers.IO) { contentResolver.openOutputStream(uri, "wt")!!.use { out -> zip.inputStream().use { it.copyTo(out) } } }
                    }.fold({ "저장했습니다." }, { "저장하지 못했습니다: ${it.message}" })
                }
            }

            CollectorScreen(
                view = session?.view?.collectAsStateWithLifecycle()?.value,
                saved = saved,
                problems = problems,
                message = message,
                actions = Actions(
                    start = { message = null; model.start(it) },
                    fix = { problem ->
                        when (problem) {
                            ScanProblem.PERMISSION -> askPermission.launch(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION))
                            ScanProblem.LOCATION_OFF -> open(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                            ScanProblem.WIFI_THROTTLED -> open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                            else -> open(Settings.ACTION_WIFI_SETTINGS)
                        }
                    },
                    pause = { session?.pause() },
                    resume = { session?.resume() },
                    finishStage = { session?.finishStage() },
                    startHotspot = { session?.startHotspot() },
                    extend = { session?.extend() },
                    setTarget = { key, on -> session?.setTarget(key, on) },
                    share = { id ->
                        scope.launch { runCatching { share(model.export(id)) }.onFailure { message = "공유하지 못했습니다: ${it.message}" } }
                    },
                    save = { id -> savingId = id; saveFile.launch("$id.zip") },
                    leave = { message = null; model.leave() },
                ),
            )
        }
    }

    private fun open(action: String) {
        runCatching { startActivity(Intent(action)) }.onFailure { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    private fun share(zip: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", zip)
        val send = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(zip.name, uri)
        startActivity(Intent.createChooser(send, "측정 결과 공유"))
    }
}

/** 이 앱은 Wi-Fi만 재므로 블루투스 문제는 뺀다. */
private fun wifiProblems(context: Context): Set<ScanProblem> = buildSet {
    if (ContextCompat.checkSelfPermission(context, ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) add(ScanProblem.PERMISSION)
    addAll(scanProblems(context) - ScanProblem.PERMISSION - ScanProblem.BLUETOOTH_OFF)
}

private fun Context.wifiThrottled(): Boolean? =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) null
    else applicationContext.getSystemService(WifiManager::class.java)?.isScanThrottleEnabled
