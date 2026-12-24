package app.typelauncher

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Whether Settings shows [TellyportCard]: Tellyport is installed, "Open apps
 * with Tellyport" is off, and the user hasn't chosen "Not now". Tellyport's
 * list of apps can't decide it: reading it needs the permission the card asks for.
 */
internal fun isTellyportCardVisible(state: LauncherUiState): Boolean =
    state.isTellyportInstalled && !state.isTellyportEnabled && !state.isTellyportCardDismissed

/**
 * Offers "Open apps with Tellyport" at the top of Settings to someone who has
 * Tellyport installed, since the switch itself sits in Privacy where nobody
 * goes looking. [onTurnOn] does what the switch does (asking for Tellyport's
 * permission first); [onDismiss] hides the card for good.
 */
@Composable
internal fun TellyportCard(
    onTurnOn: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag(TELLYPORT_CARD_TAG),
    ) {
        Text(
            text = stringResource(R.string.tellyport_card_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.tellyport_card_body),
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(12.dp))
        // Dismissive action left, confirming action right, as [CrashBannerCard].
        Row(
            modifier = Modifier.align(Alignment.End),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag(TELLYPORT_CARD_DISMISS_TAG),
            ) {
                Text(stringResource(R.string.tellyport_card_dismiss))
            }
            Button(
                onClick = onTurnOn,
                modifier = Modifier.testTag(TELLYPORT_CARD_TURN_ON_TAG),
            ) {
                Text(stringResource(R.string.tellyport_card_turn_on))
            }
        }
    }
}
