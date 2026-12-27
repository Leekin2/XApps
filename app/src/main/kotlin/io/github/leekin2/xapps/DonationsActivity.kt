// HyperOS-style components from compose-miuix-ui/miuix (Apache-2.0).
package io.github.leekin2.xapps

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.utils.overScrollVertical

/** The ways to donate, on their own page like the parts' settings; back returns to the home screen as it was. */
class DonationsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { HubTheme { Screen() } }
    }

    @Composable
    private fun Screen() {
        val bar = MiuixScrollBehavior()
        val isWide = LocalConfiguration.current.screenWidthDp >= 600
        val contentModifier = if (isWide) Modifier.widthIn(max = 720.dp).fillMaxWidth() else Modifier.fillMaxWidth()
        Scaffold(
            topBar = {
                TopAppBar(
                    title = stringResource(R.string.donations_title),
                    scrollBehavior = bar,
                    navigationIcon = {
                        IconButton(onClick = { finish() }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.navigate_back))
                        }
                    },
                )
            }
        ) { padding ->
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .overScrollVertical()
                    .nestedScroll(bar.nestedScrollConnection),
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 32.dp),
                overscrollEffect = null
            ) {
                item(key = "donations") {
                    DonationPanel(
                        contentModifier,
                        onOpenUrl = { openUrl(it) },
                        onCopyAddress = ::copyDonateAddress,
                    )
                }
            }
        }
    }

    private fun copyDonateAddress() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            Log.w(MainActivity.TAG, "Clipboard service unavailable")
            return
        }
        runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("USDT (ERC20)", CommunityLinks.DONATE_USDT_ERC20))
        }.onSuccess {
            Toast.makeText(this, getString(R.string.link_coffee_copied), Toast.LENGTH_SHORT).show()
        }.onFailure {
            Log.w(MainActivity.TAG, "Could not copy donate address", it)
        }
    }
}
