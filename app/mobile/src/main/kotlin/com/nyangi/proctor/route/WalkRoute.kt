package com.nyangi.proctor.route

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.layout.problems
import com.nyangi.proctor.place.toMeters
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.hypot

/** 바깥쪽 길과 가장 가까운 책상 가운데 사이의 거리(칸, 줄 단위). */
const val OUTSIDE = 0.75f

private const val SAME = 1e-3f

/** 막힌 통로 구간의 두 끝. */
data class Blocked(val from: GridPoint, val to: GridPoint)

data class RouteRequest(
    /** 감독관이 아직 확정하지 않았으면 null. */
    val layout: ClassroomLayout?,
    val layoutVersion: Int,
    val start: GridPoint,
    /** 이 순서대로 들른다. */
    val visits: List<GridPoint>,
    val blocked: List<Blocked> = emptyList(),
    /** false면 책상 양옆 바깥쪽으로는 걸을 수 없다. */
    val sidesOpen: Boolean = true,
)

enum class RouteStatus { READY, NEEDS_LAYOUT, NO_PATH }

data class RouteResult(
    val layoutVersion: Int,
    val status: RouteStatus,
    /** 걷는 순서대로 꺾이는 곳과 들르는 곳. READY가 아니면 비어 있다. */
    val points: List<GridPoint> = emptyList(),
    val meters: Double = 0.0,
)

/** 출발점과 방문 지점을 통로로만 잇는다. 책상 사이는 통로로 표시한 곳만 지나간다. */
fun planRoute(request: RouteRequest): RouteResult {
    fun failed(status: RouteStatus) = RouteResult(request.layoutVersion, status)
    val layout = request.layout?.takeIf { it.isUsable } ?: return failed(RouteStatus.NEEDS_LAYOUT)
    val wanted = listOf(request.start) + request.visits
    val walk = WalkGraph(layout, wanted, request.blocked, request.sidesOpen)
    val stops = wanted.map { walk.find(it) ?: return failed(RouteStatus.NO_PATH) }
    var meters = 0.0
    val nodes = mutableListOf(stops.first())
    for ((from, to) in stops.zipWithNext()) {
        val (path, length) = walk.shortest(from).to(to) ?: return failed(RouteStatus.NO_PATH)
        nodes += path.drop(1)
        meters += length
    }
    val keep = stops.toSet()
    val points = nodes.filterIndexed { i, n ->
        i == 0 || i == nodes.lastIndex || n in keep || !straight(walk.nodes[nodes[i - 1]], walk.nodes[n], walk.nodes[nodes[i + 1]])
    }
    return RouteResult(request.layoutVersion, RouteStatus.READY, points.map { walk.nodes[it] }, meters)
}

val ClassroomLayout.isUsable get() = problems().isEmpty()

/** 교탁 앞. 순찰과 측정을 시작하는 곳이다. */
val ClassroomLayout.podiumPoint get() = GridPoint((cols - 1) / 2f, -OUTSIDE)

/** 구조도 좌표 사이의 실제 거리(m)를 잴 좌표. 실제 거리를 재지 않았으면 보통 교실의 책상 간격으로 본다. */
fun ClassroomLayout.metersOf(p: GridPoint): Pair<Double, Double> = toMeters(p) ?: (p.x * (GAP_M + SEAT_M * (desks.maxOfOrNull(Desk::seats) ?: 1)) to p.y * DESK_Y_M)

private const val GAP_M = 0.35
private const val SEAT_M = 0.65
private const val DESK_Y_M = 1.2

private fun near(a: Float, b: Float) = abs(a - b) < SAME

private fun straight(a: GridPoint, b: GridPoint, c: GridPoint) =
    (near(a.x, b.x) && near(b.x, c.x) && (b.y - a.y) * (c.y - b.y) > 0) || (near(a.y, b.y) && near(b.y, c.y) && (b.x - a.x) * (c.x - b.x) > 0)

/** 걸을 수 있는 길. 앞뒤로 걷는 길(양옆과 통로)을 교탁 앞과 맨 뒤의 가로 길이 잇는다. */
class WalkGraph(private val layout: ClassroomLayout, extra: List<GridPoint> = emptyList(), blocked: List<Blocked> = emptyList(), sidesOpen: Boolean = true) {
    private val left = -OUTSIDE
    private val right = layout.cols - 1 + OUTSIDE
    private val front = -OUTSIDE
    private val back = layout.rows - 1 + OUTSIDE

    val nodes = mutableListOf<GridPoint>()
    private val links = mutableListOf<MutableList<Pair<Int, Double>>>()

    init {
        val lanes = layout.aisles.filter { it in 0 until layout.cols - 1 }.map { it + 0.5f } + if (sidesOpen) listOf(left, right) else emptyList()
        for (x in lanes) {
            val ys = List(layout.rows) { it.toFloat() } + front + back + extra.filter { near(it.x, x) && it.y in front..back }.map { it.y }
            connect(ys.sorted().map { node(GridPoint(x, it)) }, blocked)
        }
        for (y in listOf(front, back)) {
            val xs = List(layout.cols) { it.toFloat() } + lanes + layout.podiumPoint.x + extra.filter { near(it.y, y) && it.x in left..right }.map { it.x }
            connect(xs.sorted().map { node(GridPoint(it, y)) }, blocked)
        }
    }

    fun find(p: GridPoint): Int? = nodes.indexOfFirst { near(it.x, p.x) && near(it.y, p.y) }.takeIf { it >= 0 }

    private fun node(p: GridPoint) = find(p) ?: run {
        nodes += p
        links += mutableListOf<Pair<Int, Double>>()
        nodes.lastIndex
    }

    private fun connect(line: List<Int>, blocked: List<Blocked>) {
        for ((a, b) in line.distinct().zipWithNext()) {
            if (blocked.any { it.covers(nodes[a], nodes[b]) }) continue
            val (ax, ay) = layout.metersOf(nodes[a])
            val (bx, by) = layout.metersOf(nodes[b])
            val length = hypot(ax - bx, ay - by)
            links[a] += b to length
            links[b] += a to length
        }
    }

    private fun Blocked.covers(a: GridPoint, b: GridPoint): Boolean {
        fun overlap(p: Float, q: Float, r: Float, s: Float) = minOf(maxOf(p, q), maxOf(r, s)) - maxOf(minOf(p, q), minOf(r, s)) > SAME
        return if (near(a.x, b.x)) near(from.x, a.x) && near(to.x, a.x) && overlap(from.y, to.y, a.y, b.y)
        else near(from.y, a.y) && near(to.y, a.y) && overlap(from.x, to.x, a.x, b.x)
    }

    /** [from]에서 모든 곳까지 가장 짧은 길. */
    fun shortest(from: Int): Paths {
        val length = DoubleArray(nodes.size) { Double.POSITIVE_INFINITY }
        val before = IntArray(nodes.size) { -1 }
        val queue = PriorityQueue<Pair<Int, Double>>(compareBy { it.second })
        length[from] = 0.0
        queue += from to 0.0
        while (true) {
            val (at, so) = queue.poll() ?: break
            if (so > length[at]) continue
            for ((next, step) in links[at]) if (so + step < length[next]) {
                length[next] = so + step
                before[next] = at
                queue += next to so + step
            }
        }
        return Paths(length, before)
    }

    class Paths(val length: DoubleArray, private val before: IntArray) {
        fun to(end: Int): Pair<List<Int>, Double>? =
            if (length[end].isInfinite()) null else generateSequence(end) { n -> before[n].takeIf { it >= 0 } }.toList().reversed() to length[end]
    }
}
