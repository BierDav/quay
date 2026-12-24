package quay.ui.shared.pairing

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.painterResource
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.quay_mark
import quay.ui.resources.sign_in_back
import quay.ui.resources.sign_in_title
import quay.ui.resources.tv_pair_declined
import quay.ui.resources.tv_pair_here
import quay.ui.resources.tv_pair_on_tv
import quay.ui.resources.tv_pair_qr
import quay.ui.resources.tv_pair_signing_in
import quay.ui.resources.tv_pair_starting
import quay.ui.resources.tv_pair_step_app
import quay.ui.resources.tv_pair_step_code
import quay.ui.resources.tv_pair_step_open
import quay.ui.resources.tv_pair_unreachable

/**
 * Signing in on a TV from another device: the code to approve, large enough to read from the sofa, and a QR code of
 * the address that approves it. Where the host offers them: [onOpenPairPage] opens that address on the TV itself,
 * in a browser apart from the app, and [onSignInHere] signs in on the identity provider's page inside the app, which
 * only TVs that can use a web page there offer (not a Samsung TV). The remote lands on the first one shown.
 * [onBack], when other profiles are signed in on the TV, goes back to pick one of them instead.
 */
@Composable
fun SharedTvSignInScreen(
    state: TvPairingState,
    error: String?,
    modifier: Modifier = Modifier,
    onSignInHere: (() -> Unit)? = null,
    onOpenPairPage: ((String) -> Unit)? = null,
    onBack: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier.fillMaxSize(), color = colors.surface) {
        // As large on the screen whatever its width in dp, since a phone scans it from the sofa.
        val qrSize = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } * QR_SHARE
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 64.dp, vertical = 40.dp),
            horizontalArrangement = Arrangement.spacedBy(56.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f, fill = false).widthIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Image(
                        painterResource(Res.drawable.quay_mark),
                        contentDescription = null,
                        modifier = Modifier.size(40.dp),
                    )
                    Text(
                        quayString(Res.string.sign_in_title),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Step(1, quayString(Res.string.tv_pair_step_open, state.verificationUrl?.let(::shortAddress) ?: "…"))
                    Step(2, quayString(Res.string.tv_pair_step_code))
                }
                PairingCodePlate(state.code)
                Text(
                    text = error ?: when {
                        state.signingIn -> quayString(Res.string.tv_pair_signing_in)
                        state.unreachable -> quayString(Res.string.tv_pair_unreachable)
                        state.declined -> quayString(Res.string.tv_pair_declined)
                        else -> quayString(Res.string.tv_pair_step_app)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (error != null || state.unreachable) colors.error else colors.onSurfaceVariant,
                )
                TvSignInActions(state, onSignInHere, onOpenPairPage, onBack)
            }
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = colors.surfaceContainerHigh,
                modifier = Modifier.width(qrSize + 32.dp),
            ) {
                Box(Modifier.padding(16.dp), contentAlignment = Alignment.Center) {
                    val url = state.verificationUrl
                    if (url != null && !state.signingIn) {
                        QrCodeImage(url, quayString(Res.string.tv_pair_qr), Modifier.size(qrSize))
                    } else {
                        Box(Modifier.size(qrSize), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                }
            }
        }
    }
}

/** How much of the screen's width the QR code takes: 200 of Android TV's 960 dp. */
private const val QR_SHARE = 200f / 960f

/** What the TV may do besides waiting for the code's approval: see [SharedTvSignInScreen]. */
@Composable
private fun TvSignInActions(
    state: TvPairingState,
    onSignInHere: (() -> Unit)?,
    onOpenPairPage: ((String) -> Unit)?,
    onBack: (() -> Unit)?,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val url = state.verificationUrl
        if (onOpenPairPage != null) {
            OutlinedButton(onClick = {
                url?.let(onOpenPairPage)
            }, enabled = url != null && !state.signingIn) {
                Text(quayString(Res.string.tv_pair_on_tv))
            }
        }
        if (onSignInHere != null) {
            TextButton(onClick = onSignInHere, enabled = !state.signingIn) {
                Text(quayString(Res.string.tv_pair_here))
            }
        }
        if (onBack != null) {
            TextButton(onClick = onBack, enabled = !state.signingIn) {
                Text(quayString(Res.string.sign_in_back))
            }
        }
    }
}

@Composable
private fun Step(number: Int, text: String) {
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Surface(shape = CircleShape, color = colors.primaryContainer, modifier = Modifier.size(24.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    number.toString(),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onPrimaryContainer,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 1.dp))
    }
}

/** The code in large, evenly spaced letters on a tonal plate; a placeholder while the TV fetches one. */
@Composable
private fun PairingCodePlate(code: String?) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(24.dp), color = colors.primaryContainer) {
        AnimatedContent(
            targetState = code,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            modifier = Modifier.padding(horizontal = 28.dp, vertical = 16.dp),
        ) { shown ->
            if (shown == null) {
                Text(
                    quayString(Res.string.tv_pair_starting),
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.onPrimaryContainer,
                    modifier = Modifier.padding(vertical = 10.dp),
                )
            } else {
                Text(
                    shown,
                    // Tabular figures keep the code from shifting as it changes; the app's own font, since the
                    // browser app has no monospace one.
                    style = MaterialTheme.typography.displayMedium.copy(
                        fontFeatureSettings = "tnum",
                        letterSpacing = 4.sp,
                    ),
                    fontWeight = FontWeight.Bold,
                    color = colors.onPrimaryContainer,
                )
            }
        }
    }
}

/** The address to type by hand: without the scheme and the code, which the page asks for itself. */
fun shortAddress(verificationUrl: String): String = verificationUrl
    .substringAfter("://")
    .substringBefore('?')
