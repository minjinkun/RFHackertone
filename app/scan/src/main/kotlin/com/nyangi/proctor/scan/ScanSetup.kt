package com.nyangi.proctor.scan

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.BLUETOOTH_SCAN
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/** 스캔을 막거나 결과를 줄이는 문제 */
enum class ScanProblem {
    /** [scanPermissions]를 요청해야 한다. "정확한 위치"까지 허용해야 한다. */
    PERMISSION,
    BLUETOOTH_OFF,
    WIFI_OFF,

    /** 위치가 꺼져 있으면 결과가 오지 않는다. */
    LOCATION_OFF,

    /** 2분에 네 번만 검색할 수 있다. 개발자 옵션에서 Wi-Fi 검색 제한을 꺼야 한다. */
    WIFI_THROTTLED,
}

/** 화면에서 요청할 권한 */
val scanPermissions: Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION, BLUETOOTH_SCAN)
    } else {
        arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
    }

fun scanProblems(context: Context): Set<ScanProblem> = buildSet {
    if (scanPermissions.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) {
        add(ScanProblem.PERMISSION)
    }
    if (context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled != true) add(ScanProblem.BLUETOOTH_OFF)

    val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    if (wifi?.canScan() != true) add(ScanProblem.WIFI_OFF)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wifi?.isScanThrottleEnabled == true) add(ScanProblem.WIFI_THROTTLED)

    val location = context.getSystemService(LocationManager::class.java)
    if (location == null || !LocationManagerCompat.isLocationEnabled(location)) add(ScanProblem.LOCATION_OFF)
}
