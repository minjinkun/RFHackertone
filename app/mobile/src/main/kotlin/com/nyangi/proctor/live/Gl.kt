package com.nyangi.proctor.live

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.opengl.GLUtils
import com.google.ar.core.Camera
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

// 모두 GL 스레드에서만 부른다.

internal class Program(vertex: String, fragment: String) {
    private val id = glCreateProgram()
    private val places = HashMap<String, Int>()

    init {
        for ((kind, code) in listOf(GL_VERTEX_SHADER to vertex, GL_FRAGMENT_SHADER to fragment)) {
            val shader = glCreateShader(kind)
            glShaderSource(shader, code)
            glCompileShader(shader)
            val ok = IntArray(1).also { glGetShaderiv(shader, GL_COMPILE_STATUS, it, 0) }[0]
            check(ok != 0) { "셰이더 오류: ${glGetShaderInfoLog(shader)}" }
            glAttachShader(id, shader)
        }
        glLinkProgram(id)
        val ok = IntArray(1).also { glGetProgramiv(id, GL_LINK_STATUS, it, 0) }[0]
        check(ok != 0) { "셰이더 연결 오류: ${glGetProgramInfoLog(id)}" }
    }

    fun use() = glUseProgram(id)

    operator fun get(name: String): Int = places.getOrPut(name) { glGetUniformLocation(id, name) }
}

/** 네모 하나. 꼭짓점은 (0,0) (1,0) (0,1) (1,1)이다. */
internal class Square {
    private val corners = floats(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    fun draw() {
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, corners)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisableVertexAttribArray(0)
    }
}

internal fun floats(values: FloatArray): FloatBuffer =
    ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }

/** ARCore가 채워 주는 카메라 장면을 화면에 깐다. */
internal class CameraPicture {
    val texture: Int = IntArray(1).also { glGenTextures(1, it, 0) }[0]
    private val program = Program(
        """#version 300 es
        layout(location = 0) in vec2 at;
        layout(location = 1) in vec2 from;
        out vec2 uv;
        void main() { uv = from; gl_Position = vec4(at, 0.0, 1.0); }""",
        """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;
        uniform samplerExternalOES picture;
        in vec2 uv;
        out vec4 color;
        void main() { color = vec4(texture(picture, uv).rgb, 1.0); }""",
    )
    private val corners = floats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val from = floats(FloatArray(8))
    private var fresh = true

    init {
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        for (side in intArrayOf(GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T)) glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, side, GL_CLAMP_TO_EDGE)
        for (size in intArrayOf(GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER)) glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, size, GL_LINEAR)
    }

    fun draw(frame: Frame) {
        if (fresh || frame.hasDisplayGeometryChanged()) {
            corners.position(0)
            from.position(0)
            frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, corners, Coordinates2d.TEXTURE_NORMALIZED, from)
            fresh = false
        }
        program.use()
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        glUniform1i(program["picture"], 0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        corners.position(0)
        from.position(0)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, corners)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 0, from)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisableVertexAttribArray(0)
        glDisableVertexAttribArray(1)
    }
}

/** 카메라 장면의 어느 부분을 모델에 보일지. */
internal enum class Part { WHOLE, LEFT, RIGHT }

/** 모델에 넣을 장면 하나. look은 그 장면을 본 카메라다. */
internal class Picture(
    val look: Look, val pixels: ByteBuffer, val part: Part,
    /** 카메라가 이 장면을 찍은 시각(ns). */
    val at: Long,
    private val turn: FloatArray, private val lens: FloatArray,
) {
    /** 장면의 (x, y)가 카메라에 찍히지 않은 곳인지. 휴대폰이 기울면 바로 세운 장면의 귀퉁이가 빈다. */
    fun isOutside(x: Double, y: Double): Boolean {
        fun axis(i: Int) = turn[i] * x + turn[i + 3] * y + turn[i + 6]
        val depth = -axis(2)
        if (depth <= 0) return true
        val px = lens[2] + lens[0] * axis(0) / depth
        val py = lens[3] - lens[1] * axis(1) / depth
        return px < 0.004 || py < 0.004 || px > 0.996 || py > 0.996
    }
}

