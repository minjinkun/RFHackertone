package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.data.RfEvent

/** 끝난 이벤트. 놓친 것을 먼저, 그 안에서는 최근 것부터. */
@Composable
fun RecordScreen(monitor: MonitorState, onEvent: (String) -> Unit, modifier: Modifier = Modifier) {
    val events = monitor.snapshot.recentEvents.sortedByDescending { it.endedAt ?: it.updatedAt }
    Column(modifier.fillMaxSize()) {
        TopBar("기록") { monitor.sourceTag()?.let { Tag(it) } }
        ConnectionBand(monitor)
        if (events.isEmpty()) {
            Hint("끝난 이벤트가 아직 없습니다. 평소와 다른 신호가 사라지면 여기에 남습니다.", Modifier.padding(EdgePadding))
            return@Column
        }
        val missed = monitor.missed.mapTo(HashSet()) { it.eventId }
        val (first, rest) = events.partition { it.eventId in missed }
        fun LazyListScope.rows(list: List<RfEvent>) = items(list, key = { it.eventId }) { e ->
            EventRow(e, monitor.places[e.eventId], { onEvent(e.eventId) }, "${clockTime(e.startedAt)}부터 ${lengthOf(e.durationSeconds.toLong())}")
        }
        if (first.isEmpty()) Hint("끝난 이벤트 ${events.size}건, 모두 표시함", Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 12.dp))
        LazyColumn {
            if (first.isNotEmpty()) item {
                SectionTitle(missedWord(first.size), top = 8.dp)
                Hint("확인하기 전에 끝났습니다. 눌러서 살펴보고 표시해 주세요", Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 4.dp))
            }
            rows(first)
            if (first.isNotEmpty() && rest.isNotEmpty()) item { SectionTitle("표시한 이벤트 ${rest.size}건") }
            rows(rest)
        }
    }
}
