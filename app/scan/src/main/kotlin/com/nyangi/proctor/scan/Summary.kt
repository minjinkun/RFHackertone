package com.nyangi.proctor.scan

/** 들은 기록을 기기별로 묶어 신호가 센 순서로 돌려준다. */
internal fun summarize(sightings: Collection<Sighting>, keys: DeviceKeys): List<DeviceReading> =
    sightings.groupBy { it.kind to it.address }
        .map { (device, heard) ->
            val levels = heard.map { it.rssiDbm }.sorted()
            DeviceReading(
                deviceKey = keys.keyOf(device.first, device.second),
                kind = device.first,
                name = heard.filter { it.name != null }.maxByOrNull { it.at }?.name,
                medianRssiDbm = median(levels),
                maxRssiDbm = levels.last(),
                sampleCount = levels.size,
                manufacturerIds = heard.flatMap { it.manufacturerIds }.distinct().sorted(),
            )
        }
        .sortedByDescending { it.medianRssiDbm }

/** Wi-Fi는 몇 초에 한 번만 들려서 중앙값을 내면 앞에 서 있던 자리의 값이 섞인다. 그래서 마지막 값을 쓴다. */
internal fun summarizeLive(sightings: Collection<Sighting>, keys: DeviceKeys, now: Long): List<LiveReading> =
    sightings.groupBy { it.kind to it.address }.values
        .map { heard ->
            val device = summarize(heard, keys).single()
            val last = heard.maxBy { it.at }
            val rssi = if (device.kind == SignalKind.WIFI_AP) last.rssiDbm.toDouble() else device.medianRssiDbm
            LiveReading(device, rssi, now - last.at)
        }
        .sortedByDescending { it.rssiDbm }

private fun median(sorted: List<Int>): Double {
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[middle].toDouble() else (sorted[middle - 1] + sorted[middle]) / 2.0
}
