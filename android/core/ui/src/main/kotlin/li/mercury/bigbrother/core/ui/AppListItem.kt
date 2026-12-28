/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.icon.CageIcons
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary

/**
 * Whether lists are shown next to the detail of their selected item. Lists
 * mark the selected item only then; on their own, a tap opens it.
 */
val LocalShowsDetailBesideList = compositionLocalOf { false }

/**
 * A row naming an app: its icon, its name and, below, a line of
 * [supporting] text, with [trailing] text such as a time at the end.
 * [supporting] lists forms of that line, longest first; the row shows the
 * first that fits, so a count such as "and 3 more" is not cut off, or lets
 * the shortest wrap.
 * [isolated] marks the icon with the jail's cage, and [badge] with a kind of data. Part of a segmented list:
 * [index] and [count] place it in its group.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppListItem(
    app: AppSummary,
    info: AppInfo?,
    supporting: List<String>,
    trailing: String?,
    index: Int,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    isolated: Boolean = false,
    badge: ImageVector? = null,
    supportingIsTechnical: Boolean = false,
) {
    val name = appDisplayName(app, info)
    val otherUser = app.otherUser
    val displayName = appNameWithUser(name, otherUser, app.packageName)
    ListItem(
        selected = selected && LocalShowsDetailBesideList.current,
        onClick = onClick,
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { BadgedAppIcon(app, info, name, badge = badge ?: CageIcons.Badge.takeIf { isolated }, badgeIsKind = badge != null) },
        supportingContent = supporting.takeIf { it.isNotEmpty() }?.let {
            { FirstFittingLine(it, LocalTextStyle.current.ltrContent(supportingIsTechnical)) }
        },
        trailingContent = trailing?.let {
            { Text(it, textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium) }
        },
    ) {
        Text(
            displayName,
            modifier = Modifier.rawTextSemantics(displayName),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = LocalTextStyle.current.appLabelStyle(name, app.packageName, otherUser),
        )
    }
}

/** The first of [forms], longest first, that fits on one line, or the last one, wrapped. */
@Composable
fun FirstFittingLine(forms: List<String>, style: TextStyle = LocalTextStyle.current) {
    if (forms.size == 1) {
        ShortText(forms.single(), style)
        return
    }
    val measurer = rememberTextMeasurer()
    BoxWithConstraints {
        val width = constraints.maxWidth
        val text = remember(forms, style, width, measurer) {
            forms.firstOrNull { measurer.measure(it, style, maxLines = 1, softWrap = false).size.width <= width } ?: forms.last()
        }
        // Screen readers have no width to fit: they get the fullest form.
        ShortText(text, style, spoken = forms.first())
    }
}

@Composable
private fun ShortText(text: String, style: TextStyle, spoken: String = text) {
    Text(text, modifier = Modifier.rawTextSemantics(text, spoken), maxLines = 3, overflow = TextOverflow.Ellipsis, style = style)
}

/** The Android user an app runs as when that is not the main one; an isolated process's name already gives its uid. */
val AppSummary.otherUser: Int?
    get() = userId.takeUnless { it == 0 || isUnattributedIsolated }

/**
 * The name to list an app under. The same app can run as several Android
 * users (clones, work profile); without the user their rows would look the
 * same. An isolated process's name already gives its uid.
 */
@Composable
fun appNameWithUser(name: String, otherUser: Int?, packageName: String): String = if (otherUser == null) name else stringResource(R.string.app_name_with_user, appLabelArgument(name, packageName), otherUser)

/**
 * An app's icon, with an optional [badge], else a work badge for another
 * Android user. A badge for a kind of data ([badgeIsKind]) is toned down
 * from those that say what the app is.
 */
@Composable
fun BadgedAppIcon(
    app: AppSummary,
    info: AppInfo?,
    name: String,
    modifier: Modifier = Modifier,
    badge: ImageVector? = null,
    badgeIsKind: Boolean = true,
) {
    Box(modifier) {
        AppIcon(info, name, size = 40.dp)
        val corner = badge ?: Icons.Filled.Work.takeIf { app.otherUser != null }
        if (corner != null) {
            val ofApp = badge == null || !badgeIsKind
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 4.dp, y = 4.dp)
                    .size(20.dp)
                    .clip(CircleShape)
                    // A thin ring in the list's color sets the badge off the icon.
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(
                            if (ofApp) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondaryContainer,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = corner,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = if (ofApp) {
                            MaterialTheme.colorScheme.onTertiary
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    )
                }
            }
        }
    }
}
