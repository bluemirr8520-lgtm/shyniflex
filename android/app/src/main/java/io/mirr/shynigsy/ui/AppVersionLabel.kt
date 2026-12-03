package io.mirr.shynigsy.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import io.mirr.shynigsy.BuildConfig

@Composable
internal fun AppVersionLabel(modifier: Modifier = Modifier) {
    Text("설치 버전 ${BuildConfig.VERSION_NAME}",
        modifier = modifier.testTag("installed-app-version"),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
