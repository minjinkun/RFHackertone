package com.nyangi.hotspot

import com.nyangi.proctor.scan.ZoneMeasurement
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 세션 폴더 하나. 재는 동안 바로바로 덧붙이므로 앱이 꺼져도 그때까지의 데이터가 남는다. */
class SessionFiles(val dir: File) {
    private val raw = File(dir, "raw_rssi.jsonl")
    private val features = File(dir, "features.jsonl")
    private val csv = File(dir, "features.csv")
    private val zones = File(dir, "zone_measurements.jsonl")
    private val manifest = File(dir, "manifest.json")

    init {
        check(dir.isDirectory || dir.mkdirs()) { "저장 폴더를 만들 수 없습니다." }
        listOf(raw, features, zones).forEach { it.createNewFile() }
        if (!csv.exists()) csv.writeText(CSV_HEADER + "\n")
    }

    fun append(row: RawRow) = raw.appendText(rowJson.encodeToString(row) + "\n")

    fun append(zone: ZoneMeasurement, rows: List<FeatureRow>) {
        zones.appendText(zone.toJson() + "\n")
        features.appendText(jsonLines(rows))
        csv.appendText(csvLines(rows))
    }

    /** 시험용 핫스팟을 바꾸면 앞에서 쓴 줄의 라벨도 달라지므로 처음부터 다시 쓴다. */
    fun rewrite(rows: List<FeatureRow>) {
        features.replaceWith(jsonLines(rows))
        csv.replaceWith(CSV_HEADER + "\n" + csvLines(rows))
    }

    fun write(value: Manifest) = manifest.replaceWith(prettyJson.encodeToString(value) + "\n")

    fun zipInto(folder: File): File {
        folder.mkdirs()
        val zip = File(folder, "${dir.name}.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            for (file in listOf(raw, features, csv, zones, manifest)) if (file.exists()) {
                out.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return zip
    }
}

private fun jsonLines(rows: List<FeatureRow>) = rows.joinToString("") { rowJson.encodeToString(it) + "\n" }
private fun csvLines(rows: List<FeatureRow>) = rows.joinToString("") { it.toCsv() + "\n" }

/** 쓰는 도중에 꺼져도 옛 파일이 남는다. */
private fun File.replaceWith(text: String) {
    val next = File(parentFile, "$name.tmp")
    next.writeText(text)
    check(next.renameTo(this)) { "$name 파일을 쓸 수 없습니다." }
}
