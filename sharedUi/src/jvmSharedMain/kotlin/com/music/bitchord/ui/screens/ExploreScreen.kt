package com.music.bitchord.ui.screens

import com.music.bitchord.sharedui.resources.*
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.UiState
import com.music.bitchord.ui.components.MessageState
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.PullToRefresh
import com.music.bitchord.ui.components.ShimmerBox
import com.music.bitchord.ui.components.feedSkeleton
import com.music.bitchord.ui.icons.BitChordIcons

/**
 * Explore, Apple Music style: one big title over a hairline, then the
 * server's own sections in order — the first (moods) leads with a hero card
 * and a two-column grid, the rest (genres) read as a plain list of rows.
 * Every heading and category is the server's, in the listener's language;
 * tapping any of them opens that category's playlists.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExploreScreen(
    state: UiState<List<MoodGenreSection>>,
    listState: LazyListState,
    onCategoryClick: (MoodGenre) -> Unit,
    onRetry: () -> Unit,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    pullState: PullToRefreshState,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    /** The big "Explore" heading; the desktop's pages carry none. */
    showTitle: Boolean = true,
) {
    // A category the server repeats across sections shows once, in the
    // first section that carries it.
    val sections = when (state) {
        is UiState.Success -> {
            val seen = mutableSetOf<Pair<String, String?>>()
            state.data.mapNotNull { section ->
                val items = section.items.filter { seen.add(it.browseId to it.params) }
                if (items.isEmpty()) null else section.copy(items = items)
            }
        }
        else -> emptyList()
    }
    PullToRefresh(
        refreshing = refreshing,
        onRefresh = onRefresh,
        state = pullState,
        modifier = modifier,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val columns = moodColumns(maxWidth)
            LazyColumn(
                state = listState,
                contentPadding = contentPadding,
                modifier = Modifier.fillMaxSize(),
            ) {
                if (showTitle) {
                    item(key = "title") {
                        Column {
                            Text(
                                text = stringResource(Res.string.explore),
                                style = MaterialTheme.typography.displayLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.padding(
                                    start = PAGE_GUTTER,
                                    end = PAGE_GUTTER,
                                    top = 8.dp,
                                    bottom = 12.dp,
                                ),
                            )
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                                thickness = 0.5.dp,
                                color = MaterialTheme.colorScheme.outline,
                            )
                            Spacer(Modifier.height(18.dp))
                        }
                    }
                }
                when (state) {
                    UiState.Loading -> item(key = "skeleton") { ExploreSkeleton(columns) }
                    is UiState.Error -> item(key = "error") {
                        MessageState(state.message, actionLabel = stringResource(Res.string.retry), onAction = onRetry)
                    }
                    is UiState.Success -> {
                        sections.forEachIndexed { index, section ->
                            item(key = "section-$index-${section.title}") {
                                ExploreSectionHeader(
                                    title = section.title,
                                    topPadding = when {
                                        index == 0 && showTitle -> 0.dp
                                        index == 0 -> 4.dp
                                        else -> 24.dp
                                    },
                                    bottomPadding = if (index == 0) 12.dp else 4.dp,
                                )
                            }
                            if (index == 0) {
                                val hero = section.items.first()
                                item(key = hero.key) {
                                    MoodHeroCard(
                                        item = hero,
                                        onClick = { onCategoryClick(hero) },
                                        modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                                    )
                                }
                                val rows = section.items.drop(1).chunked(columns)
                                items(rows, key = { row -> "grid-" + row.first().key }) { row ->
                                    MoodGridRow(row = row, columns = columns, onCategoryClick = onCategoryClick)
                                }
                            } else {
                                itemsIndexed(section.items, key = { _, item -> "row-" + item.key }) { index, item ->
                                    GenreListRow(
                                        item = item,
                                        showDivider = index < section.items.lastIndex,
                                        onClick = { onCategoryClick(item) },
                                    )
                                }
                            }
                        }
                        item(key = "bottom") { Spacer(Modifier.height(24.dp)) }
                    }
                }
            }
        }
    }
}

private val MoodGenre.key: String get() = "$browseId|$params"

@Composable
private fun ExploreSectionHeader(title: String, topPadding: Dp, bottomPadding: Dp) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.colorScheme.onBackground,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(
            start = PAGE_GUTTER,
            end = PAGE_GUTTER,
            top = topPadding,
            bottom = bottomPadding,
        ),
    )
}

/**
 * The first mood, full width: its cover as a duotone under a bottom scrim,
 * the brand eyebrow and the category name over it.
 */