/**
 * 카메라 장면을 모델 입력 크기로 줄여서 메모리로 가져온다.
 *
 * GPU가 휴대폰의 기울기까지 바로잡아 그리므로 모델은 늘 똑바로 선 장면을 본다.
 * 다 그려질 때까지 기다리지 않고 다음 장면을 그릴 때 받아서, 화면이 멈칫하지 않는다.
 */
internal class PictureReader(private val size: Int) {
    private val program = Program(
        """#version 300 es
        layout(location = 0) in vec2 at;
        uniform vec2 reach;
        out vec2 ray;
        void main() {
            // 읽을 때 첫 줄이 장면의 맨 위가 되게 뒤집어 그린다.
            ray = vec2(at.x * 2.0 - 1.0, 1.0 - at.y * 2.0) * reach;
            gl_Position = vec4(at * 2.0 - 1.0, 0.0, 1.0);
        }""",
        """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;
        uniform samplerExternalOES picture;
        uniform mat3 turn;
        uniform vec4 lens;
        in vec2 ray;
        out vec4 color;
        vec3 seen(vec2 at) {
            vec3 r = turn * vec3(at, 1.0);
            vec2 p = vec2(lens.z - lens.x * r.x / r.z, lens.w + lens.y * r.y / r.z);
            if (r.z >= 0.0 || p.x < 0.0 || p.y < 0.0 || p.x > 1.0 || p.y > 1.0) return vec3(0.45);
            return texture(picture, p).rgb;
        }
        void main() {
            // 장면을 크게 줄이므로 한 점에 여러 곳을 평균 낸다.
            vec2 x = dFdx(ray) / 3.0;
            vec2 y = dFdy(ray) / 4.0;
            vec3 sum = seen(ray - x - y) + seen(ray - y) + seen(ray + x - y) + seen(ray - x + y) + seen(ray + y) + seen(ray + x + y);
            color = vec4(sum / 6.0, 1.0);
        }""",
    )
    private val square = Square()
    private val canvas = IntArray(1)
    private val image = IntArray(1)
    private val box = IntArray(1)
    private var fence = 0L
    private var waiting: Pending? = null

    private class Pending(val look: Look, val part: Part, val at: Long, val turn: FloatArray, val lens: FloatArray)

    val idle get() = waiting == null

    init {
        glGenTextures(1, image, 0)
        glBindTexture(GL_TEXTURE_2D, image[0])
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, size, size)
        glGenFramebuffers(1, canvas, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, canvas[0])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, image[0], 0)
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "장면을 줄일 자리를 만들지 못했습니다." }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glGenBuffers(1, box, 0)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, box[0])
        glBufferData(GL_PIXEL_PACK_BUFFER, size * size * 4, null, GL_STREAM_READ)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
    }

    /** 지금 카메라 장면에서 [part]를 줄이기 시작한다. 화면 크기는 부른 쪽이 되돌린다. */
    fun start(camera: Camera, texture: Int, part: Part, at: Long) {
        val aim = Aim(camera)
        val look = aim.look(part)
        val turn = aim.turn(look)
        glBindFramebuffer(GL_FRAMEBUFFER, canvas[0])
        glViewport(0, 0, size, size)
        program.use()
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        glUniform1i(program["picture"], 0)
        glUniform2f(program["reach"], look.tanX.toFloat(), look.tanY.toFloat())
        glUniformMatrix3fv(program["turn"], 1, false, turn, 0)
        glUniform4fv(program["lens"], 1, aim.lens, 0)
        square.draw()
        glBindBuffer(GL_PIXEL_PACK_BUFFER, box[0])
        glReadPixels(0, 0, size, size, GL_RGBA, GL_UNSIGNED_BYTE, 0)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
        fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        glFlush()
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        waiting = Pending(look, part, at, turn, aim.lens)
    }

    /** 다 줄였으면 [into]에 옮겨 담아 돌려주고, 아직이면 null을 돌려준다. */
    fun take(into: ByteBuffer): Picture? {
        val now = waiting ?: return null
        val state = glClientWaitSync(fence, 0, 0)
        if (state != GL_ALREADY_SIGNALED && state != GL_CONDITION_SATISFIED) return null
        glDeleteSync(fence)
        waiting = null
        glBindBuffer(GL_PIXEL_PACK_BUFFER, box[0])
        val from = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, size * size * 4, GL_MAP_READ_BIT) as ByteBuffer?
        if (from != null) {
            into.clear()
            into.put(from)
            into.flip()
            glUnmapBuffer(GL_PIXEL_PACK_BUFFER)
        }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
        return if (from == null) null else Picture(now.look, into, now.part, now.at, now.turn, now.lens)
    }
}

