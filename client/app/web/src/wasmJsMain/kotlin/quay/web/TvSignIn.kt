package quay.web

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.painterResource
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.quay_mark
import quay.ui.resources.sign_in_title

/**
 * The sign-in screen of the Quay TV app for Samsung TVs, until the TV signs in by pairing (design.md#sign-in): the
 * TV app's web view shows nothing but Quay, which the remote drives, so it doesn't open the identity provider's
 * pages, which need a pointer. The pairing sign-in replaces this screen: the TV shows a code, approved on a phone or,
 * through [openInTvBrowser], in the TV's own browser.
 */
@Composable
internal fun TvSignInUnavailable() {
    Surface(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(32.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Image(
                    painterResource(Res.drawable.quay_mark),
                    contentDescription = null,
                    modifier = Modifier.size(56.dp),
                )
                Text(
                    quayString(Res.string.sign_in_title),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Signing in on the TV isn't available yet. An update of Quay will show a code here to " +
                        "confirm on your phone or in the TV's browser. Press Back to close Quay.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
