package com.music.bitchord.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.R

/**
 * BeatBliss's loading screen, shown over Home for the first moment of a cold
 * launch while the feed loads underneath it. The mark is the real launcher
 * icon artwork ([R.drawable.ic_launcher_foreground], the green triangle
 * and black b on its black tile), never a redrawn note. No developer credit,
 * by request.
 */
@Composable
fun BeatBlissLoadingScreen(modifier: Modifier = Modifier) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val pop by animateFloatAsState(
        targetValue = if (shown) 1f else 0.82f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 260f),
        label = "loadingIconPop",
    )
    val fade by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(durationMillis = 420),
        label = "loadingFade",
    )
    val transition = rememberInfiniteTransition(label = "loadingWaves")
    val wave by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "loadingWave",
    )
    val barSlide by transition.animateFloat(
        initialValue = -1f,
        targetValue = 2.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "loadingBar",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF050505)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.alpha(fade),
        ) {
            Box(contentAlignment = Alignment.Center) {
                // Ring waves spreading from behind the icon tile.
                repeat(3) { index ->
                    val phase = (wave + index / 3f) % 1f
                    Box(
                        modifier = Modifier
                            .size(150.dp)
                            .graphicsLayer {
                                val scale = 0.72f + phase * 0.85f
                                scaleX = scale
                                scaleY = scale
                            }
                            .alpha((1f - phase) * 0.5f)
                            .border(1.dp, Color(0xFF20B653), CircleShape),
                    )
                }
                // The launcher icon tile itself, popping in.
                Box(
                    modifier = Modifier
                        .size(124.dp)
                        .graphicsLayer {
                            scaleX = pop
                            scaleY = pop
                        }
                        .clip(RoundedCornerShape(28.dp))
                        .background(Color(0xFF161313))
                        .border(1.dp, Color.White.copy(alpha = 0.28f), RoundedCornerShape(28.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_launcher_foreground),
                        contentDescription = "BeatBliss",
                        modifier = Modifier
                            .fillMaxSize()
                            // The adaptive-icon foreground is scaled into the
                            // mask safe zone (0.667); undo that so the triangle
                            // fills the tile the way it does on the home screen.
                            .graphicsLayer {
                                scaleX = 1.5f
                                scaleY = 1.5f
                            },
                    )
                }
            }
            Spacer(Modifier.height(30.dp))
            Text(
                text = "BeatBliss",
                color = Color.White,
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "FEEL THE MUSIC",
                color = Color.White.copy(alpha = 0.68f),
                fontSize = 13.sp,
                letterSpacing = 2.6.sp,
            )
            Spacer(Modifier.height(42.dp))
            // Equalizer bars.
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.height(34.dp),
            ) {
                val heights = listOf(12, 26, 34, 22, 14)
                heights.forEachIndexed { index, base ->
                    val phase = (wave * 2f + index * 0.18f) % 1f
                    val bounce = if (phase < 0.5f) phase * 2f else (1f - phase) * 2f
                    Box(
                        modifier = Modifier
                            .width(5.dp)
                            .height((base * (0.45f + bounce * 0.55f)).dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(Color.White),
                    )
                }
            }
            Spacer(Modifier.height(26.dp))
            // Loading bar.
            Box(
                modifier = Modifier
                    .width(132.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(Color.White.copy(alpha = 0.18f)),
            ) {
                Box(
                    modifier = Modifier
                        .offset(x = (barSlide * 60).dp)
                        .width(60.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color.White),
                )
            }
        }
    }
}
