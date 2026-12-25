package io.github.segno_app.android.ui.about

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.BuildConfig
import io.github.segno_app.android.R
import io.github.segno_app.android.ui.settings.SettingsCard
import io.github.segno_app.android.ui.settings.SettingsRow
import io.github.segno_app.android.ui.settings.SettingsRowDivider
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import io.github.segno_app.android.ui.theme.tabular

/** "Version 0.11.0 (812)": the About hero and the Settings row's subtitle. */
internal val versionLine get() = "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_COUNT})"

/** PF-11c: About page (version, build details in every build, Licences), opened from Settings. */
@Composable
fun AboutScreen(back: () -> Unit) {
    var notices by remember { mutableStateOf(false) }
    if (notices) {
        LicenceScreen { notices = false }
        return
    }
    io.github.segno_app.android.ui.shell.PageBackHandler(onBack = back)
    io.github.segno_app.android.ui.common.ColumnPage("About Segno", back, "about") {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // The launcher icon: its two 108-unit adaptive layers, cropped to the visible 72 units.
            Box(Modifier.size(64.dp).clip(RoundedCornerShape(20.dp)), Alignment.Center) {
                Image(painterResource(R.drawable.ic_launcher_background), null, Modifier.requiredSize(96.dp))
                Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(96.dp))
            }
            Text("Segno", style = SegnoType.appbar)
            Text(versionLine, style = SegnoType.body.tabular(), color = Ink.secondary)
        }
        SettingsCard {
            listOfNotNull(
                "Git commit" to BuildConfig.GIT_COMMIT,
                ("Git tag" to BuildConfig.GIT_TAG).takeIf { it.second != "unknown" },
                "Source" to BuildConfig.GIT_DESCRIBE,
                "Configuration" to if (BuildConfig.DEBUG) "Debug" else "Release",
            ).forEachIndexed { index, (label, value) ->
                if (index > 0) SettingsRowDivider()
                Column(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.Center) {
                    Text(label, style = SegnoType.detail, color = Ink.secondary)
                    // Design language §5.1: Google Sans Flex with tabular figures, not monospace.
                    Text(value, style = SegnoType.row.tabular())
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        SettingsCard {
            SettingsRow("Licences", Modifier.testTag("aboutLicences"), icon = Icons.Outlined.Description, subtitle = "Open-source notices",
                onClick = { notices = true }, chevron = true)
        }
        Spacer(Modifier.height(io.github.segno_app.android.ui.shell.LocalDockPadding.current + 16.dp))
    }
}
