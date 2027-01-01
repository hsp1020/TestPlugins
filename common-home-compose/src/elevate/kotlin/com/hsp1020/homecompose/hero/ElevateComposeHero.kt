package com.hsp1020.homecompose.hero

import com.hsp1020.homecompose.HomeHeroRenderer

import kotlin.uuid.Uuid
import android.content.res.Configuration
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.settings.SettingsProvidersScreen.toStringRes
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream4.compose.BlackButton
import com.lagradost.cloudstream4.compose.DotsIndicator
import com.lagradost.cloudstream4.compose.ImmutableSearchResponse
import com.lagradost.cloudstream4.compose.LoadingLine
import com.lagradost.cloudstream4.compose.RoundedShape
import com.lagradost.cloudstream4.compose.SearchResponseAction
import com.lagradost.cloudstream4.compose.SearchResponseOperation
import com.lagradost.cloudstream4.compose.fadedOutline
import com.lagradost.cloudstream4.compose.focusOutline
import com.lagradost.cloudstream4.compose.gradientEffect
import com.lagradost.cloudstream4.compose.grayColor
import com.lagradost.cloudstream4.compose.html
import com.lagradost.cloudstream4.compose.loading
import com.lagradost.cloudstream4.compose.rounded
import com.lagradost.cloudstream4.compose.shimmerColor
import com.lagradost.cloudstream4.compose.whiteColor
import com.lagradost.cloudstream4.compose.whiteOutline
import com.lagradost.cloudstream4.state.SearchableData
import com.lagradost.cloudstream4.viewmodels.HomeAction
import com.lagradost.cloudstream4.viewmodels.ImmutableHero
import com.mihon.material.padding
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import com.lagradost.cloudstream3.ui.home.HomeScreen
import android.widget.TextView

/** Scoped hero rendering adapted from CloudStream HomeScreen, pinned f2ffe6a21b62d1e79ae0db31db7fe5cfa4eef57c.
 * Native pager, loading, selection, click actions and TV focus paths retained. */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
