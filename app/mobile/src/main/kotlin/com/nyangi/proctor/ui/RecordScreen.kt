package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.data.ReviewStatus

/** 끝난 이벤트. 최근 것부터. */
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
        val waiting = events.count { it.reviewStatus == ReviewStatus.UNREVIEWED }
        Hint(
            "끝난 이벤트 ${events.size}건" + if (waiting > 0) ", 확인 전 ${waiting}건" else ", 모두 표시함",
            Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 12.dp),
        )
        LazyColumn {
            itemsIndexed(events, key = { _, e -> e.eventId }) { i, e ->
                EventRow(i, e, monitor.places[e.eventId], { onEvent(e.eventId) }, "${clockTime(e.startedAt)}부터 ${lengthOf(e.durationSeconds.toLong())}")
            }
        }
    }
}