/** 뒷줄 책상이 몰려 있는 곳. 눈높이 조금 위에서 이만큼 아래까지다(탄젠트). */
private const val ABOVE_LEVEL = 0.05

/** 지금 카메라가 향한 곳. ARCore의 카메라 축은 x가 센서의 오른쪽, y가 위쪽, z가 뒤쪽이다. */
private class Aim(camera: Camera) {
    private val pose = camera.pose
    private val right = pose.xAxis
    private val up = pose.yAxis
    private val back = pose.zAxis

    /** 초점거리와 한가운데. 장면의 가로와 세로를 1로 본 값이다. */
    val lens: FloatArray = camera.textureIntrinsics.run {
        val (width, height) = imageDimensions
        floatArrayOf(focalLength[0] / width, focalLength[1] / height, principalPoint[0] / width, principalPoint[1] / height)
    }

    /** 휴대폰을 세로로 들었으면 센서의 가로가 장면의 세로다. */
    private val upright = abs(up[1]) >= abs(right[1])
    private val tanX = 0.5 / lens[if (upright) 0 else 1]
    private val tanY = 0.5 / lens[if (upright) 1 else 0]

    fun look(part: Part): Look {
        val yaw = atan2(-back[0].toDouble(), back[2].toDouble())
        val pitch = asin(-back[1].toDouble().coerceIn(-1.0, 1.0))
        val a = pose.tx().toDouble()
        val b = -pose.tz().toDouble()
        val h = pose.ty().toDouble()
        if (part == Part.WHOLE) return Look(a, b, h, yaw, pitch, tanX, tanY)
        // 장면 절반을 크게 본다. 위아래로는 눈높이 바로 아래를 담되 장면 밖으로 나가지 않게 한다.
        val halfX = 0.56 * tanX
        val halfY = 0.62 * tanY
        val aside = atan(tanX - halfX) * if (part == Part.LEFT) -1 else 1
        val spare = atan(tanY - halfY)
        val level = atan(ABOVE_LEVEL) - atan(halfY)
        return Look(a, b, h, yaw + aside / max(0.5, cos(pitch)), level.coerceIn(pitch - spare, pitch + spare), halfX, halfY)
    }

    /** 바로 세운 장면의 (x, y, 1)을 카메라 축으로 바꾸는 행렬. 열부터 적는다. */
    fun turn(look: Look): FloatArray {
        val sy = sin(look.yaw)
        val cy = cos(look.yaw)
        val sp = sin(look.pitch)
        val cp = cos(look.pitch)
        // 방 좌표 (a, b, h)는 ARCore 좌표 (x, -z, y)다.
        val x = doubleArrayOf(cy, 0.0, sy)
        val y = doubleArrayOf(-sp * sy, cp, sp * cy)
        val ahead = doubleArrayOf(cp * sy, sp, -cp * cy)
        return FloatArray(9) { i ->
            val from = when (i / 3) { 0 -> x; 1 -> y; else -> ahead }
            val axis = when (i % 3) { 0 -> right; 1 -> up; else -> back }
            (from[0] * axis[0] + from[1] * axis[1] + from[2] * axis[2]).toFloat()
        }
    }
}

/** 책상 위에 까는 칸의 종류. */
enum class TileKind {
    /** 찾은 책상과, 있다고 보고 채운 책상. 어두운 칸에 흰 테두리, 좌석 이름을 쓴다. */
    FOUND,
    /** 보였지만 아직 확인하는 중인 책상. */
    CHECKING,
}

/** 화면에 그릴 칸 하나. 자리는 ARCore 좌표(m)다. */
class DeskTile(
    val id: Int,
    /** 가까운 쪽 왼쪽 모서리. */
    val x: Float, val y: Float, val z: Float,
    /** 방의 방향. RoomFrame.turn과 같다. */
    val heading: Float,
    val width: Float, val depth: Float,
    val kind: TileKind,
    /** 왼쪽부터 좌석 이름. 아직 정하지 못했으면 비어 있다. */
    val names: List<String> = emptyList(),
)

