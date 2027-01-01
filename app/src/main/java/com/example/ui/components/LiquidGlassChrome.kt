package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.local.GoogleAuthState
import com.example.ui.theme.LocalThemePalette
import java.util.Locale

data class FloatingNavTabItem(
    val id: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val isSelected: Boolean,
    val testTag: String,
    val onClick: () -> Unit
)

/**
 * Floating Apple-style Liquid Glass bottom tab bar pill.
 * Samples the live sibling [backdropLayer] so scrolling lists and artwork
 * visibly refract and soften behind the floating pill.
 */
@Composable
fun LiquidGlassFloatingNavBar(
    items: List<FloatingNavTabItem>,
    backdropLayer: GraphicsLayer?,
    backdropCoordsProvider: (() -> LayoutCoordinates?)?,
    reduceAnimation: Boolean = false,
    modifier: Modifier = Modifier
) {
    if (items.isEmpty()) return
    val palette = LocalThemePalette.current
    val isLight = palette.isLight
    val liquidGlassEnabled = LocalLiquidGlassEnabled.current
    val activeAccent = MaterialTheme.colorScheme.primary

    val textShadow = remember(isLight) {
        Shadow(
            color = if (isLight) Color.White.copy(alpha = 0.55f) else Color.Black.copy(alpha = 0.45f),
            offset = Offset(0f, 1f),
            blurRadius = if (isLight) 4f else 6f
        )
    }

    LiquidGlassCard(
        cornerRadius = 999.dp,
        backdropLayer = backdropLayer,
        backdropCoordsProvider = backdropCoordsProvider,
        blurRadiusDp = 3.0.dp,
        fallbackBlurRadiusDp = 4.5.dp,
        waveAmpDp = 1.75.dp,
        bleedDp = 24.dp,
        shadowElevation = 20.dp,
        fallbackAlphaScale = 0.72f,
        reduceAnimation = reduceAnimation,
        modifier = modifier
            .fillMaxWidth()
            .testTag("floating_liquid_glass_nav_bar")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEach { item ->
                val pillColorTarget = when {
                    !item.isSelected -> Color.Transparent
                    liquidGlassEnabled && isLight -> Color.White.copy(alpha = 0.68f)
                    liquidGlassEnabled -> Color.White.copy(alpha = 0.16f)
                    else -> MaterialTheme.colorScheme.secondaryContainer
                }
                val pillBorderTarget = when {
                    !item.isSelected -> Color.Transparent
                    liquidGlassEnabled && isLight -> Color.White.copy(alpha = 0.85f)
                    liquidGlassEnabled -> Color.White.copy(alpha = 0.24f)
                    else -> Color.Transparent
                }
                val contentColorTarget = when {
                    item.isSelected && isLight -> Color(0xFF0E131D)
                    item.isSelected -> Color.White
                    isLight -> Color(0xFF2B3445).copy(alpha = 0.84f)
                    else -> Color.White.copy(alpha = 0.74f)
                }

                val pillColor by animateColorAsState(
                    targetValue = pillColorTarget,
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = if (reduceAnimation) 10000f else 520f),
                    label = "nav_pill_bg_${item.id}"
                )
                val pillBorderColor by animateColorAsState(
                    targetValue = pillBorderTarget,
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = if (reduceAnimation) 10000f else 520f),
                    label = "nav_pill_border_${item.id}"
                )
                val fgColor by animateColorAsState(
                    targetValue = contentColorTarget,
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = if (reduceAnimation) 10000f else 520f),
                    label = "nav_pill_fg_${item.id}"
                )
                val iconTint = if (item.isSelected && liquidGlassEnabled && isLight) {
                    activeAccent
                } else {
                    fgColor
                }
                val interactionSource = remember { MutableInteractionSource() }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(pillColor, RoundedCornerShape(999.dp))
                        .border(0.75.dp, pillBorderColor, RoundedCornerShape(999.dp))
                        .semantics {
                            selected = item.isSelected
                            contentDescription = item.label
                        }
                        .clickable(
                            interactionSource = interactionSource,
                            indication = ripple(bounded = true),
                            role = Role.Tab,
                            onClick = item.onClick
                        )
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .testTag(item.testTag)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = if (item.isSelected) item.selectedIcon else item.unselectedIcon,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 13.sp,
                                fontWeight = if (item.isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                shadow = if (liquidGlassEnabled) textShadow else null
                            ),
                            color = fgColor,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * Floating top-right Liquid Glass circular action orbs for Voice Mic (left)
 * and Account Profile / Settings (right), displayed on Home, Offline, and Search.
 */