@Composable
private fun MoodHeroCard(item: MoodGenre, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tone = remember(item.stripeColor, item.title) { moodTone(item) }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(HERO_HEIGHT)
            .clip(HERO_SHAPE)
            .clickable(onClick = onClick),
    ) {
        CategoryArt(item = item, tone = tone, iconSize = 0.dp, modifier = Modifier.fillMaxSize())
        Icon(
            imageVector = BitChordIcons.MusicNote,
            contentDescription = null,
            tint = Color.White.copy(alpha = .25f),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = 14.dp, y = (-18).dp)
                .rotate(10f)
                .size(128.dp),
        )
        Box(
            Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        .45f to Color.Transparent,
                        1f to Color.Black.copy(alpha = .62f),
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(16.dp),
        ) {
            Text(
                text = "BeatBliss".uppercase(),
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp),
                color = Color.White.copy(alpha = .85f),
            )
            Text(
                text = item.title,
                style = MaterialTheme.typography.headlineMedium,
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MoodGridRow(
    row: List<MoodGenre>,
    columns: Int,
    onCategoryClick: (MoodGenre) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(GRID_SPACING),
        modifier = Modifier
            .padding(horizontal = PAGE_GUTTER)
            .padding(top = GRID_SPACING),
    ) {
        row.forEach { item ->
            MoodGridCard(
                item = item,
                onClick = { onCategoryClick(item) },
                modifier = Modifier.weight(1f),
            )
        }
        // Short rows keep their cards the size of a full row's.
        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
    }
}

/** Artwork over a label on a quiet card — the grid half of the design. */
@Composable
private fun MoodGridCard(item: MoodGenre, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tone = remember(item.stripeColor, item.title) { moodTone(item) }
    Column(
        modifier = modifier
            .clip(GRID_CARD_SHAPE)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
    ) {
        CategoryArt(
            item = item,
            tone = tone,
            iconSize = 40.dp,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(GRID_ART_ASPECT),
        )
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(Res.string.playlists),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** One genre: a small cover swatch, its name, a chevron, a hairline under. */
@Composable
private fun GenreListRow(item: MoodGenre, showDivider: Boolean, onClick: () -> Unit) {
    val tone = remember(item.stripeColor, item.title) { moodTone(item) }
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = PAGE_GUTTER, vertical = 11.dp),
        ) {
            CategoryArt(
                item = item,
                tone = tone,
                iconSize = 20.dp,
                modifier = Modifier
                    .size(ROW_SWATCH_SIZE)
                    .clip(ROW_SWATCH_SHAPE),
            )
            Spacer(Modifier.width(13.dp))
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = BitChordIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .6f),
                modifier = Modifier.size(20.dp),
            )
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = PAGE_GUTTER + ROW_SWATCH_SIZE + 13.dp, end = PAGE_GUTTER),
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

/**
 * A category's cover redrawn as a duotone of its stripe colour, or — before
 * the cover loads, or when the category has none — that colour as a gradient
 * behind a music note. [iconSize] of zero draws no note (the hero carries
 * its own watermark).
 */
