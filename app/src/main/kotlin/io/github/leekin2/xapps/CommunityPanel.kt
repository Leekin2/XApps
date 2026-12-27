package io.github.leekin2.xapps

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.LocalCafe
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Next
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal object CommunityLinks {
    const val TELEGRAM_URL = "https://t.me/Xgooogle"
    const val GITHUB_URL = "https://github.com/Leekin2/XApps"
    const val COFFEE_URL = "https://buymeacoffee.com/leekin"
    const val SPONSORS_URL = "https://github.com/sponsors/Leekin2"
    // Shown verbatim and copied as-is; a single wrong character sends funds to someone else.
    const val DONATE_USDT_ERC20 = "0x02D10d347a44E36923c9D3946F61b213Eb5573E5"
}

internal fun displayUrl(url: String): String = url.removePrefix("https://")

internal fun displayAddress(address: String): String = address.chunked(21).joinToString("\n")

internal fun Activity.openUrl(url: String) {
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        .onFailure {
            Log.w(MainActivity.TAG, "Could not open url: $url", it)
            Toast.makeText(this, getString(R.string.link_open_failed, url), Toast.LENGTH_LONG).show()
        }
}

/** The ways to support the app; the page around it already carries the title. */
@Composable
internal fun DonationPanel(
    modifier: Modifier = Modifier,
    onOpenUrl: (String) -> Unit,
    onCopyAddress: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val textStyles = MiuixTheme.textStyles
    val dark = colors.surface.luminance() < 0.5f
    val warningColor = if (dark) Color(0xFFFFB85C) else Color(0xFF8C4400)

    Card(modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        LinkRow(
            icon = Icons.Rounded.CreditCard,
            tileColor = Color(0xFFB26A00),
            title = stringResource(R.string.link_coffee_card),
            summary = stringResource(R.string.link_coffee_card_summary),
            onClick = { onOpenUrl(CommunityLinks.COFFEE_URL) },
        ) {
            UrlText(CommunityLinks.COFFEE_URL)
        }
        HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
        LinkRow(
            icon = Icons.Rounded.Favorite,
            tileColor = Color(0xFFBF3989),
            title = stringResource(R.string.link_sponsors),
            summary = stringResource(R.string.link_sponsors_summary),
            onClick = { onOpenUrl(CommunityLinks.SPONSORS_URL) },
        ) {
            UrlText(CommunityLinks.SPONSORS_URL)
        }
        HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
        LinkRow(
            icon = Icons.Rounded.LocalCafe,
            tileColor = Color(0xFF8A5A3B),
            title = stringResource(R.string.link_coffee),
            summary = stringResource(R.string.link_coffee_summary),
            onClick = onCopyAddress,
            isCopyAction = true,
        ) {
            Text(
                text = displayAddress(CommunityLinks.DONATE_USDT_ERC20),
                fontFamily = FontFamily.Monospace,
                fontSize = textStyles.footnote1.fontSize,
                color = colors.onSurface,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                text = stringResource(R.string.link_coffee_warning),
                fontSize = textStyles.footnote1.fontSize,
                color = warningColor,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
internal fun CommunityPanel(
    modifier: Modifier = Modifier,
    onOpenUrl: (String) -> Unit,
) {
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val githubTileColor = if (dark) Color(0xFF5E6A78) else Color(0xFF2B3137)

    Column(modifier) {
        SmallTitle(stringResource(R.string.group_links), Modifier.padding(top = 6.dp))
        Card(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            LinkRow(
                icon = Icons.Rounded.Forum,
                tileColor = Color(0xFF229ED9),
                title = stringResource(R.string.link_telegram),
                summary = stringResource(R.string.link_telegram_summary),
                onClick = { onOpenUrl(CommunityLinks.TELEGRAM_URL) },
            ) {
                UrlText(CommunityLinks.TELEGRAM_URL)
            }
            HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
            LinkRow(
                icon = Icons.Rounded.Code,
                tileColor = githubTileColor,
                title = stringResource(R.string.link_github),
                summary = stringResource(R.string.link_github_summary),
                onClick = { onOpenUrl(CommunityLinks.GITHUB_URL) },
            ) {
                UrlText(CommunityLinks.GITHUB_URL)
            }
        }
    }
}

@Composable
private fun UrlText(url: String) {
    val color = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Text(
        text = displayUrl(url),
        fontSize = MiuixTheme.textStyles.footnote1.fontSize,
        color = color.copy(alpha = color.alpha * 0.85f),
    )
}

@Composable
private fun LinkRow(
    icon: ImageVector,
    tileColor: Color,
    title: String,
    summary: String,
    onClick: () -> Unit,
    isCopyAction: Boolean = false,
    extra: @Composable ColumnScope.() -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val textStyles = MiuixTheme.textStyles
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    BasicComponent(
        startAction = { Tile(icon, tileColor) },
        endActions = {
            if (isCopyAction) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier
                        .size(18.dp)
                        .align(Alignment.CenterVertically),
                    tint = colors.onSurfaceVariantActions,
                )
            } else {
                val arrowModifier = Modifier
                    .size(width = 10.dp, height = 16.dp)
                    .align(Alignment.CenterVertically)
                    .wrapContentSize(unbounded = true)
                    .size(width = 12.dp, height = 32.dp)
                    .let { if (isRtl) it.graphicsLayer { scaleX = -1f } else it }
                Image(
                    modifier = arrowModifier,
                    painter = rememberSymbolPainter(MiuixIcons.Symbol.Next, weight = SymbolWeights.Light),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(colors.onSurfaceVariantActions),
                )
            }
        },
        onClick = onClick,
        role = Role.Button,
    ) {
        Text(
            text = title,
            fontSize = textStyles.headline1.fontSize,
            fontWeight = FontWeight.Medium,
            color = colors.onSurface,
        )
        Text(
            text = summary,
            fontSize = textStyles.body2.fontSize,
            color = colors.onSurfaceVariantSummary,
        )
        extra()
    }
}