@Composable
fun LiquidGlassTopActions(
    showVoiceButton: Boolean,
    voiceActive: Boolean,
    authState: GoogleAuthState,
    onVoiceClick: () -> Unit,
    onSettingsClick: () -> Unit,
    backdropLayer: GraphicsLayer?,
    backdropCoordsProvider: (() -> LayoutCoordinates?)?,
    reduceAnimation: Boolean = false,
    modifier: Modifier = Modifier
) {
    val palette = LocalThemePalette.current
    val isLight = palette.isLight
    val primary = MaterialTheme.colorScheme.primary
    val baseFg = if (isLight) Color(0xFF0E131D) else Color.White
    val voiceCd = stringResource(R.string.cd_voice_command)
    val settingsCd = if (authState.isSignedIn && !authState.accountLabel.isNullOrBlank()) {
        stringResource(R.string.cd_settings_account_signed_in, authState.accountLabel)
    } else {
        stringResource(R.string.cd_settings_account)
    }
    val initials = remember(authState.isSignedIn, authState.accountLabel) {
        if (!authState.isSignedIn) null else extractAccountInitials(authState.accountLabel)
    }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showVoiceButton) {
            LiquidGlassCard(
                cornerRadius = 999.dp,
                backdropLayer = backdropLayer,
                backdropCoordsProvider = backdropCoordsProvider,
                blurRadiusDp = 3.0.dp,
                fallbackBlurRadiusDp = 4.5.dp,
                waveAmpDp = 1.5.dp,
                bleedDp = 20.dp,
                accentTint = if (voiceActive) primary else null,
                shadowElevation = 14.dp,
                fallbackAlphaScale = 0.72f,
                reduceAnimation = reduceAnimation,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(48.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            color = if (voiceActive) primary.copy(alpha = 0.24f) else Color.Transparent,
                            shape = CircleShape
                        )
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = voiceCd,
                            onClick = onVoiceClick
                        )
                        .testTag("top_voice_btn")
                ) {
                    Icon(
                        imageVector = if (voiceActive) Icons.Filled.Mic else Icons.Outlined.Mic,
                        contentDescription = voiceCd,
                        tint = if (voiceActive) primary else if (isLight) primary else Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        LiquidGlassCard(
            cornerRadius = 999.dp,
            backdropLayer = backdropLayer,
            backdropCoordsProvider = backdropCoordsProvider,
            blurRadiusDp = 3.0.dp,
            fallbackBlurRadiusDp = 4.5.dp,
            waveAmpDp = 1.5.dp,
            bleedDp = 20.dp,
            shadowElevation = 14.dp,
            fallbackAlphaScale = 0.72f,
            reduceAnimation = reduceAnimation,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = settingsCd,
                        onClick = onSettingsClick
                    )
                    .testTag("top_settings_profile_btn")
            ) {
                if (initials != null) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(primary.copy(alpha = 0.88f), CircleShape)
                            .border(1.dp, Color.White.copy(alpha = 0.55f), CircleShape)
                            .semantics { contentDescription = settingsCd }
                    ) {
                        Text(
                            text = initials,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = FontWeight.Bold,
                                fontSize = if (initials.length > 1) 12.sp else 14.sp
                            ),
                            color = Color.White,
                            maxLines = 1
                        )
                    }
                } else {
                    Icon(
                        imageVector = Icons.Filled.AccountCircle,
                        contentDescription = settingsCd,
                        tint = baseFg,
                        modifier = Modifier.size(27.dp)
                    )
                }
            }
        }
    }
}

private fun extractAccountInitials(label: String?): String {
    val clean = label?.trim().orEmpty()
    if (clean.isEmpty()) return "A"
    val base = if (clean.contains("@")) clean.substringBefore("@") else clean
    val parts = base
        .split(' ', '.', '_', '-')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it.first().isLetterOrDigit() }
    return when {
        parts.size >= 2 -> "${parts[0].first()}${parts[1].first()}".uppercase(Locale.US)
        parts.size == 1 -> parts[0].first().uppercaseChar().toString()
        else -> clean.first().uppercaseChar().toString()
    }
}