@Composable
private fun CategoryArt(item: MoodGenre, tone: MoodTone, iconSize: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.background(
            Brush.linearGradient(listOf(tone.highlight, tone.stripe)),
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (item.thumbnailUrl != null) {
            AsyncImage(
                model = item.thumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                colorFilter = tone.duotone,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (iconSize > 0.dp) {
            Icon(
                imageVector = BitChordIcons.MusicNote,
                contentDescription = null,
                tint = Color.White.copy(alpha = .9f),
                modifier = Modifier.size(iconSize),
            )
        }
    }
}

/**
 * A solid stripe down the left and the category's cover filling the rest,
 * redrawn as a duotone of the stripe's colour so every card reads as one
 * tinted sleeve rather than a photo pasted onto a swatch.
 *
 * Only the artwork: the caller sizes, clips and makes it clickable, which is
 * how the TV app wraps the same sleeve in its own focus treatment.
 */
@Composable
fun MoodGenreSleeve(
    item: MoodGenre,
    modifier: Modifier = Modifier,
    titleStyle: TextStyle = MaterialTheme.typography.titleMedium,
) {
    val tone = remember(item.stripeColor, item.title) { moodTone(item) }
    Box(modifier = modifier.background(tone.stripe)) {
        Box(
            Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .fillMaxWidth(1f - MOOD_STRIPE_FRACTION)
                .background(tone.placeholder),
        ) {
            item.thumbnailUrl?.let { artwork ->
                AsyncImage(
                    model = artwork,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    colorFilter = tone.duotone,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        // Pale stripes (Energize's cream, Feel good's mint) would swallow
        // white type; a soft shade under the title keeps it legible.
        Box(
            Modifier
                .matchParentSize()
                .background(Brush.verticalGradient(0f to Color.Black.copy(alpha = .24f), .62f to Color.Transparent)),
        )
        Text(
            text = item.title,
            style = titleStyle.copy(
                shadow = Shadow(Color.Black.copy(alpha = .35f), offset = Offset(0f, 1f), blurRadius = 6f),
            ),
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

private class MoodTone(
    val stripe: Color,
    val placeholder: Color,
    val highlight: Color,
    val duotone: ColorFilter,
)

private fun moodTone(item: MoodGenre): MoodTone {
    val base = item.stripeColor?.let { Color(it.toInt()) } ?: fallbackMoodColor(item.title)
    // YouTube's palette is already pastel; a touch of black keeps it from
    // glowing against the black page.
    val stripe = lerp(base, Color.Black, .08f)
    val shadow = lerp(base, Color.Black, .68f)
    val highlight = lerp(base, Color.White, .32f)
    return MoodTone(
        stripe = stripe,
        placeholder = lerp(shadow, highlight, .45f),
        highlight = highlight,
        duotone = duotone(shadow, highlight),
    )
}

/**
 * Maps each pixel's luminance onto the ramp [shadow] to [highlight]. Offsets
 * are in 0..255, which Compose honours on Skia too (it rescales them).
 */
private fun duotone(shadow: Color, highlight: Color): ColorFilter {
    fun channel(from: Float, to: Float): FloatArray {
        val span = to - from
        return floatArrayOf(span * .299f, span * .587f, span * .114f, 0f, from * 255f)
    }
    return ColorFilter.colorMatrix(
        ColorMatrix(
            channel(shadow.red, highlight.red) +
                channel(shadow.green, highlight.green) +
                channel(shadow.blue, highlight.blue) +
                floatArrayOf(0f, 0f, 0f, 1f, 0f),
        ),
    )
}

/** For a button that came without YouTube's colour: muted, never neon. */
private fun fallbackMoodColor(title: String): Color = when ((title.hashCode() and Int.MAX_VALUE) % 8) {
    0 -> Color(0xFFCC6A55)
    1 -> Color(0xFFC07A92)
    2 -> Color(0xFF9C8AC0)
    3 -> Color(0xFF8090C8)
    4 -> Color(0xFFD0A060)
    5 -> Color(0xFF6A88B0)
    6 -> Color(0xFF7AAED0)
    else -> Color(0xFF86B890)
}

private val HERO_HEIGHT = 168.dp
private val HERO_SHAPE = RoundedCornerShape(18.dp)

/** Gap between grid cards, in both directions, and under the hero. */
private val GRID_SPACING = 14.dp

private val GRID_CARD_SHAPE = RoundedCornerShape(16.dp)

/** Width over height of a grid card's artwork; a phone card lands near 104dp. */
private const val GRID_ART_ASPECT = 1.52f

private val ROW_SWATCH_SIZE = 46.dp
private val ROW_SWATCH_SHAPE = RoundedCornerShape(10.dp)

/** Width over height; a two-column phone row lands at about 100dp tall. */
const val MOOD_CARD_ASPECT = 1.72f

/** How much of the card the solid stripe covers before the artwork starts. */
private const val MOOD_STRIPE_FRACTION = .28f

/**
 * The narrowest a mood card is let get before the row drops a column.
 *
 * Pitched so every phone still gets its two (the widest, 448dp, has room for
 * 1.8 of these), while a tablet or a window lays out as many as fit rather
 * than two cards each half a screen wide.
 */
private val MOOD_MIN_CARD_WIDTH = 220.dp

private const val MOOD_MAX_COLUMNS = 6

private fun moodColumns(available: Dp): Int {
    val row = available - PAGE_GUTTER * 2
    return ((row + GRID_SPACING) / (MOOD_MIN_CARD_WIDTH + GRID_SPACING)).toInt().coerceIn(2, MOOD_MAX_COLUMNS)
}

/** The page's shape while it loads: hero, a grid row, then list rows. */
@Composable
private fun ExploreSkeleton(columns: Int) {
    Column(Modifier.padding(horizontal = PAGE_GUTTER)) {
        ShimmerBox(Modifier.fillMaxWidth().height(HERO_HEIGHT), HERO_SHAPE)
        repeat(2) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(GRID_SPACING),
                modifier = Modifier.padding(top = GRID_SPACING),
            ) {
                repeat(columns) {
                    ShimmerBox(
                        Modifier.weight(1f).aspectRatio(GRID_ART_ASPECT * .72f),
                        GRID_CARD_SHAPE,
                    )
                }
            }
        }
        Spacer(Modifier.height(28.dp))
        repeat(4) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 11.dp),
            ) {
                ShimmerBox(Modifier.size(ROW_SWATCH_SIZE), ROW_SWATCH_SHAPE)
                Spacer(Modifier.width(13.dp))
                ShimmerBox(Modifier.fillMaxWidth(.45f).height(16.dp), RoundedCornerShape(6.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoodGenrePlaylistsScreen(
    title: String,
    state: UiState<List<HomeShelf>>,
    listState: LazyListState,
    onItemClick: (ShelfItem) -> Unit,
    onRetry: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        state = listState,
        contentPadding = contentPadding,
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Text(
                text = title,
                style = MaterialTheme.typography.displayLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
            )
        }
        when (state) {
            UiState.Loading -> feedSkeleton()
            is UiState.Error -> item {
                MessageState(state.message, actionLabel = stringResource(Res.string.retry), onAction = onRetry)
            }
            is UiState.Success -> items(state.data, key = { it.title }) { shelf ->
                Shelf(shelf = shelf, onItemClick = onItemClick)
            }
        }
    }
}
