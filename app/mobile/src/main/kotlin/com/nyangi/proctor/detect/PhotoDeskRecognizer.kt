package com.nyangi.proctor.detect

import android.content.Context
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.layout.LayoutSolver
import com.nyangi.proctor.layout.photoPose
import com.nyangi.proctor.layout.toLayout
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 사진에서 책상을 찾아 구조도를 만든다. 책상이 모자라 만들 수 없으면 IllegalStateException을 던진다. */
class PhotoDeskRecognizer(context: Context, private val tilesPerSide: Int = 2) : DeskRecognizer {
    private val app = context.applicationContext
    private val detecting = Mutex()

    /** 줄·칸 수만 바꿔 다시 부를 때 사진을 또 보지 않게 둔다. 키는 사진 경로다. */
    private val seen = ConcurrentHashMap<String, PhotoDetections>()

    override suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout {
        val detected = detect(photos)
        return withContext(Dispatchers.Default) {
            val sightings = boxesForLayout(detected).flatMapIndexed { i, boxes ->
                boxes.map { sightingOf(i, it, detected[i].width, detected[i].height, photos[i].fovDeg) }
            }
            val solution = LayoutSolver.solve(photos.map { photoPose(it.rotation) }, sightings, rows, cols, checkpoint = { ensureActive() })
            checkNotNull(solution) { "책상 ${sightings.size}개로는 구조도를 만들 수 없습니다." }.toLayout()
        }
    }

    suspend fun detect(photos: List<CapturedPhoto>): List<PhotoDetections> = withContext(Dispatchers.Default) {
        detecting.withLock {
            val unseen = photos.map(CapturedPhoto::path).filterNot(seen::containsKey).distinct()
            if (unseen.isNotEmpty()) DeskDetector(app, tilesPerSide).use { detector ->
                for (path in unseen) {
                    ensureActive()
                    seen[path] = detector.detect(path)
                }
            }
            photos.map { seen.getValue(it.path) }
        }
    }
}