/** 책상 상판 위에 구조도의 칸을 깐다. 카메라 장면과 같은 때의 자리로 그려서 책상과 함께 움직인다. */
internal class TilePainter {
    private val square = Square()
    private val program = Program(
        """#version 300 es
        layout(location = 0) in vec2 at;
        uniform mat4 place;
        uniform vec2 size;
        out vec2 p;
        void main() { p = at * size; gl_Position = place * vec4(p.x, 0.0, -p.y, 1.0); }""",
        """#version 300 es
        precision highp float;
        uniform vec2 size;
        uniform vec4 fill;
        uniform vec4 line;
        uniform float thick;
        uniform float seats;
        uniform float dash;
        in vec2 p;
        out vec4 color;
        float pixels(float d) { return d / max(length(vec2(dFdx(d), dFdy(d))), 1e-6); }
        void main() {
            float r = min(0.05, 0.2 * size.y);
            vec2 q = abs(p - size * 0.5) - size * 0.5 + r;
            float inside = -(length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r);
            float edge = pixels(inside);
            float cover = clamp(edge + 0.5, 0.0, 1.0);
            float ink = 1.0 - smoothstep(thick - 0.5, thick + 0.5, edge);
            // 좌석 사이의 선은 테두리보다 가늘다.
            float seat = size.x / seats;
            float split = abs(p.x - seat * floor(p.x / seat + 0.5));
            if (seats > 1.5 && p.x > seat * 0.5 && p.x < size.x - seat * 0.5)
                ink = max(ink, 0.6 * (1.0 - smoothstep(0.5 * thick - 0.5, 0.5 * thick + 0.5, pixels(split))));
            if (dash > 0.5) ink *= step(0.5, fract((p.x + p.y) / 0.16));
            vec4 body = mix(fill, line, ink);
            color = vec4(body.rgb, body.a * cover);
        }""",
    )
    private val place = FloatArray(16)
    private val model = FloatArray(16)

    /** [thick]은 테두리 굵기(픽셀)다. shown은 0에서 1까지 나타난 정도다. */
    fun draw(tile: DeskTile, camera: FloatArray, thick: Float, shown: Float) {
        val c = cos(tile.heading)
        val s = sin(tile.heading)
        // 줄 방향이 x, 뒤쪽이 -z인 좌표를 ARCore 좌표로 옮긴다.
        model.fill(0f)
        model[0] = c
        model[2] = s
        model[5] = 1f
        model[8] = -s
        model[10] = c
        model[12] = tile.x
        model[13] = tile.y
        model[14] = tile.z
        model[15] = 1f
        android.opengl.Matrix.multiplyMM(place, 0, camera, 0, model, 0)
        val found = tile.kind == TileKind.FOUND
        program.use()
        glUniformMatrix4fv(program["place"], 1, false, place, 0)
        glUniform2f(program["size"], tile.width, tile.depth)
        glUniform1f(program["thick"], if (found) thick else 0.7f * thick)
        glUniform1f(program["seats"], tile.names.size.coerceAtLeast(1).toFloat())
        // 점선은 직접 확인하지 못한 것에만 쓴다.
        glUniform1f(program["dash"], if (found) 0f else 1f)
        glUniform4f(program["fill"], NIGHT[0], NIGHT[1], NIGHT[2], if (found) 0.62f * shown else 0f)
        glUniform4f(program["line"], BRIGHT[0], BRIGHT[1], BRIGHT[2], shown)
        square.draw()
    }

    /** 막 찾은 책상을 희게 빛낸다. 책상보다 조금 넓게 한 번 더 그려 빛이 번진 것처럼 보이게 한다. */
    fun glow(tile: DeskTile, camera: FloatArray, thick: Float, light: Float) {
        for ((more, fill, line) in GLOW) {
            val c = cos(tile.heading)
            val s = sin(tile.heading)
            val wide = DeskTile(
                tile.id, tile.x - more * c - more * s, tile.y, tile.z - more * s + more * c, tile.heading,
                tile.width + 2 * more, tile.depth + 2 * more, TileKind.FOUND,
            )
            draw(wide, camera, thick, 0f)
            glUniform4f(program["fill"], BRIGHT[0], BRIGHT[1], BRIGHT[2], fill * light)
            glUniform4f(program["line"], BRIGHT[0], BRIGHT[1], BRIGHT[2], line * light)
            square.draw()
        }
    }
}

