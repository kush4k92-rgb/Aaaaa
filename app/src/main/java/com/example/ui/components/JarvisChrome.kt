package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesomeMosaic
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.rounded.AddComment
import androidx.compose.material.icons.rounded.AutoAwesomeMosaic
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.navigation.JarvisRoutes
import com.example.ui.theme.JarvisTheme

data class BottomNavTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

val jarvisBottomTabs = listOf(
    BottomNavTab(JarvisRoutes.HOME, "Home", Icons.Rounded.Home, Icons.Outlined.Home),
    BottomNavTab(JarvisRoutes.CHAT, "Chat", Icons.Rounded.ChatBubble, Icons.Outlined.ChatBubbleOutline),
    BottomNavTab(JarvisRoutes.VISION, "Vision", Icons.Rounded.Visibility, Icons.Outlined.Visibility),
    BottomNavTab(JarvisRoutes.STUDIOS, "Studios", Icons.Rounded.AutoAwesomeMosaic, Icons.Outlined.AutoAwesomeMosaic),
    BottomNavTab(JarvisRoutes.TOOLS, "Tools", Icons.Rounded.GridView, Icons.Outlined.GridView),
    BottomNavTab(JarvisRoutes.PROFILE, "Profile", Icons.Rounded.Person, Icons.Outlined.PersonOutline)
)

@Composable
fun JarvisBottomBar(
    currentRoute: String,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = colors.surface.copy(alpha = 0.96f),
        border = BorderStroke(1.dp, colors.border)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            jarvisBottomTabs.forEach { tab ->
                val selected = currentRoute == tab.route
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .testTag("nav_tab_${tab.label.lowercase()}")
                        .clickable { onNavigate(tab.route) }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) colors.accent.copy(alpha = 0.14f) else androidx.compose.ui.graphics.Color.Transparent)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                            contentDescription = tab.label,
                            tint = if (selected) colors.accent else colors.textSecondary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) colors.accent else colors.textSecondary,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private data class DrawerMenuItem(
    val label: String,
    val icon: ImageVector,
    val route: String,
    val isNewChat: Boolean = false
)

@Composable
fun JarvisDrawerContent(
    currentRoute: String,
    onNavigate: (String) -> Unit,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    val items = listOf(
        DrawerMenuItem("Home", Icons.Outlined.Home, JarvisRoutes.HOME),
        DrawerMenuItem("New Chat", Icons.Rounded.AddComment, JarvisRoutes.CHAT, isNewChat = true),
        DrawerMenuItem("Recent Chats", Icons.Outlined.History, JarvisRoutes.RECENT_CHATS),
        DrawerMenuItem("Live Vision", Icons.Outlined.Visibility, JarvisRoutes.VISION),
        DrawerMenuItem("AI Studios", Icons.Outlined.AutoAwesomeMosaic, JarvisRoutes.STUDIOS),
        DrawerMenuItem("Projects", Icons.Outlined.FolderOpen, JarvisRoutes.PROJECTS),
        DrawerMenuItem("Tasks", Icons.Outlined.Checklist, JarvisRoutes.TASKS),
        DrawerMenuItem("Permission Center", Icons.Outlined.Security, JarvisRoutes.PERMISSIONS),
        DrawerMenuItem("Settings", Icons.Outlined.Settings, JarvisRoutes.SETTINGS_HUB),
        DrawerMenuItem("Help & About", Icons.Outlined.HelpOutline, JarvisRoutes.HELP_ABOUT)
    )

    Column(
        modifier = modifier
            .width(288.dp)
            .fillMaxHeight()
            .background(colors.background)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
            Text(
                text = "JARVIS",
                style = MaterialTheme.typography.titleLarge,
                color = colors.textPrimary,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .border(1.dp, colors.accent.copy(alpha = 0.7f), RoundedCornerShape(50))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "2.0",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.accent
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        HorizontalDivider(color = colors.border)
        Spacer(modifier = Modifier.height(12.dp))

        items.forEach { item ->
            val selected = !item.isNewChat && currentRoute == item.route
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) colors.accent.copy(alpha = 0.14f) else androidx.compose.ui.graphics.Color.Transparent)
                    .testTag("drawer_item_${item.label.lowercase().replace(" ", "_")}")
                    .clickable {
                        if (item.isNewChat) onNewChat() else onNavigate(item.route)
                    }
                    .padding(horizontal = 12.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = item.icon,
                    contentDescription = item.label,
                    tint = if (selected) colors.accent else colors.textSecondary,
                    modifier = Modifier.size(21.dp)
                )
                Spacer(modifier = Modifier.width(14.dp))
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (selected) colors.accent else colors.textPrimary,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                )
            }
            if (item.label == "Tasks") {
                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider(color = colors.border.copy(alpha = 0.6f))
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}
