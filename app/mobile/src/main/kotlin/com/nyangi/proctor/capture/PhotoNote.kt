package com.nyangi.proctor.capture

import com.nyangi.proctor.core.CapturedPhoto
import java.io.File
import kotlin.math.PI
import kotlin.math.atan
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 사진 옆에 같은 이름의 .json으로 남기는 값. 사진과 함께 옮기면 다른 기기에서도 구조도를 다시 만들 수 있다. */
@Serializable
data class PhotoNote(
    val rotation: List<Float>,
    val fovDeg: Float,
    val takenAt: Long,
    val phone: String,
    /** 회전값을 잰 때와 사진이 찍힌 때의 차이. */
    val rotationLagMs: Float,
)

private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

private fun noteFile(photo: File) = File(photo.path.substringBeforeLast('.') + ".json")

fun saveNote(photo: File, note: PhotoNote) = noteFile(photo).writeText(json.encodeToString(note))

/** 사진이 지워져 혼자 남은 값을 지운다. */
fun deleteOrphanNotes(folder: File) {
    folder.listFiles { f -> f.extension == "json" }.orEmpty()
        .filterNot { File(it.path.removeSuffix("json") + "jpg").exists() }
        .forEach(File::delete)
}

/** 앱으로 찍어 둔 사진을 다시 읽는다. 옆에 값이 없으면 null이다. */
fun readPhoto(photo: File): CapturedPhoto? {
    val file = noteFile(photo).takeIf(File::exists) ?: return null
    val note = json.decodeFromString<PhotoNote>(file.readText())
    return CapturedPhoto(photo.path, note.rotation.toFloatArray(), note.fovDeg)
}

/**
 * 사진 긴 변의 화각. 센서보다 사진이 길쭉하지 않으면 센서의 긴 쪽이 잘려 나간다.
 *
 * sensorLong과 sensorShort는 실제로 쓰는 센서 크기(mm), focal은 초점거리(mm), aspect는 사진의 긴 변 나누기 짧은 변이다.
 */
fun longSideFov(sensorLong: Float, sensorShort: Float, focal: Float, aspect: Float): Float {
    val used = minOf(sensorLong, sensorShort * aspect)
    return (2 * atan(used / (2 * focal)) * 180 / PI).toFloat()
}