/** 책상보다 넓힌 정도(m), 채움과 테두리의 진하기. */
private val GLOW = listOf(Triple(0.16f, 0.22f, 0.22f), Triple(0.07f, 0.3f, 0.3f), Triple(0f, 0.72f, 1f))

// DESIGN.md의 밤과 밝은 글자.
private val NIGHT = floatArrayOf(0x13 / 255f, 0x11 / 255f, 0x16 / 255f)
private val BRIGHT = floatArrayOf(0xF3 / 255f, 0xF0 / 255f, 0xF4 / 255f)

private const val LETTERS = "ABCDEFGHIJKLMNOPQRST0123456789"

/** 좌석 이름을 늘 바로 선 글자로 쓴다. 상판에 눕혀 쓰면 멀리서 납작해져 읽을 수 없다. */
internal class NamePainter {
    private val program = Program(
        """#version 300 es
        layout(location = 0) in vec4 at;
        out vec2 uv;
        void main() { uv = at.zw; gl_Position = vec4(at.xy, 0.0, 1.0); }""",
        """#version 300 es
        precision mediump float;
        uniform sampler2D letters;
        uniform vec4 ink;
        in vec2 uv;
        out vec4 color;
        void main() { color = vec4(ink.rgb, ink.a * texture(letters, uv).a); }""",
    )
    private val texture = IntArray(1)
    private val widths: FloatArray
    private val corners = floats(FloatArray(6 * 4 * 8))

    init {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = LETTER * 0.86f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        widths = FloatArray(LETTERS.length) { paint.measureText(LETTERS, it, it + 1) / LETTER }
        val sheet = Bitmap.createBitmap(LETTER * LETTERS.length, LETTER, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        val high = -paint.fontMetrics.run { ascent * 0.76f }
        for (i in LETTERS.indices) canvas.drawText(LETTERS, i, i + 1, i * LETTER + (LETTER - widths[i] * LETTER) / 2, LETTER / 2 + high / 2, paint)
        glGenTextures(1, texture, 0)
        glBindTexture(GL_TEXTURE_2D, texture[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, sheet, 0)
        glGenerateMipmap(GL_TEXTURE_2D)
        sheet.recycle()
    }

    /** 화면 좌표(픽셀, 왼쪽 위가 원점) (x, y)를 가운데로 높이 [size]픽셀의 이름을 쓴다. */
    fun draw(name: String, x: Float, y: Float, size: Float, width: Int, height: Int, shown: Float) {
        val picked = name.map(LETTERS::indexOf).filter { it >= 0 }.take(8)
        if (picked.isEmpty()) return
        var left = x - picked.sumOf { widths[it].toDouble() }.toFloat() * size / 2
        corners.clear()
        for (i in picked) {
            // 글자 폭만큼만 나아가되 그림은 칸 전체를 옮긴다.
            val from = left - (1 - widths[i]) / 2 * size
            for ((cx, cy) in QUAD) {
                corners.put((from + cx * size) / width * 2 - 1)
                corners.put(1 - (y - size / 2 + cy * size) / height * 2)
                corners.put((i + cx) / LETTERS.length)
                corners.put(cy)
            }
            left += widths[i] * size
        }
        corners.flip()
        program.use()
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, texture[0])
        glUniform1i(program["letters"], 0)
        glUniform4f(program["ink"], BRIGHT[0], BRIGHT[1], BRIGHT[2], shown)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 4, GL_FLOAT, false, 0, corners)
        glDrawArrays(GL_TRIANGLES, 0, picked.size * 6)
        glDisableVertexAttribArray(0)
    }

    private companion object {
        const val LETTER = 96
        val QUAD = listOf(0f to 0f, 1f to 0f, 0f to 1f, 0f to 1f, 1f to 0f, 1f to 1f)
    }
}