class ElevateComposeHero(
    private val enhancedRatings: () -> Any?,
    private val fetchRatings: suspend (Any, ImmutableSearchResponse) -> List<String>,
    private val decorateRatings: (Any, List<String>, Float) -> CharSequence,
    private val presentationKey: () -> Any?,
    private val fetchMetadata: suspend (ImmutableSearchResponse) -> ImmutableSearchResponse,
    private val translatePlot: suspend (ImmutableSearchResponse, String) -> ImmutableSearchResponse
) {
    private val renderCallback: HomeHeroRenderer = { row, onAction, phone -> render(row, onAction, phone) }
    val renderer: Any get() = renderCallback
    private var revision by mutableIntStateOf(0)
    fun refresh() { revision++ }
    @Composable fun render(row: SearchableData<Uuid, ImmutableHero>, onAction: (HomeAction) -> Unit, phone: Boolean) {
        val settingsRevision = revision
        val ratingsActive = enhancedRatings() != null
        val presentationActive = presentationKey() != null
        val active = ratingsActive || presentationActive
        LaunchedEffect(settingsRevision) {
            android.util.Log.d("ElevateAnimeTrace", "feature=HERO_RENDER ratings=$ratingsActive presentation=$presentationActive")
        }
        if (phone && active) PhoneHeroRow(row, onAction)
        else if (!phone && active) TvHeroRow(row, onAction)
        else if (phone) HomeScreen.PhoneHeroRow(row, onAction)
        else HomeScreen.TvHeroRow(row, onAction)
    }

    @Composable private fun rememberRatings(hero: ImmutableHero): List<String> {
        val owner = enhancedRatings() ?: return emptyList()
        if (!hero.hasLoaded || hero.error != null) return emptyList()
        val response = hero.response
        val values by key(revision, owner, response.apiName, response.url, response.syncData, response.type) {
            produceState<List<String>>(emptyList()) { value = fetchRatings(owner, response) }
        }
        return values
    }

    @Composable private fun rememberPresentation(hero: ImmutableHero?): ImmutableSearchResponse? {
        val original = hero?.response ?: return null
        val owner = presentationKey() ?: return original
        if (!hero.hasLoaded || hero.error != null) return original
        val display by key(revision, owner, original) {
            produceState(original) {
                val display = fetchMetadata(original)
                android.util.Log.d("ElevateAnimeTrace", "feature=HERO_PRESENTATION stage=METADATA changed=${display != original}")
                value = display
                val translated = translatePlot(display, original.name)
                android.util.Log.d("ElevateAnimeTrace", "feature=HERO_PRESENTATION stage=PLOT changed=${translated.plot != display.plot}")
                value = translated
            }
        }
        return display
    }

    @Composable private fun EnhancedRatingText(values: List<String>) {
        val owner = enhancedRatings() ?: return
        val textColor = MaterialTheme.colorScheme.onBackground.toArgb()
        AndroidView(factory = { context -> TextView(context).apply {
                textSize = 14f
                isClickable = false; isFocusable = false
                maxLines = 2
            } }, update = { view ->
                view.setTextColor(textColor)
                if (view.tag != values) {
                    view.text = decorateRatings(owner, values, view.textSize)
                    view.tag = values
                }
            })
    }

    @Composable
    private fun PhoneHeroRow(row: SearchableData<Uuid, ImmutableHero>, onAction: (HomeAction) -> Unit) {
        if (row.sorted.isEmpty()) {
            return
        }

        val pagerState = rememberPagerState(initialPage = 0) { row.sorted.size }
        val selectedHero = row.sorted.getOrNull(pagerState.currentPage)?.let { row[it] }
        val selectedDisplay = rememberPresentation(selectedHero)

        /** Preload prev and next */
        LaunchedEffect(pagerState.currentPage, row.sorted) {
            for (index in pagerState.currentPage - 1..pagerState.currentPage + 1) {
                val uuid = row.sorted.getOrNull(index) ?: continue
                onAction(HomeAction.SelectHero(uuid))
            }
        }

        Column(
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
        ) {
            Box(
                contentAlignment = Alignment.BottomCenter,
                modifier = Modifier.padding(horizontal = MaterialTheme.padding.medium)
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .semantics { role = Role.Carousel }
                        .fillMaxWidth()
                        .rounded()
                        .fadedOutline()
                        .focusOutline(),
                ) { page ->
                    val uuid = row.sorted.getOrNull(page) ?: return@HorizontalPager
                    val hero = row[uuid] ?: return@HorizontalPager
                    val display = selectedDisplay?.takeIf { it.uuid == hero.response.uuid } ?: hero.response
                    val interactionSource = remember { MutableInteractionSource() }
                    val isHorizontal =
                        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
                    Box(contentAlignment = Alignment.BottomCenter) {
                        val errorPainter = ColorPainter(Color.Transparent)
                        AsyncImage(
                            model = when {
                                hero.isLoading -> {
                                    null
                                }

                                else -> {
                                    /** We use backgroundImageRequest to avoid having a double poster */
                                    display.backgroundImageRequest()
                                }
                            },
                            error = errorPainter,
                            fallback = errorPainter,
                            contentDescription = display.name,
                            contentScale = ContentScale.Crop,
                            clipToBounds = true,
                            alignment = Alignment.TopCenter,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(HomeScreen.aspectRatioPhoneHero(isHorizontal))
                                .background(MaterialTheme.colorScheme.background)
                                /** This is semi transparent,
                                 * so we actually cant remove
                                 * MaterialTheme.colorScheme.background here */
                                .background(grayColor)
                                .let { modifier ->
                                    if (hero.isLoading) {
                                        modifier.gradientEffect(shimmerColor)
                                    } else {
                                        modifier
                                    }
                                }
                                .combinedClickable(
                                    onClickLabel = stringResource(R.string.home_more_info),
                                    role = Role.Image,
                                    interactionSource = interactionSource,
                                    onClick = {
                                        onAction(
                                            HomeAction.ResultAction(
                                                data = SearchResponseAction(
                                                    response = hero.response,
                                                    operation = SearchResponseOperation.Open
                                                )
                                            )
                                        )
                                    },
                                    onLongClick = {
                                        onAction(
                                            HomeAction.ResultAction(
                                                data = SearchResponseAction(
                                                    response = hero.response,
                                                    operation = SearchResponseOperation.Metadata
                                                )
                                            )
                                        )
                                    }
                                )
                                .graphicsLayer {
                                    val horizontalOffset =
                                        (pagerState.currentPage - page + pagerState.currentPageOffsetFraction) *
                                                size.width * 0.5f

                                    if (horizontalOffset > 0) {
                                        this.translationX = horizontalOffset
                                    }
                                }
                        )

                        Box(
                            Modifier
                                .height(150.dp)
                                .fillMaxWidth()
                                .background(
                                    Brush.verticalGradient(
                                        0.0f to Color.Transparent,
                                        /**
                                         * We use a hardcoded color to avoid white theme
                                         * having a white shadow
                                         * */
                                        0.5f to Color(0xB3111111)
                                    )
                                )
                        )

                        Box(
                            contentAlignment =
                                if (isHorizontal) {
                                    Alignment.BottomStart
                                } else {
                                    Alignment.BottomCenter
                                },
                            modifier = Modifier
                                .padding(
                                    start = MaterialTheme.padding.medium,
                                    end = MaterialTheme.padding.medium,
                                    bottom = MaterialTheme.padding.large
                                )
                                .fillMaxWidth()
                        ) {
                            var imageVisible by rememberSaveable(uuid.toString()) { mutableStateOf(true) }
                            val request = display.logoImageRequest()
                            if (!hero.isLoading && request != null) {
                                AsyncImage(
                                    model = request,
                                    alpha = if (imageVisible) {
                                        1.0f
                                    } else {
                                        0.0f
                                    },
                                    contentDescription = null,
                                    onError = {
                                        imageVisible = false
                                    },
                                    onLoading = {
                                        imageVisible = true
                                    },
                                    onSuccess = {
                                        imageVisible = true
                                    },
                                    modifier = Modifier.height(100.dp).widthIn(min = 100.dp, max = 200.dp),
                                    contentScale = ContentScale.Fit
                                )
                            }
                            if ((!imageVisible || request == null) && !hero.isLoading) {
                                Text(
                                    text = display.name,
                                    /** Hardcode the color as we always want white on black
                                     * no matter the theme */
                                    color = whiteColor,
                                    style = MaterialTheme.typography.titleLargeEmphasized,
                                    textAlign =
                                        if (isHorizontal) {
                                            TextAlign.Start
                                        } else {
                                            TextAlign.Center
                                        },
                                )
                            }
                        }
                    }
                }
                DotsIndicator(pagerState.currentPage, pagerState.settledPage, pagerState.pageCount)
            }

            Spacer(Modifier.height(MaterialTheme.padding.extraSmall))

            val uuid = row.sorted.getOrNull(pagerState.currentPage) ?: return@Column
            val hero = row[uuid] ?: return@Column
            val display = selectedDisplay?.takeIf { it.uuid == hero.response.uuid } ?: hero.response

            if (hero.isLoading) {
                Column(
                    modifier = Modifier.padding(horizontal = MaterialTheme.padding.medium),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    Spacer(modifier = Modifier.height(MaterialTheme.padding.extraSmall))
                    LoadingLine(0.7f)
                    LoadingLine()
                    LoadingLine()
                    LoadingLine(0.4f)
                }
            } else {
                val ratingValues = rememberRatings(hero)
                FlowRow(
                    itemVerticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(
                        space = MaterialTheme.padding.small
                    ),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = MaterialTheme.padding.medium)
                ) {
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                        val tvType = hero.response.type
                        val contentRating = display.contentRating
                        if (contentRating != null) {
                            Text(
                                text = contentRating,
                                modifier = Modifier
                                    .rounded()
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(
                                        vertical = MaterialTheme.padding.extraSmall,
                                        horizontal = MaterialTheme.padding.small
                                    )
                            )
                        }

                        if (tvType != null) {
                            Text(text = stringResource(tvType.toStringRes()))
                        }
                        if (display.year != null) {
                            Text(text = display.year.toString())
                        }
                        if (tvType != null) {
                            val episodes = hero.response.episodes.values.maxOrNull()

                            when (tvType) {
                                TvType.AnimeMovie, TvType.Live, TvType.Movie, TvType.Torrent, TvType.Video -> {
                                    if (display.duration != null) {
                                        Text(text = display.duration.toString())
                                    }
                                }

                                TvType.Anime, TvType.AsianDrama, TvType.Cartoon, TvType.TvSeries -> {
                                    if (episodes != null && episodes > 0) {
                                        Text(text = "$episodes ${stringResource(R.string.episodes)}")
                                    }
                                }

                                else -> {}
                            }
                        }
                        if (ratingValues.isEmpty()) HomeScreen.StarText(display.score)
                        for (tag in display.tags.take(10)) {
                            Text(
                                style = MaterialTheme.typography.bodyMedium,
                                text = tag,
                                modifier = Modifier
                                    .rounded()
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(
                                        vertical = MaterialTheme.padding.extraSmall,
                                        horizontal = MaterialTheme.padding.small
                                    )
                            )
                        }
                    }
                }

                if (ratingValues.isNotEmpty()) Box(Modifier.padding(horizontal = MaterialTheme.padding.medium)) {
                    EnhancedRatingText(ratingValues)
                }
                val plot = display.plot?.html()

                if (!plot.isNullOrBlank()) PlotText(plot)
            }
            Spacer(Modifier.height(MaterialTheme.padding.extraSmall))
        }
    }

    @Composable private fun PlotText(plot: androidx.compose.ui.text.AnnotatedString) {
        var shown by remember { mutableStateOf(false) }
        if (shown) AlertDialog(
            properties = DialogProperties(usePlatformDefaultWidth = false),
            containerColor = MaterialTheme.colorScheme.background,
            onDismissRequest = { shown = false },
            title = { Text(stringResource(R.string.synopsis)) },
            text = { Text(plot, Modifier.verticalScroll(rememberScrollState()), color = MaterialTheme.colorScheme.onBackground) },
            confirmButton = {},
            dismissButton = { BlackButton(text = stringResource(R.string.dismiss)) { shown = false } }
        )
        Text(plot, style = MaterialTheme.typography.bodyMedium, maxLines = 4,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = MaterialTheme.padding.small)
                .rounded().clickable { shown = true }.padding(MaterialTheme.padding.small))
    }

    @Composable
    private fun TvHeroRow(row: SearchableData<Uuid, ImmutableHero>, onAction: (HomeAction) -> Unit) {
        if (row.sorted.isEmpty()) {
            return
        }

        val pagerState = rememberPagerState(initialPage = 0) { row.sorted.size }
        val selectedHero = row.sorted.getOrNull(pagerState.currentPage)?.let { row[it] }
        val selectedDisplay = rememberPresentation(selectedHero)

        /** Preload prev and next */
        LaunchedEffect(pagerState.currentPage, row.sorted) {
            for (index in pagerState.currentPage - 1..pagerState.currentPage + 1) {
                val uuid = row.sorted.getOrNull(index) ?: continue
                onAction(HomeAction.SelectHero(uuid))
            }
        }

        val imageVisible = remember(row.sorted) { mutableStateMapOf<Uuid, Boolean>() }
        Column(
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
            modifier = Modifier.padding(
                start = MaterialTheme.padding.medium,
                end = MaterialTheme.padding.medium,
                bottom = MaterialTheme.padding.medium
            )
        ) {
            var hasFocus by remember { mutableStateOf(false) }

            Box(
                contentAlignment = Alignment.BottomCenter,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(grayColor)
                    .rounded()
                    .onFocusChanged { newFocus ->
                        hasFocus = newFocus.hasFocus
                    }
                    .whiteOutline(
                        hasFocus = hasFocus, shape = RoundedShape()
                    )) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.semantics { role = Role.Carousel },
                    // itemSpacing = MaterialTheme.padding.medium
                ) { page ->
                    val uuid = row.sorted.getOrNull(page) ?: return@HorizontalPager
                    val hero = row[uuid] ?: return@HorizontalPager
                    val display = selectedDisplay?.takeIf { it.uuid == hero.response.uuid } ?: hero.response
                    val interactionSource = remember { MutableInteractionSource() }

                    Box(contentAlignment = Alignment.BottomStart) {
                        AsyncImage(
                            model = if (hero.isLoading) {
                                null
                            } else {
                                display.backgroundImageRequest()
                            },
                            fallback = ColorPainter(Color.Transparent),
                            /**
                             * Error is not desirable as it acts as transparent
                             * error = painterResource(R.drawable.poster),
                             * */
                            contentDescription = display.name,
                            contentScale = ContentScale.Crop,
                            clipToBounds = true,
                            alignment = BiasAlignment(0f, -0.5f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateContentSize()
                                .height(
                                    if (hasFocus) {
                                        300.dp
                                    } else {
                                        200.dp
                                    }
                                )
                                .onFocusChanged { newFocus ->
                                    if (newFocus.isFocused) {
                                        onAction(HomeAction.SelectHero(uuid))
                                    }
                                }
                                .let { modifier ->
                                    if (hero.isLoading) {
                                        modifier.loading()
                                    } else {
                                        modifier
                                    }
                                }
                                .clickable(
                                    indication = null,
                                    enabled = true,
                                    onClickLabel = stringResource(R.string.home_more_info),
                                    role = Role.Image,
                                    interactionSource = interactionSource
                                ) {
                                    loadResult(
                                        hero.response.url, hero.response.apiName, hero.response.name
                                    )
                                })

                        Box(
                            contentAlignment = Alignment.BottomStart,
                            modifier = Modifier
                                .padding(
                                    start = MaterialTheme.padding.medium,
                                    end = MaterialTheme.padding.medium,
                                    bottom = MaterialTheme.padding.large
                                )
                                .fillMaxWidth()
                        ) {
                            // var imageVisible by rememberSaveable(uuid.toString()) { mutableStateOf(true) }
                            val model = if (hero.isLoading) {
                                null
                            } else {
                                display.logoImageRequest()
                            }

                            if (model == null) {
                                imageVisible[hero.response.uuid] = false
                            } else {
                                AsyncImage(
                                    model = model,
                                    alpha = if (imageVisible[hero.response.uuid] == true) {
                                        1.0f
                                    } else {
                                        0.0f
                                    },
                                    contentDescription = null,
                                    onError = {
                                        imageVisible[hero.response.uuid] = false
                                    },
                                    onLoading = {
                                        imageVisible[hero.response.uuid] = true
                                    },
                                    onSuccess = {
                                        imageVisible[hero.response.uuid] = true
                                    },
                                    modifier = Modifier
                                        .height(100.dp)
                                        .widthIn(min = 100.dp, max = 200.dp),
                                    contentScale = ContentScale.Fit
                                )
                            }
                        }
                    }
                }
                DotsIndicator(pagerState.currentPage, pagerState.settledPage, pagerState.pageCount)
            }

            Spacer(Modifier.height(MaterialTheme.padding.extraSmall))

            val uuid = row.sorted.getOrNull(pagerState.currentPage) ?: return@Column
            val hero = row[uuid] ?: return@Column
            val display = selectedDisplay?.takeIf { it.uuid == hero.response.uuid } ?: hero.response

            if (imageVisible[hero.response.uuid] != true && !hero.isLoading) {
                Text(text = display.name, style = MaterialTheme.typography.titleLarge)
            }

            val isPreview = LocalInspectionMode.current
            if (!hasFocus && !isPreview) {
                return@Column
            }

            if (hero.isLoading) {
                Spacer(modifier = Modifier.height(MaterialTheme.padding.extraSmall))
                LoadingLine(0.4f)
                LoadingLine()
                LoadingLine()
                LoadingLine(0.7f)
            } else {
                val ratingValues = rememberRatings(hero)
                FlowRow(
                    itemVerticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    maxLines = 1
                ) {
                    display.contentRating?.let { tag ->
                        HomeScreen.Tag(tag)
                    }
                    val tvType = hero.response.type
                    if (tvType != null) {
                        Text(text = stringResource(tvType.toStringRes()))
                    }
                    if (display.year != null) {
                        Text(text = display.year.toString())
                    }
                    if (tvType != null) {
                        val episodes = hero.response.episodes.values.maxOrNull()

                        when (tvType) {
                            TvType.AnimeMovie, TvType.Live, TvType.Movie, TvType.Torrent, TvType.Video -> {
                                if (display.duration != null) {
                                    Text(text = display.duration.toString())
                                }
                            }

                            TvType.Anime, TvType.AsianDrama, TvType.Cartoon, TvType.TvSeries -> {
                                if (episodes != null && episodes > 0) {
                                    Text(text = "$episodes ${stringResource(R.string.episodes)}")
                                }
                            }

                            else -> {}
                        }
                    }
                    if (ratingValues.isEmpty()) HomeScreen.StarText(display.score)

                    for (tag in display.tags.take(10)) {
                        HomeScreen.Tag(tag)
                    }
                }

                if (ratingValues.isNotEmpty()) EnhancedRatingText(ratingValues)
                val plot = display.plot
                if (!plot.isNullOrBlank()) {
                    Text(
                        text = plot.html(),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
        }
    }


}

