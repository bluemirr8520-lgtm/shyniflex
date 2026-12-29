package io.mirr.shynigsy.plex

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.mirr.shynigsy.data.WatchedCollectionSettings
import io.mirr.shynigsy.data.normalizeCollectionName
import io.mirr.shynigsy.isTelevision

@Composable
internal fun CollectionSettingsDialog(
    settings: WatchedCollectionSettings,
    isSaving: Boolean,
    onSave: (WatchedCollectionSettings) -> Unit,
    onDismiss: () -> Unit,
    error: String? = null,
) {
    var normal by rememberSaveable(settings.defaultName) { mutableStateOf(settings.defaultName) }
    var special by rememberSaveable(settings.specialName) { mutableStateOf(settings.specialName) }
    val television = LocalContext.current.isTelevision()
    val normalFocus = remember { FocusRequester() }
    val specialFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    val resetFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    val valid = WatchedCollectionSettings(normal, special).normalizedOrNull()
    val maxHeight = (LocalConfiguration.current.screenHeightDp * .9f).dp
    LaunchedEffect(Unit) { if (television) (if (valid != null) saveFocus else normalFocus).requestFocus() }

    Dialog(onDismissRequest = { if (!isSaving) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 480.dp).fillMaxWidth()
                .heightIn(max = maxHeight).testTag("watched-collection-dialog")
                .onPreviewKeyEvent { event ->
                    if (event.key != Key.Escape) false else {
                        if (event.type == KeyEventType.KeyDown && !isSaving) onDismiss()
                        true
                    }
                },
            shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).imePadding().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("시청 완료 컬렉션", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("영화가 끝나거나 시청 완료 후 나갈 때 적용합니다. ‘보았음’을 직접 선택해도 적용됩니다. 시리즈는 모든 회차를 본 뒤 시리즈에만 적용합니다.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = normal, onValueChange = { normal = it },
                    label = { Text("일반 컬렉션명 (기본 KILL)") }, singleLine = true,
                    enabled = !isSaving, isError = normalizeCollectionName(normal) == null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { specialFocus.requestFocus() }),
                    modifier = Modifier.fillMaxWidth().testTag("watched-collection-default")
                        .focusRequester(normalFocus).collectionFieldNavigation(television, closeFocus, specialFocus))
                OutlinedTextField(value = special, onValueChange = { special = it },
                    label = { Text("예외 경로 컬렉션명 (기본 123)") }, singleLine = true,
                    enabled = !isSaving, isError = normalizeCollectionName(special) == null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { (if (valid != null) saveFocus else resetFocus).requestFocus() }),
                    modifier = Modifier.fillMaxWidth().testTag("watched-collection-special")
                        .focusRequester(specialFocus).collectionFieldNavigation(television, normalFocus,
                            if (valid != null) saveFocus else resetFocus))
                if (valid == null) Text("컬렉션명은 줄바꿈 없이 1~100자로 입력해 주세요.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("watched-collection-name-error"))
                Text("예외 경로: GDRIVE/VIDEO/AV/자막B 아래의 NO_META 폴더(모든 깊이)와 바로 아래 기타 폴더 및 그 하위 폴더입니다.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("다음 시청 완료부터 기존 컬렉션을 지정한 이름 하나로 교체합니다. 저장은 이 기기의 이름 설정만 바꾸며 기존 작품에는 바로 적용하지 않습니다.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("watched-collection-save-error"))
                CollectionSettingsButton(if (isSaving) "저장 중…" else "저장", !isSaving && valid != null,
                    "watched-collection-save", saveFocus, specialFocus, resetFocus) { valid?.let(onSave) }
                CollectionSettingsButton("기본 이름으로 되돌리기", !isSaving,
                    "watched-collection-reset", resetFocus, if (valid != null) saveFocus else specialFocus, closeFocus) {
                    val defaults = WatchedCollectionSettings()
                    normal = defaults.defaultName; special = defaults.specialName
                }
                CollectionSettingsButton("취소 / 뒤로", !isSaving,
                    "watched-collection-cancel", closeFocus, resetFocus, normalFocus, onDismiss)
            }
        }
    }
}

/** Single-line editors otherwise keep the TV remote's vertical keys inside the text cursor. */
private fun Modifier.collectionFieldNavigation(television: Boolean, up: FocusRequester, down: FocusRequester): Modifier =
    if (!television) this else onPreviewKeyEvent { event ->
        val target = when (event.key) { Key.DirectionUp -> up; Key.DirectionDown -> down; else -> null }
        if (target == null) false else {
            if (event.type == KeyEventType.KeyDown) target.requestFocus()
            true
        }
    }

@Composable
private fun CollectionSettingsButton(label: String, enabled: Boolean, tag: String,
    focus: FocusRequester, up: FocusRequester, down: FocusRequester, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    OutlinedButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag(tag).focusRequester(focus)
            .focusProperties { this.up = up; this.down = down }
            .onFocusChanged { focused = it.isFocused || it.hasFocus },
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(if (focused) 2.dp else 1.dp, if (focused) colors.primary else colors.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (focused) colors.primaryContainer else colors.surfaceContainerHigh,
            contentColor = if (focused) colors.onPrimaryContainer else colors.onSurface),
    ) { Text(label) }
}
