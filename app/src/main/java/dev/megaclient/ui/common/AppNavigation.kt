package dev.megaclient.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One destination in the app's navigation bar or rail. */
class NavDestination(
    val label: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector,
    val selected: Boolean,
    val badge: Int = 0,
    val onClick: () -> Unit,
)

enum class NavLayout { BAR, RAIL, NONE }

/**
 * The app's navigation: a bar along the bottom on phones, a rail down the side on wide and
 * unfolded screens. Unlike Material's own bar and rail, the selection highlight covers the
 * icon and its label together.
 */
@Composable
fun AppNavigationScaffold(
    layout: NavLayout,
    destinations: List<NavDestination>,
    content: @Composable () -> Unit,
) {
    // The screens stay at one place in the tree whatever the layout: moving them would rebuild
    // every screen and lose its state (scroll position, selected tab, text being typed) each
    // time a photo opens or the keyboard hides the bar.
    Row(Modifier.fillMaxSize()) {
        if (layout == NavLayout.RAIL) NavRail(destinations)
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Box(
                Modifier
                    .weight(1f)
                    .then(
                        when (layout) {
                            // The rail already keeps clear of the system bars on its side.
                            NavLayout.RAIL -> Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start))
                            // The bar sits over the system navigation bar, so the screens above it don't pad for it.
                            NavLayout.BAR -> Modifier.consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                            NavLayout.NONE -> Modifier
                        },
                    ),
            ) {
                content()
            }
            if (layout == NavLayout.BAR) NavBar(destinations)
        }
    }
}

@Composable
private fun NavRail(destinations: List<NavDestination>) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxHeight()) {
        Column(
            Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))
                .width(80.dp)
                .padding(top = 28.dp, bottom = 16.dp)
                .selectableGroup(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Square items: the highlight is as wide as it is tall.
            destinations.forEach { NavItem(it, Modifier.size(68.dp)) }
        }
    }
}

@Composable
private fun NavBar(destinations: List<NavDestination>) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .windowInsetsPadding(WindowInsets.navigationBars)
                .fillMaxWidth()
                .height(80.dp)
                .selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            destinations.forEach { destination ->
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    NavItem(destination, Modifier.widthIn(min = 72.dp))
                }
            }
        }
    }
}

/** An icon over its label, both inside the selection highlight. */
@Composable
private fun NavItem(destination: NavDestination, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val content = if (destination.selected) colors.onSecondaryContainer else colors.onSurfaceVariant
    Surface(
        selected = destination.selected,
        onClick = destination.onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (destination.selected) colors.secondaryContainer else Color.Transparent,
        contentColor = content,
        modifier = modifier,
    ) {
        Column(
            Modifier.padding(horizontal = 2.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val icon = if (destination.selected) destination.selectedIcon else destination.icon
            if (destination.badge > 0) {
                BadgedBox(badge = { Badge { Text("${destination.badge}") } }) { Icon(icon, null, Modifier.size(24.dp)) }
            } else {
                Icon(icon, null, Modifier.size(24.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text(
                destination.label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
