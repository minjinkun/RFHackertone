package com.nyangi.proctor.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.SetupState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val SHOTS = listOf("왼쪽", "가운데", "오른쪽")

/** 카메라 장면 위에 글자를 얹을 때 까는 어두운 바탕. */
val Veil = Color.Black.copy(alpha = 0.65f)

/** 교탁에서 휴대폰을 가로로 들고 세 장을 찍는다. */
@Composable
fun CameraScreen(
    setup: SetupState,
    onTake: () -> Unit,
    onRemove: (Int) -> Unit,
    onFind: () -> Unit,
    onDone: () -> Unit,
    onClose: () -> Unit,
    cameraPreview: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 찾기를 누른 뒤 오류 없이 끝나면 구조도 화면으로 넘어간다.
    var asked by remember { mutableStateOf(false) }
    var worked by remember { mutableStateOf(false) }
    var old by remember { mutableStateOf<ClassroomLayout?>(null) }
    LaunchedEffect(asked, setup.working, setup.layout, setup.error) {
        if (!asked) return@LaunchedEffect
        if (setup.working) worked = true
        else if (setup.error != null) asked = false
        else if (worked || setup.layout != old) onDone()
    }

    // 사진은 찍은 순서로 쌓인다. 하나를 지우면 그 자리를 맨 뒤로 보내서 다음 사진이 채우게 한다.
    var order by rememberSaveable { mutableStateOf(SHOTS.indices.toList()) }
    val taken = order.take(setup.photos.size)
    val next = order.getOrNull(setup.photos.size)

    Row(modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.weight(1f).fillMaxHeight()) {
            cameraPreview(Modifier.fillMaxSize())
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp), Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IconButton(onClose, Modifier.size(48.dp).background(Veil, CircleShape)) { Icon(Icons.Close, "닫기", tint = Bright) }
                    Column(Modifier.background(Veil, RoundedCornerShape(8.dp)).padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Text(
                            when {
                                setup.error != null -> setup.error
                                setup.working -> "사진 ${setup.photos.size}장에서 책상을 찾고 있습니다"
                                next == null -> "다 찍었습니다. 구조도를 만들어 주세요"
                                else -> "교탁에서 ${SHOTS[next]} 자리가 모두 보이게 찍어 주세요"
                            },
                            color = Bright,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (setup.error == null && !setup.working && next != null) Hint("학생이 들어오기 전 빈 교실에서 찍으면 책상이 가려지지 않습니다", color = Bright)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SHOTS.forEachIndexed { slot, name ->
                        val index = taken.indexOf(slot)
                        Shot(name, setup.photos.getOrNull(index), slot == next && !setup.working, !setup.working) {
                            order = order - slot + slot
                            onRemove(index)
                        }
                    }
                }
            }
        }
        Column(
            Modifier.fillMaxHeight().background(Night).windowInsetsPadding(WindowInsets.safeDrawing).width(168.dp).padding(12.dp),
            Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
            Alignment.CenterHorizontally,
        ) {
            if (setup.working) {
                CircularProgressIndicator(color = Bright, trackColor = Edge)
                Text("찾는 중", color = Bright, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            } else {
                Shutter(next != null, onTake)
                // 다 찍었으면 이것이 다음에 할 일이다.
                val find = { old = setup.layout; worked = false; asked = true; onFind() }
                if (next == null) MainButton("구조도 만들기", find) else SideButton("구조도 만들기", find, enabled = setup.photos.isNotEmpty())
            }
        }
    }
}

@Composable
private fun Shutter(enabled: Boolean, onClick: () -> Unit) {
    val color = if (enabled) Bright else Frame
    Box(
        Modifier.size(84.dp).clip(CircleShape).border(4.dp, color, CircleShape)
            .clickable(enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "사진 찍기" }
            .padding(9.dp)
            .background(color, CircleShape),
    )
}

@Composable
private fun Shot(name: String, photo: CapturedPhoto?, next: Boolean, removable: Boolean, onRemove: () -> Unit) {
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier.size(116.dp, 78.dp).clip(shape).background(Veil).border(if (next) 3.dp else 1.dp, if (next || photo != null) Bright else Frame, shape),
    ) {
        if (photo != null) {
            thumbnail(photo.path)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            if (removable) IconButton(onRemove, Modifier.align(Alignment.TopEnd).size(48.dp)) {
                Icon(Icons.Close, "$name 사진 지우기", Modifier.background(Veil, CircleShape).padding(4.dp), tint = Bright)
            }
        }
        Text(
            name,
            Modifier.align(Alignment.BottomStart).background(if (photo != null) Veil else Color.Transparent).padding(horizontal = 8.dp, vertical = 4.dp),
            color = Bright,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
private fun thumbnail(path: String): ImageBitmap? = produceState<ImageBitmap?>(null, path) {
    value = withContext(Dispatchers.IO) {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, size)
        val shrink = (size.outWidth / 400).coerceAtLeast(1)
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = shrink })?.asImageBitmap()
    }
}.value
