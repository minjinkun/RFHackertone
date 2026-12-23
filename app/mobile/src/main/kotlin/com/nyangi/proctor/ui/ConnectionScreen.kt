package com.nyangi.proctor.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.SetupState

/** 어디서 신호를 받을지 정한다. 아직 받은 것이 없으면([monitor]가 null) 감독 화면 대신 나온다. */
@Composable
fun ConnectionScreen(
    monitor: MonitorState?,
    onServer: (String) -> Unit,
    onExample: () -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** 감독을 시작하기 전이면 어느 교실인지와 바꾸는 동작을 함께 보여 준다. */
    setup: SetupState? = null,
    onRooms: () -> Unit = {},
    onLogin: ((address: String, username: String, password: String) -> Unit)? = null,
    onLogout: (() -> Unit)? = null,
) {
    var address by rememberSaveable { mutableStateOf(setup?.serverAddress.orEmpty()) }
    var username by rememberSaveable { mutableStateOf(setup?.authUser ?: "admin") }
    var password by rememberSaveable { mutableStateOf("") }
    var asked by rememberSaveable { mutableStateOf(false) }
    val connect = { if (address.isNotBlank()) { asked = true; onServer(address.trim()) } }
    val submitLogin = {
        if (onLogin != null && address.isNotBlank() && username.isNotBlank() && password.isNotEmpty() && setup?.authBusy != true) {
            asked = true
            onLogin(address.trim(), username.trim(), password)
        }
    }
    Column(modifier.fillMaxSize().imePadding()) {
        TopBar(if (monitor == null) "감독 시작" else "연결", onBack) { monitor?.sourceTag()?.let { Tag(it) } }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (setup != null && (setup.layout != null || setup.rooms.isNotEmpty())) LineRow(Modifier.clickable(onClickLabel = "다른 강의실 고르기", onClick = onRooms)) {
                setup.layout?.let { LayoutThumb(it, Modifier.size(60.dp, 46.dp)) }
                Column(Modifier.weight(1f)) {
                    Sentence(setup.layout?.let { setup.room?.short ?: "이름 없는 강의실" } ?: "강의실을 고르지 않았습니다", style = MaterialTheme.typography.titleMedium)
                    Hint(setup.layout?.summary() ?: "저장한 강의실 ${setup.rooms.size}곳")
                }
                Text(if (setup.layout == null) "고르기" else "바꾸기", style = MaterialTheme.typography.labelLarge)
            }
            Column(Modifier.padding(horizontal = EdgePadding, vertical = 14.dp), Arrangement.spacedBy(12.dp)) {
                Text("시험실 서버", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    address,
                    { address = it; asked = false },
                    Modifier.fillMaxWidth(),
                    label = { Text("서버 주소") },
                    placeholder = { Text("192.168.0.10:8000") },
                    supportingText = { Text("서버와 같은 와이파이에 있어야 합니다", style = MaterialTheme.typography.bodyMedium) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = if (onLogin != null) ImeAction.Next else ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { connect() }),
                )
                if (onLogin != null) {
                    setup?.authUser?.let { signedIn ->
                        Hint("로그인됨: $signedIn (서버 발급 토큰 적용 중)", color = Bright)
                        if (onLogout != null) {
                            SideButton("로그아웃", onLogout, Modifier.fillMaxWidth())
                        }
                    }
                    OutlinedTextField(
                        username,
                        { username = it },
                        Modifier.fillMaxWidth(),
                        label = { Text("아이디") },
                        placeholder = { Text("admin") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    )
                    OutlinedTextField(
                        password,
                        { password = it },
                        Modifier.fillMaxWidth(),
                        label = { Text("비밀번호") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { submitLogin() }),
                    )
                    setup?.authError?.let { Hint(it, color = Bright) }
                    MainButton(
                        if (setup?.authBusy == true) "로그인 중..." else "로그인 및 연결",
                        { submitLogin() },
                        Modifier.fillMaxWidth(),
                        address.isNotBlank() && username.isNotBlank() && password.isNotEmpty() && setup?.authBusy != true,
                    )
                    SideButton("로그인 없이 서버 연결", { connect() }, Modifier.fillMaxWidth(), address.isNotBlank())
                } else {
                    MainButton("서버에 연결", { connect() }, Modifier.fillMaxWidth(), address.isNotBlank())
                }
                if (asked && monitor == null && setup?.authError == null) Hint("연결하는 중입니다. 화면이 바뀌지 않으면 주소와 와이파이를 확인해 주세요.")
                SideButton("서버 없이 예시로 보기", onExample, Modifier.fillMaxWidth())
                Hint("예시는 미리 만든 신호이며 실제 측정값이 아닙니다.")
            }
            if (monitor != null) Status(monitor)
        }
    }
}

@Composable
private fun Status(monitor: MonitorState) {
    val model = monitor.snapshot.model
    val none = NO_VALUE
    SectionTitle("지금 상태")
    listOf(
        "서버" to monitor.serverWord().first.removePrefix("서버 "),
        "마지막 수신" to (monitor.lastReceivedAt?.let { "${clockTime(it)} (${ago(monitor.now, it)})" } ?: none),
        "모델" to if (monitor.lastReceivedAt == null) none else model.status.word.removePrefix("모델 "),
        "모델 버전" to (model.version ?: none),
        "마지막 계산" to (model.lastInferenceAt?.let { clockTime(it) } ?: none),
        "시험 시작" to (monitor.snapshot.session.startedAt?.let { clockTime(it) } ?: none),
    ).forEach { (name, value) -> FactRow(name, value) }
    monitor.error?.let { Hint(it, Modifier.padding(EdgePadding), Bright) }
}
