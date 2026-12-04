package app.aaps.ui.compose.overview.graphs

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aaps.core.data.configuration.Constants
import app.aaps.core.data.ui.MarkerTier
import app.aaps.core.graph.vico.Square
import app.aaps.core.interfaces.overview.graph.ActivityGraphData
import app.aaps.core.interfaces.overview.graph.BasalGraphData
import app.aaps.core.interfaces.overview.graph.BgDataPoint
import app.aaps.core.interfaces.overview.graph.BgType
import app.aaps.core.interfaces.overview.graph.EpsGraphPoint
import app.aaps.core.interfaces.overview.graph.SeriesType
import app.aaps.core.interfaces.overview.graph.TargetLineData
import app.aaps.core.interfaces.overview.graph.TreatmentGraphData
import app.aaps.core.ui.compose.AapsTheme
import app.aaps.core.ui.compose.LocalDateUtil
import app.aaps.core.ui.compose.LocalProfileUtil
import app.aaps.core.ui.compose.icons.IcBgCheck
import app.aaps.core.ui.compose.icons.IcProfile
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.CartesianDrawingContext
import com.patrykandpatrick.vico.compose.cartesian.VicoScrollState
import com.patrykandpatrick.vico.compose.cartesian.VicoZoomState
import com.patrykandpatrick.vico.compose.cartesian.axis.Axis
import com.patrykandpatrick.vico.compose.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.compose.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianLayerRangeProvider
import com.patrykandpatrick.vico.compose.cartesian.data.lineModel
import com.patrykandpatrick.vico.compose.cartesian.decoration.Decoration
import com.patrykandpatrick.vico.compose.common.Position
import com.patrykandpatrick.vico.compose.cartesian.marker.CartesianMarkerController
import com.patrykandpatrick.vico.compose.cartesian.layer.LineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.common.Fill
import com.patrykandpatrick.vico.compose.common.component.LineComponent
import com.patrykandpatrick.vico.compose.common.component.ShapeComponent
import com.patrykandpatrick.vico.compose.common.component.TextComponent
import com.patrykandpatrick.vico.compose.common.component.rememberTextComponent
import com.patrykandpatrick.vico.compose.common.data.ExtraStore
import kotlin.concurrent.Volatile
import kotlin.math.round

/** Series identifiers */
/** Keep the upright basal overlay small so low glucose values remain legible. */
private const val BG_BASAL_HEIGHT_FRACTION = 0.20

/** Familiar AAPS 3.x basal fills: dark blue for scheduled rate, lighter blue for a temp rate.
 * The existing cyan actual-rate outline and dotted profile-rate line remain on top. */
private val PROFILE_BASAL_FILL = Color(0xFF384695)
private val TEMP_BASAL_FILL = Color(0xFF098CC6)

private fun basalAxisMax(data: BasalGraphData): Double =
    if (data.maxBasal > 0.0) data.maxBasal / BG_BASAL_HEIGHT_FRACTION else 1.0

private const val SERIES_REGULAR = "regular"
private const val SERIES_BUCKETED = "bucketed"
private const val SERIES_PRED_IOB = "pred_iob"
private const val SERIES_PRED_COB = "pred_cob"
private const val SERIES_PRED_ACOB = "pred_acob"
private const val SERIES_PRED_UAM = "pred_uam"
private const val SERIES_PRED_ZT = "pred_zt"

/** All prediction series identifiers, each with the type of prediction it draws */
private val PREDICTION_SERIES = listOf(
    SERIES_PRED_IOB to BgType.IOB_PREDICTION,
    SERIES_PRED_COB to BgType.COB_PREDICTION,
    SERIES_PRED_ACOB to BgType.A_COB_PREDICTION,
    SERIES_PRED_UAM to BgType.UAM_PREDICTION,
    SERIES_PRED_ZT to BgType.ZT_PREDICTION
)

/**
 * From the centre of a reading to the tip of the marker that points at it: the 6 dp dot's radius
 * and 1 dp of air, the same rule as the watch. Both halves of a meal keep this distance, so the
 * reading stays visible as the seam between them. The gap is drawn into the marker shapes, see
 * [createMarkerLine], not added to the marker's y: a dp is steady, a share of the axis is not.
 */
private val MARKER_TIP_GAP = 4.dp

/** The V3-like SMB row is placed above the basal area, at a fixed share of the BG chart height. */
private const val SMB_BG_HEIGHT_FRACTION = 0.28

/** Match the SMB colour (including alpha) used by AAPS 3.4.2.6. */
private val LEGACY_SMB_COLOR = Color(0xC803A9F4)

/** Height of a marker that has no reading near it, as a share of the Y axis above its floor. */
private const val MARKER_FALLBACK_FRACTION = 0.04

/** Size of the icon drawn at a measured glucose value (calibration, BG check). */
private val MARKER_SIZE_CALIBRATION = 14.dp

/**
 * Y data for an empty marker slot. Far below any axis floor, so Vico clips it away — the treatment
 * block always emits every series, so the line list never has to be matched to the data.
 */
private val MARKER_EMPTY_Y = listOf(-10_000.0, -10_000.0)

/**
 * CartesianChartModelProducer.update() skips notifying receivers (and thus skips recomputing axis
 * ranges) when a transaction's partials AND extraStore are both unchanged from the last one. Since
 * scrolling/zooming re-submits identical series data (only the visible window changed), stashing
 * the visible window here forces the extraStore to differ, so Vico actually reprocesses the
 * transaction instead of silently dropping it. Same mechanism as SecondaryGraphCompose.kt.
 */
private val BG_VISIBLE_RANGE_KEY = ExtraStore.Key<Pair<Long?, Long?>>()

/**
 * A [CartesianLayerRangeProvider] backed by plain mutable fields instead of an immutable value
 * object. [CartesianLayerRangeProvider.fixed] returns a NEW instance whenever bounds change,
 * which forces Vico to rebuild the [com.patrykandpatrick.vico.compose.cartesian.layer.LineCartesianLayer]
 * and mint a new CartesianChart id — that in turn triggers Vico's internal chart re-registration,
 * which was found to destabilize BG's live pinch-zoom/scroll gesture handling (BG is the only
 * graph with an interactive chart). This object's IDENTITY never changes across scroll/zoom; only
 * its field values do, read fresh whenever Vico next processes a modelProducer transaction — so
 * the chart itself is never rebuilt mid-gesture. Private to this file: BG is the only graph that
 * needs this (secondary graphs are non-interactive, so `.fixed(...)` churn never affected them).
 */
private class MutableYRangeProvider(
    @Volatile var maxX: Double,
    @Volatile var minY: Double,
    @Volatile var maxY: Double
) : CartesianLayerRangeProvider {
    override fun getMinX(minX: Double, maxX: Double, extraStore: ExtraStore) = 0.0
    override fun getMaxX(minX: Double, maxX: Double, extraStore: ExtraStore) = this.maxX
    override fun getMinY(minY: Double, maxY: Double, extraStore: ExtraStore) = this.minY
    override fun getMaxY(minY: Double, maxY: Double, extraStore: ExtraStore) = this.maxY
}

/**
 * BG Graph using Vico — dual-layer chart.
 *
 * Layer 0 (end axis, hidden): Basal — profile (dashed step) + actual delivered (solid step + solid area fill)
 * Layer 1 (start axis): BG readings — regular (outlined circles) + bucketed (filled, range-colored)
 * Layer 5 (start axis): treatment markers — a manual bolus above the reading pointing down at it,
 * carbs below it pointing up, and a measured value (calibration, BG check) sits on its own value. See
 * [treatmentMarkers] for the placement rules.
 *
 * The basal axis starts at 0, and maxBasal uses [BG_BASAL_HEIGHT_FRACTION] of the graph height.
 *
 * The insulin activity overlay has no axis of its own: it is mapped into the BG axis' units with
 * zero at the low mark (see [activityOverlayScale]), and never changes the BG scale.
 *
 * Scroll/Zoom:
 * - Accepts external scroll/zoom states for synchronization with secondary graphs
 * - This is the primary interactive graph - user controls scroll/zoom here
 */
@Composable
fun BgGraphCompose(
    viewModel: GraphViewModel,
    bgOverlays: List<SeriesType>,
    scrollState: VicoScrollState,
    zoomState: VicoZoomState,
    derivedTimeRange: Pair<Long, Long>?,
    nowTimestamp: Long,
    visibleTimeRange: Pair<Long, Long>? = null,
    /** Press and hold to see the values at a reading. Null turns it off. */
    inspect: GraphInspectState? = null,
    modifier: Modifier = Modifier
) {
    val dateUtil = LocalDateUtil.current
    // Collect flows independently - each triggers recomposition only when it changes
    val bgReadings by viewModel.bgReadingsFlow.collectAsStateWithLifecycle()
    val bucketedData by viewModel.bucketedDataFlow.collectAsStateWithLifecycle()
    val showPredictions = SeriesType.PREDICTIONS in bgOverlays
    val rawPredictions by viewModel.predictionsFlow.collectAsStateWithLifecycle()
    val predictions = if (showPredictions) rawPredictions else emptyList()
    val profileUtil = LocalProfileUtil.current
    val predictionHeadroom = remember(profileUtil.units) { profileUtil.fromMgdlToUnits(PREDICTION_AXIS_HEADROOM_MGDL) }
    val rawBasalData by viewModel.basalGraphFlow.collectAsStateWithLifecycle()
    val targetData by viewModel.targetLineFlow.collectAsStateWithLifecycle()
    val treatmentData by viewModel.treatmentGraphFlow.collectAsStateWithLifecycle()

    // Round 5: use the actual basal-rate graph data in the main BG panel.
    // This affects drawing only; it does not change delivered insulin or the loop.
    val basalData = rawBasalData
    val epsPoints by viewModel.epsGraphFlow.collectAsStateWithLifecycle()
    val showActivity = SeriesType.ACTIVITY in bgOverlays
    val activityData by viewModel.activityGraphFlow.collectAsStateWithLifecycle()
    val chartConfig by viewModel.chartConfigFlow.collectAsStateWithLifecycle()

    // Use derived time range or fall back to default (last GRAPH_TIME_RANGE_HOURS hours)
    val (minTimestamp, maxTimestamp) = derivedTimeRange ?: run {
        val now = dateUtil.now()
        val dayAgo = now - Constants.GRAPH_TIME_RANGE_HOURS * 60 * 60 * 1000L
        dayAgo to now
    }

    // Single model producer shared by all layers
    val modelProducer = remember { CartesianChartModelProducer() }
    val treatmentLabelData = remember { TreatmentLabelData() }
    // Stable holder keeps the original chart identity and shared scrolling/zooming unchanged.
    val basalFillData = remember { BasalFillData() }
    val basalFillDecoration = remember(basalFillData) { BaseAndTempBasalFill(basalFillData) }

    // Colors from theme (stable - won't change)
    val regularColor = AapsTheme.generalColors.originalBgValue
    val lowColor = AapsTheme.generalColors.bgLow
    val inRangeColor = AapsTheme.generalColors.bgInRange
    val highColor = AapsTheme.generalColors.bgHigh
    val basalColor = AapsTheme.elementColors.tempBasal
    val targetLineColor = AapsTheme.elementColors.tempTarget
    val activityColor = AapsTheme.elementColors.activity
    val insulinColor = AapsTheme.elementColors.insulin
    val carbsColor = AapsTheme.elementColors.carbs
    val bgCheckColor = AapsTheme.elementColors.bgCheck

    // Prediction colors
    val iobPredColor = AapsTheme.generalColors.iobPrediction
    val cobPredColor = AapsTheme.generalColors.cobPrediction
    val aCobPredColor = AapsTheme.generalColors.aCobPrediction
    val uamPredColor = AapsTheme.generalColors.uamPrediction
    val ztPredColor = AapsTheme.generalColors.ztPrediction

    // Calculate x-axis range (must match COB graph for alignment)
    val maxX = remember(minTimestamp, maxTimestamp) {
        timestampToX(maxTimestamp, minTimestamp)
    }

    // Stable range-provider instance for the start (BG) axis — created once, mutated in place by
    // submitBgModel rather than recreated (see MutableYRangeProvider).
    val startAxisRangeProvider = remember {
        // V3-style BG axis starts at zero, reserving the lower portion for the basal area.
        val initialScale = niceScale(0.0, chartConfig.highMark)
        MutableYRangeProvider(maxX = maxX, minY = initialScale.min, maxY = initialScale.max)
    }

    // Track which series are currently included (for matching LineProvider)
    val activeSeriesState = remember { mutableStateOf(listOf<String>()) }

    // One transaction after the other, and none is cancelled half-way. When the input changes during a
    // transaction, the newest input waits for it, and the inputs in between are skipped. An effect keyed
    // on the input cancelled the running transaction instead, and every scroll or zoom of BG changes the
    // input. When that came just after Vico had stopped the animation of the transaction before, the
    // lines stayed where the animation stopped, part-way between the old and the new scale, while the
    // labels showed the new scale. If the next input was equal to the last finished one, Vico skipped
    // it as a repeat, and the lines stayed like that. Same as in SecondaryGraphCompose.
    val modelInput = BgModelInput(
        bgReadings, bucketedData, predictions, basalData, targetData, epsPoints, activityData, showActivity, chartConfig,
        minTimestamp, maxX, visibleTimeRange, treatmentData, predictionHeadroom
    )
    val latestModelInput by rememberUpdatedState(modelInput)
    LaunchedEffect(modelProducer) {
        snapshotFlow { latestModelInput }.collect { input ->
            submitBgModel(modelProducer, startAxisRangeProvider, activeSeriesState, treatmentLabelData, basalFillData, input)
        }
    }

    // Build lookup map for BUCKETED points: x-value -> BgDataPoint (for PointProvider)
    val bucketedLookup = remember(bucketedData, minTimestamp) {
        bucketedData.associateBy { timestampToX(it.timestamp, minTimestamp) }
    }

    val bucketedPointProvider = remember(bucketedLookup, lowColor, inRangeColor, highColor) {
        BucketedPointProvider(bucketedLookup, lowColor, inRangeColor, highColor)
    }

    // Time formatter and axis configuration
    val timeFormatter = rememberTimeFormatter(minTimestamp)
    val bottomAxisItemPlacer = rememberBottomAxisItemPlacer(minTimestamp)

    // =========================================================================
    // BG layer lines (layer 0)
    // =========================================================================

    val regularLine = remember(regularColor) {
        LineCartesianLayer.Line(
            fill = LineCartesianLayer.LineFill.single(Fill(Color.Transparent)),
            areaFill = null,
            pointProvider = LineCartesianLayer.PointProvider.single(
                LineCartesianLayer.Point(
                    component = ShapeComponent(
                        fill = Fill(Color.Transparent),
                        shape = CircleShape,
                        strokeFill = Fill(regularColor.copy(alpha = 0.3f)),
                        strokeThickness = 1.dp
                    ),
                    size = 6.dp
                )
            )
        )
    }

    val bucketedLine = remember(bucketedPointProvider) {
        LineCartesianLayer.Line(
            fill = LineCartesianLayer.LineFill.single(Fill(Color.Transparent)),
            areaFill = null,
            pointProvider = bucketedPointProvider
        )
    }

    val normalizerLine = remember { createNormalizerLine() }

    // Prediction lines - transparent connecting line with small filled circle points
    val iobPredLine = remember(iobPredColor) { createPredictionLine(iobPredColor) }
    val cobPredLine = remember(cobPredColor) { createPredictionLine(cobPredColor) }
    val aCobPredLine = remember(aCobPredColor) { createPredictionLine(aCobPredColor) }
    val uamPredLine = remember(uamPredColor) { createPredictionLine(uamPredColor) }
    val ztPredLine = remember(ztPredColor) { createPredictionLine(ztPredColor) }

    val activeSeries by activeSeriesState
    val bgLines = remember(activeSeries, regularLine, bucketedLine, iobPredLine, cobPredLine, aCobPredLine, uamPredLine, ztPredLine, normalizerLine) {
        buildList {
            if (SERIES_REGULAR in activeSeries) add(regularLine)
            if (SERIES_BUCKETED in activeSeries) add(bucketedLine)
            if (SERIES_PRED_IOB in activeSeries) add(iobPredLine)
            if (SERIES_PRED_COB in activeSeries) add(cobPredLine)
            if (SERIES_PRED_ACOB in activeSeries) add(aCobPredLine)
            if (SERIES_PRED_UAM in activeSeries) add(uamPredLine)
            if (SERIES_PRED_ZT in activeSeries) add(ztPredLine)
            add(normalizerLine)
        }
    }

    // =========================================================================
    // Basal layer lines (layer 0) — always 2 lines: [profileLine, actualLine]
    // =========================================================================

    // Profile basal: dashed line, no fill, step connector
    val profileBasalLine = remember(basalColor) {
        LineCartesianLayer.Line(
            fill = LineCartesianLayer.LineFill.single(Fill(basalColor)),
            stroke = LineCartesianLayer.LineStroke.Dashed(
                thickness = 1.dp,
                cap = StrokeCap.Round,
                dashLength = 1.dp,
                gapLength = 2.dp
            ),
            areaFill = null,
            interpolator = Square
        )
    }

    // The solid cyan line traces the *actual* rate. The dark/light areas are rendered
    // separately beneath it, so a temp rate no longer paints over every normal-basal period.
    val actualBasalLine = remember(basalColor) {
        LineCartesianLayer.Line(
            fill = LineCartesianLayer.LineFill.single(Fill(basalColor)),
            stroke = LineCartesianLayer.LineStroke.Continuous(thickness = 1.5.dp),
            areaFill = null,
            interpolator = Square
        )
    }

    val basalLines = remember(profileBasalLine, actualBasalLine) {
        listOf(profileBasalLine, actualBasalLine)
    }

    // =========================================================================
    // Target line (layer 2) — single line on start (BG) axis
    // =========================================================================

    val targetLine = remember(targetLineColor) {
        LineCartesianLayer.Line(
            fill = LineCartesianLayer.LineFill.single(Fill(targetLineColor)),
            stroke = LineCartesianLayer.LineStroke.Continuous(thickness = 1.dp),
            areaFill = null,
            interpolator = Square
        )
    }

    val targetLines = remember(targetLine) { listOf(targetLine) }

    // =========================================================================
    // EPS layer lines (layer 3) — profile icon points
    // =========================================================================

    val profileSwitchColor = AapsTheme.elementColors.profileSwitch
    val profilePainter = rememberVectorPainter(IcProfile)

    val epsLine = remember(profileSwitchColor, profilePainter) {
        LineCartesianLayer.Line(
            fill = LineCartesianLayer.LineFill.single(Fill(Color.Transparent)),
            areaFill = null,
            pointProvider = LineCartesianLayer.PointProvider.single(
                LineCartesianLayer.Point(
                    component = PainterComponent(profilePainter, tint = profileSwitchColor),
                    size = 16.dp
                )
            )
        )
    }

    val epsLines = remember(epsLine) { listOf(epsLine) }

    // =========================================================================
    // Activity layer lines (layer 4) — solid historical + dashed prediction
    // =========================================================================

    val activityHistLine = remember(activityColor) {
        LineCartesianLayer.Line(
            fill = LineCartesianLayer.LineFill.single(Fill(activityColor)),
            stroke = LineCartesianLayer.LineStroke.Continuous(thickness = 1.5.dp),
            areaFill = null
        )
    }

    val activityPredLine = remember(activityColor) {
        LineCartesianLayer.Line(
            fill = LineCartesianLayer.LineFill.single(Fill(activityColor)),
            stroke = LineCartesianLayer.LineStroke.Dashed(
                thickness = 1.5.dp,
                cap = StrokeCap.Round,
                dashLength = 4.dp,
                gapLength = 4.dp
            ),
            areaFill = null
        )
    }

    val activityLines = remember(activityHistLine, activityPredLine) {
        listOf(activityHistLine, activityPredLine)
    }

    // =========================================================================
    // Treatment marker lines (layer 5) — order must match block 6 in submitBgModel
    // =========================================================================

    val bgCheckPainter = rememberVectorPainter(IcBgCheck)

    val treatmentLines = remember(insulinColor, carbsColor, bgCheckColor, bgCheckPainter) {
        buildList {
            // Reintroduce small, precise timestamp markers at the glucose curve.
            // The diagonal numerical labels remain in the Decoration above/below the curve.
            for (tier in MarkerTier.entries) {
                add(createMarkerLine(insulinColor, ::invertedTriangleShape, tier.markerSize))
            }
            for (tier in MarkerTier.entries) {
                add(createMarkerLine(carbsColor, ::triangleBelowShape, tier.markerSize))
            }
            // Move SMBs from the IOB panel to a separate row in the BG chart, as in AAPS 3.x.
            // Keep three size tiers so each triangle has the same visual weight as before.
            add(createSmbMarkerLine(LEGACY_SMB_COLOR, 14.dp))
            add(createSmbMarkerLine(LEGACY_SMB_COLOR, 20.dp))
            add(createSmbMarkerLine(LEGACY_SMB_COLOR, 26.dp))
            add(
                LineCartesianLayer.Line(
                    fill = LineCartesianLayer.LineFill.single(Fill(Color.Transparent)),
                    areaFill = null,
                    pointProvider = LineCartesianLayer.PointProvider.single(
                        LineCartesianLayer.Point(
                            component = PainterComponent(bgCheckPainter, tint = bgCheckColor),
                            size = MARKER_SIZE_CALIBRATION
                        )
                    )
                )
            )
        }
    }

    // Separate basal axis: zero is at the bottom; the tallest basal step reaches 20% of BG height.
    val basalMaxY = remember(basalData.maxBasal) { basalAxisMax(basalData) }

    // =========================================================================
    // Decorations
    // =========================================================================

    val nowLineColor = MaterialTheme.colorScheme.onSurface
    val nowLine = rememberNowLine(minTimestamp, nowTimestamp, nowLineColor)

    // In-range belt — translucent band between lowMark and highMark on the BG axis
    val lowMark = chartConfig.lowMark
    val highMark = chartConfig.highMark
    val inRangeBox = remember(lowMark, highMark, inRangeColor) {
        InRangeBand(low = lowMark, high = highMark, color = inRangeColor.copy(alpha = 0.2f))
    }

    // Draw one readable value for every manual bolus/carbs entry on the BG graph.
    val treatmentLabelDecoration = remember(treatmentLabelData, insulinColor, carbsColor) {
        TreatmentAmountLabels(treatmentLabelData, insulinColor, carbsColor)
    }

    val inspectMarker = remember(inspect) { inspect?.let { SilentInspectMarker } }
    // Always called, so the composable calls do not depend on inspect
    val defaultMarkerController = CartesianMarkerController.rememberShowOnPress()
    val inspectLine = rememberInspectLine(inspect, dotOnReading = true)

    val clockChanges = rememberClockChangeDecoration(minTimestamp, maxTimestamp, bgReadings, showIcon = true)
    val decorations = remember(basalFillDecoration, inRangeBox, nowLine, clockChanges, treatmentLabelDecoration, inspectLine) {
        listOfNotNull(basalFillDecoration, inRangeBox, nowLine, clockChanges, treatmentLabelDecoration, inspectLine)
    }

    // =========================================================================
    // Range providers — hoisted out of rememberCartesianChart so keys are re-evaluated on recomposition
    // =========================================================================

    // startAxisRangeProvider (BG axis) is created once, further up, and mutated in place — see
    // MutableYRangeProvider and submitBgModel.
    val endAxisRangeProvider = remember(maxX, basalMaxY) {
        CartesianLayerRangeProvider.fixed(minX = 0.0, maxX = maxX, minY = 0.0, maxY = basalMaxY)
    }

    // =========================================================================
    // Chart — multi layer
    // =========================================================================

    CartesianChartHost(
        chart = rememberCartesianChart(
            // Layer 0: Basal (end axis, hidden; drawn behind glucose readings)
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(basalLines),
                rangeProvider = endAxisRangeProvider,
                verticalAxisPosition = Axis.Position.Vertical.End
            ),
            // Layer 1: BG (start axis, visible)
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(bgLines),
                rangeProvider = startAxisRangeProvider,
                verticalAxisPosition = Axis.Position.Vertical.Start
            ),
            // Layer 2: Target line (start axis — shares BG Y-axis range)
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(targetLines),
                rangeProvider = startAxisRangeProvider,
                verticalAxisPosition = Axis.Position.Vertical.Start
            ),
            // Layer 3: EPS (start axis — Y based on profile %, same range as BG layer)
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(epsLines),
                rangeProvider = startAxisRangeProvider,
                verticalAxisPosition = Axis.Position.Vertical.Start
            ),
            // Layer 4: Activity (start axis — shares BG Y-axis range, values normalized in submitBgModel)
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(activityLines),
                rangeProvider = startAxisRangeProvider,
                verticalAxisPosition = Axis.Position.Vertical.Start
            ),
            // Layer 5: Treatment markers (start axis — drawn last, see block 6)
            rememberLineCartesianLayer(
                lineProvider = LineCartesianLayer.LineProvider.series(treatmentLines),
                rangeProvider = startAxisRangeProvider,
                verticalAxisPosition = Axis.Position.Vertical.Start
            ),
            startAxis = VerticalAxis.rememberStart(
                itemPlacer = remember { NiceVerticalAxisItemPlacer() },
                label = rememberTextComponent(
                    style = TextStyle(color = MaterialTheme.colorScheme.onSurface),
                    minWidth = TextComponent.MinWidth.fixed(30.dp)
                ),
                guideline = LineComponent(fill = Fill(AapsTheme.generalColors.graphGrid))
            ),
            bottomAxis = HorizontalAxis.rememberBottom(
                valueFormatter = timeFormatter,
                itemPlacer = bottomAxisItemPlacer,
                label = rememberTextComponent(
                    style = TextStyle(color = MaterialTheme.colorScheme.onSurface)
                ),
                guideline = LineComponent(fill = Fill(AapsTheme.generalColors.graphGrid))
            ),
            decorations = decorations,
            getXStep = { _, _, _ -> 1.0 },
            marker = inspectMarker,
            markerVisibilityListener = inspect?.visibilityListener,
            markerController = inspect?.controller ?: defaultMarkerController
        ),
        modelProducer = modelProducer,
        modifier = modifier.fillMaxWidth(),
        scrollState = scrollState,
        zoomState = zoomState
    )
}

/** Everything the chart model of the BG graph is built from. Equal values give the same model. */
private data class BgModelInput(
    val bgReadings: List<BgDataPoint>,
    val bucketedData: List<BgDataPoint>,
    /** Empty when the predictions are not shown */
    val predictions: List<BgDataPoint>,
    val basalData: BasalGraphData,
    val targetData: TargetLineData,
    val epsPoints: List<EpsGraphPoint>,
    val activityData: ActivityGraphData,
    val showActivity: Boolean,
    val chartConfig: ChartConfig,
    val minTimestamp: Long,
    val maxX: Double,
    val visibleTimeRange: Pair<Long, Long>?,
    val treatmentData: TreatmentGraphData,
    /** How far a prediction may widen the top of the axis above the real data, in the units of the graph */
    val predictionHeadroom: Double
)

/**
 * Sets the BG axis for [input] on [startAxisRangeProvider] and sends the chart model built from
 * [input] to [modelProducer]. [activeSeries] gets the series of the BG layer that have data, so the
 * lines of that layer can match them.
 *
 * Outside the composable on purpose: it runs in a collector that lives as long as the graph, so a
 * value read from a composition would be the one of the first composition. Everything comes in
 * through the parameters.
 */
private suspend fun submitBgModel(
    modelProducer: CartesianChartModelProducer,
    startAxisRangeProvider: MutableYRangeProvider,
    activeSeries: MutableState<List<String>>,
    treatmentLabelData: TreatmentLabelData,
    basalFillData: BasalFillData,
    input: BgModelInput
) {
    val minTimestamp = input.minTimestamp
    val chartConfig = input.chartConfig
    val visibleTimeRange = input.visibleTimeRange
    val activityData = input.activityData
    val treatmentData = input.treatmentData

    // maxBgY/minBgY clamped against highMark/lowMark (same as legacy GraphData.maxY logic) —
    // used only for the EPS baseline, NOT the axis range itself (see below for that — windowed,
    // unlike these full-range values).
    val allBgValues = (input.bgReadings + input.bucketedData).map { it.value }
    val maxBgY = if (allBgValues.isNotEmpty()) maxOf(allBgValues.max(), chartConfig.highMark) else chartConfig.highMark
    val minBgY = if (allBgValues.isNotEmpty()) minOf(allBgValues.min(), chartConfig.lowMark) else chartConfig.lowMark

    // V3-style glucose scale: the visible window still determines the upper bound, but its
    // lower bound stays at zero so basal has the space below the glucose trace it had in V3.
    // The basal layer has its OWN hidden 0-based axis, and remains 20% of the graph height.
    // niceScale(...) continues to round the upper bound for readable glucose-axis labels.
    // Mutate the stable provider in place (see MutableYRangeProvider) — Vico picks
    // up the new values when it processes the transaction submitted below, without ever
    // recreating BG's chart object.
    // Includes predictions (when shown) — otherwise scrolling into a region with only future
    // prediction data (no real BG readings) makes the windowed set empty, falling back to the
    // full unwindowed history's max instead of the actually-visible prediction values.
    fun inWindow(timestamp: Long) = visibleTimeRange == null || timestamp in visibleTimeRange.first..visibleTimeRange.second
    // A measured value (calibration, BG check) is drawn at its own glucose value and can sit
    // well off the curve, so it widens the axis like a reading — otherwise it would be clamped
    // to the edge and lie about what the meter said.
    val measuredPoints = measuredGlucosePoints(treatmentData.calibrations, treatmentData.therapyEvents)
    // Real values and predicted ones apart: a prediction may pull the top of the axis only so
    // far above the real data, see bgAxisTop. The window fallback is decided for both together.
    val realPoints = (input.bgReadings + input.bucketedData).map { it.timestamp to it.value } + measuredPoints
    val predictionPoints = input.predictions.map { it.timestamp to it.value }
    val windowHasData = (realPoints + predictionPoints).any { inWindow(it.first) }
    fun List<Pair<Long, Double>>.axisValues() = if (windowHasData) filter { inWindow(it.first) }.map { it.second } else map { it.second }
    val realValues = realPoints.axisValues()
    val predictionValues = predictionPoints.axisValues()
    val dataMax = bgAxisTop(realValues.maxOrNull(), predictionValues.maxOrNull(), chartConfig.highMark, input.predictionHeadroom)
    val niceBgScale = niceScale(0.0, dataMax)
    startAxisRangeProvider.maxX = input.maxX
    startAxisRangeProvider.minY = niceBgScale.min
    startAxisRangeProvider.maxY = niceBgScale.max

    // Activity overlay: zero anchored on the low mark (bottom edge of the green in-range belt),
    // scaled from the visible window like every other curve. The BG axis above is never changed
    // to fit it — the activity is fitted into the room the BG axis already leaves on each side
    // of the low mark. Prediction points count too, same reason as for the BG values above.
    val windowedActivity = (activityData.activity + activityData.activityPrediction)
        .filter { inWindow(it.timestamp) }
        .map { it.value }
        .ifEmpty { (activityData.activity + activityData.activityPrediction).map { it.value } }
    val activityScale = activityOverlayScale(
        activityMin = windowedActivity.minOrNull() ?: 0.0,
        activityMax = windowedActivity.maxOrNull() ?: 0.0,
        zeroLevel = chartConfig.lowMark,
        roomAbove = niceBgScale.max - chartConfig.lowMark,
        roomBelow = chartConfig.lowMark - niceBgScale.min
    )

    // Treatment markers: heights come from the curve itself, so they are rebuilt with the axis
    val axisSpan = niceBgScale.max - niceBgScale.min
    val curveReadings = input.bucketedData.ifEmpty { input.bgReadings }
    val markers = treatmentMarkers(
        boluses = treatmentData.boluses,
        carbs = treatmentData.carbs,
        calibrations = treatmentData.calibrations,
        therapyEvents = treatmentData.therapyEvents,
        readings = curveReadings,
        minTimestamp = minTimestamp,
        minX = 0.0,
        maxX = input.maxX,
        minY = niceBgScale.min,
        maxY = niceBgScale.max,
        // The markers sit on the reading itself; the space to it is in the shapes, see MARKER_TIP_GAP
        gap = 0.0,
        fallbackY = niceBgScale.min + axisSpan * MARKER_FALLBACK_FRACTION
    )

    // Use the same SMB timestamps and size tiers as the former IOB markers. The Y coordinate
    // is purely a BG-chart display row: it does not represent a glucose or insulin value.
    val smbOverlays = processIobOverlays(treatmentData, minTimestamp, 0.0, input.maxX)
    val smbDisplayY = niceBgScale.min + axisSpan * SMB_BG_HEIGHT_FRACTION

    // Keep the label data alongside the chart model. No treatment timestamps or doses change.
    treatmentLabelData.markers = markers
    treatmentLabelData.notes = treatmentData.therapyEvents.mapNotNull { event ->
        val text = event.inlineNote ?: return@mapNotNull null
        val x = timestampToX(event.timestamp, minTimestamp)
        if (x < 0.0 || x > input.maxX) return@mapNotNull null
        // A note has no glucose value of its own. In a sensor gap draw its text near the low band.
        val y = interpolatedBgAt(event.timestamp, curveReadings) ?: chartConfig.lowMark
        GraphNoteLabel(x, y, text)
    }
    // Colour basal intervals based on the displayed delivered rate vs scheduled profile.
    // This is presentation-only; no insulin calculation or basal data is altered.
    basalFillData.snapshot = BasalFillSnapshot(
        segments = basalFillSegments(input.basalData, minTimestamp),
        maxRateOnAxis = basalAxisMax(input.basalData)
    )

    // Note: do NOT early-return when there are no BG points. With a clean DB the chart must
    // still build its frame (axes, now-line, in-range belt) via the normalizer + dummy layers,
    // matching the COB graph. The per-layer logic below already handles empty series.

    modelProducer.runTransaction {
        // Block 1 → Basal layer (layer 0, end axis)
        lineModel {
            if (input.basalData.profileBasal.size >= 2) {
                val pts = input.basalData.profileBasal
                    .map { timestampToX(it.timestamp, minTimestamp) to it.value }
                    .sortedBy { it.first }
                series(x = pts.map { it.first }, y = pts.map { it.second })
            } else {
                // Dummy series - invisible at y=0
                series(x = listOf(0.0, 1.0), y = listOf(0.0, 0.0))
            }

            if (input.basalData.actualBasal.size >= 2) {
                val pts = input.basalData.actualBasal
                    .map { timestampToX(it.timestamp, minTimestamp) to it.value }
                    .sortedBy { it.first }
                series(x = pts.map { it.first }, y = pts.map { it.second })
            } else {
                // Dummy series - invisible at y=0
                series(x = listOf(0.0, 1.0), y = listOf(0.0, 0.0))
            }
        }

        // Block 2 → BG layer (layer 1, start axis)
        lineModel {
            val withData = mutableListOf<String>()

            if (input.bgReadings.isNotEmpty()) {
                val dataPoints = input.bgReadings
                    .map { timestampToX(it.timestamp, minTimestamp) to it.value }
                    .sortedBy { it.first }
                series(x = dataPoints.map { it.first }, y = dataPoints.map { it.second })
                withData.add(SERIES_REGULAR)
            }

            if (input.bucketedData.isNotEmpty()) {
                val dataPoints = input.bucketedData
                    .map { timestampToX(it.timestamp, minTimestamp) to it.value }
                    .sortedBy { it.first }
                series(x = dataPoints.map { it.first }, y = dataPoints.map { it.second })
                withData.add(SERIES_BUCKETED)
            }

            // Prediction series - each type as a separate line
            for ((predSeries, type) in PREDICTION_SERIES) {
                val predPoints = input.predictions.filter { it.type == type }
                if (predPoints.isNotEmpty()) {
                    val dataPoints = predPoints
                        .map { timestampToX(it.timestamp, minTimestamp) to it.value }
                        .sortedBy { it.first }
                    series(x = dataPoints.map { it.first }, y = dataPoints.map { it.second })
                    withData.add(predSeries)
                }
            }

            // Normalizer series
            series(x = normalizerX(input.maxX), y = NORMALIZER_Y)

            activeSeries.value = withData.toList()
        }

        // Block 3 → Target line layer (layer 2, start axis)
        lineModel {
            if (input.targetData.targets.size >= 2) {
                val pts = input.targetData.targets
                    .map { timestampToX(it.timestamp, minTimestamp) to it.value }
                    .sortedBy { it.first }
                series(x = pts.map { it.first }, y = pts.map { it.second })
            } else {
                // Dummy series - invisible at y=0
                series(x = listOf(0.0, 1.0), y = listOf(0.0, 0.0))
            }
        }

        // Block 4 → EPS layer (layer 3, start axis — Y based on profile %, scaled into BG coordinate space)
        // Same principle as legacy (originalPercentage/100 * baseline); baseline = 75% of the BG axis
        // height. Anchored at minBgY (not 0) — since the axis floor is no longer fixed at 0,
        // a 0%-profile point must sit at the axis' actual bottom, not fall below it and disappear.
        lineModel {
            if (input.epsPoints.isNotEmpty()) {
                val epsBaseline = (maxBgY - minBgY) * 0.75
                val pts = input.epsPoints
                    .map { eps -> timestampToX(eps.timestamp, minTimestamp) to (minBgY + eps.originalPercentage / 100.0 * epsBaseline) }
                    .sortedBy { it.first }
                series(x = pts.map { it.first }, y = pts.map { it.second })
            } else {
                // Dummy series - invisible at y=0
                series(x = listOf(0.0, 1.0), y = listOf(0.0, 0.0))
            }
        }

        // Block 5 → Activity layer (layer 4, start axis — Y-values mapped into BG coordinate space)
        // Zero activity is drawn at the low mark, the bottom edge of the green in-range belt:
        // a natural horizontal reference, with the room between it and the BG axis floor left
        // for the rare negative excursion. Scale comes from the visible window only — see
        // activityOverlayScale and activityScale above.
        lineModel {
            if (!input.showActivity || activityScale.scale <= 0.0 || activityData.activity.size < 2) {
                // Activity disabled or no data — emit dummy series (history + prediction)
                series(x = listOf(0.0, 1.0), y = listOf(0.0, 0.0))
                series(x = listOf(0.0, 1.0), y = listOf(0.0, 0.0))
                return@lineModel
            }

            val pts = activityData.activity
                .map { timestampToX(it.timestamp, minTimestamp) to activityScale.map(it.value) }
                .sortedBy { it.first }
            series(x = pts.map { it.first }, y = pts.map { it.second })

            if (activityData.activityPrediction.size >= 2) {
                val predPts = activityData.activityPrediction
                    .map { timestampToX(it.timestamp, minTimestamp) to activityScale.map(it.value) }
                    .sortedBy { it.first }
                series(x = predPts.map { it.first }, y = predPts.map { it.second })
            } else {
                series(x = listOf(0.0, 1.0), y = listOf(0.0, 0.0))
            }
        }

        // Block 6 → Treatment markers (layer 5, start axis — drawn at the glucose value of the
        // moment they happened, see TreatmentMarkers.kt). Insulin points down at the reading from
        // above and carbs point up at it from below, so a meal entered with its bolus is one marker
        // with both tips on the curve; a measured value sits on its own value.
        // Drawn last on purpose: a carbs marker reaches into the curve, and under the BG layer it
        // was covered by the reading dots and the profile icon. It does cover the one reading
        // it sits on.
        // Fixed series order, always all 10: insulin small/medium/large, carbs small/medium/large,
        // SMB small/medium/large, measured glucose. An empty slot gets a clipped dummy, so the line list below is a
        // plain fixed list instead of something that has to be matched to the data.
        lineModel {
            fun markerSeries(markersOfTier: List<TreatmentMarker>) {
                if (markersOfTier.isEmpty()) series(x = listOf(0.0, 1.0), y = MARKER_EMPTY_Y)
                else series(x = markersOfTier.map { it.x }, y = markersOfTier.map { it.y })
            }
            for (tier in MarkerTier.entries) markerSeries(markers.insulin.filter { it.tier == tier })
            for (tier in MarkerTier.entries) markerSeries(markers.carbs.filter { it.tier == tier })
            fun smbSeries(points: List<Pair<Double, Double>>) {
                if (points.isEmpty()) series(x = listOf(0.0, 1.0), y = MARKER_EMPTY_Y)
                else series(x = points.map { it.first }, y = List(points.size) { smbDisplayY })
            }
            smbSeries(smbOverlays.smallSmbs)
            smbSeries(smbOverlays.mediumSmbs)
            smbSeries(smbOverlays.largeSmbs)
            val measured = markers.calibrations
            if (measured.isEmpty()) series(x = listOf(0.0, 1.0), y = MARKER_EMPTY_Y)
            else series(x = measured.map { it.first }, y = measured.map { it.second })
        }

        // Forces Vico to reprocess this transaction even when the series data above is
        // identical to last time (see BG_VISIBLE_RANGE_KEY doc) — otherwise scrolling/zooming
        // would re-submit the same partials and get silently skipped, never picking up the
        // updated startAxisRangeProvider.
        extras { it[BG_VISIBLE_RANGE_KEY] = visibleTimeRange?.first to visibleTimeRange?.second }
    }
}

/** A single constant-rate interval on the BG graph's shared time axis, in minutes. */
private data class BasalFillSegment(val startX: Double, val endX: Double, val rate: Double, val isTemp: Boolean)

private data class BasalFillSnapshot(val segments: List<BasalFillSegment>, val maxRateOnAxis: Double)

/** Stable display data; updated with the Vico model so scrolling never remounts the chart. */
private class BasalFillData {
    @Volatile var snapshot: BasalFillSnapshot = BasalFillSnapshot(emptyList(), 1.0)
}

/**
 * AAPS stores scheduled and actual basal as sparse step series (one entry per rate change).
 * Split the timeline at every change in EITHER series, then compare their effective values.
 * When they match the delivered-area is dark blue; when different it is light blue.
 * Note: if a temporary basal happens to equal the profile rate, these two value-only
 * series cannot distinguish it from an ordinary basal interval.
 */
private fun basalFillSegments(data: BasalGraphData, minTimestamp: Long): List<BasalFillSegment> {
    val scheduled = data.profileBasal.sortedBy { it.timestamp }
    val delivered = data.actualBasal.sortedBy { it.timestamp }
    if (scheduled.size < 2 || delivered.size < 2) return emptyList()

    val from = maxOf(scheduled.first().timestamp, delivered.first().timestamp)
    val to = minOf(scheduled.last().timestamp, delivered.last().timestamp)
    if (to <= from) return emptyList()

    val boundaries = (listOf(from, to) +
        scheduled.map { it.timestamp }.filter { it > from && it < to } +
        delivered.map { it.timestamp }.filter { it > from && it < to })
        .distinct().sorted()

    var s = 0
    var d = 0
    return buildList {
        for (i in 0 until boundaries.lastIndex) {
            val start = boundaries[i]
            val end = boundaries[i + 1]
            while (s + 1 < scheduled.size && scheduled[s + 1].timestamp <= start) s++
            while (d + 1 < delivered.size && delivered[d + 1].timestamp <= start) d++
            val actualRate = delivered[d].value
            if (end <= start || actualRate <= 0.0) continue
            val profileRate = scheduled[s].value
            add(BasalFillSegment(
                startX = timestampToX(start, minTimestamp),
                endX = timestampToX(end, minTimestamp),
                rate = actualRate,
                isTemp = kotlin.math.abs(actualRate - profileRate) > 0.0001
            ))
        }
    }
}

/**
 * Underlay dark/bright blue basal rate blocks, aligned to the BG chart's existing
 * horizontal transformation. Vico draws the cyan actual-rate and dotted profile-rate
 * outlines over these areas; the BG points, predictions and treatments draw as before.
 */
private class BaseAndTempBasalFill(private val data: BasalFillData) : Decoration {
    override fun drawUnderLayers(context: CartesianDrawingContext) {
        with(context) {
            val current = data.snapshot
            if (current.segments.isEmpty() || current.maxRateOnAxis <= 0.0 || ranges.xStep == 0.0) return
            val plotLeft = layerBounds.left
            val plotRight = layerBounds.right
            val plotTop = layerBounds.top
            val plotBottom = layerBounds.bottom
            val plotHeight = layerBounds.height
            val xOrigin = plotLeft + layerDimensions.startPadding - scroll
            val xScale = layerDimensions.xSpacing / ranges.xStep.toFloat()

            with(mutableDrawScope) {
                current.segments.forEach { segment ->
                    val rawLeft = xOrigin + xScale * (segment.startX - ranges.minX).toFloat()
                    val rawRight = xOrigin + xScale * (segment.endX - ranges.minX).toFloat()
                    if (rawRight <= plotLeft || rawLeft >= plotRight) return@forEach
                    val left = rawLeft.coerceIn(plotLeft, plotRight)
                    val right = rawRight.coerceIn(plotLeft, plotRight)
                    val top = (plotBottom - (segment.rate / current.maxRateOnAxis).toFloat() * plotHeight)
                        .coerceIn(plotTop, plotBottom)
                    if (right <= left || top >= plotBottom) return@forEach
                    drawRect(
                        color = if (segment.isTemp) TEMP_BASAL_FILL else PROFILE_BASAL_FILL,
                        topLeft = Offset(left, top),
                        size = Size(right - left, plotBottom - top)
                    )
                }
            }
        }
    }
}

/**
 * A line that draws no line at all, only a marker in [color] at every point. Used for the
 * treatment markers on the BG graph, one line per size.
 *
 * The point box is [size] grown by [MARKER_TIP_GAP] on both sides, and [shapeOf] gets the gap as
 * a share of that box, so the triangle keeps the proportions of [size] and its tip stops
 * [MARKER_TIP_GAP] away from the reading at the box centre.
 */
private fun createMarkerLine(color: Color, shapeOf: (tipInset: Float) -> Shape, size: Dp): LineCartesianLayer.Line {
    val boxSize = size + MARKER_TIP_GAP * 2
    val shape = shapeOf(MARKER_TIP_GAP / boxSize)
    return LineCartesianLayer.Line(
        fill = LineCartesianLayer.LineFill.single(Fill(Color.Transparent)),
        areaFill = null,
        pointProvider = LineCartesianLayer.PointProvider.single(
            LineCartesianLayer.Point(component = ShapeComponent(fill = Fill(color), shape = shape), size = boxSize)
        )
    )
}

/** A small upright triangle for an SMB: matching the original marker's colour and size. */
private fun createSmbMarkerLine(color: Color, size: Dp): LineCartesianLayer.Line =
    LineCartesianLayer.Line(
        fill = LineCartesianLayer.LineFill.single(Fill(Color.Transparent)),
        areaFill = null,
        pointProvider = LineCartesianLayer.PointProvider.single(
            LineCartesianLayer.Point(
                component = ShapeComponent(fill = Fill(color), shape = TriangleShape),
                size = size
            )
        )
    )

private data class GraphNoteLabel(val x: Double, val y: Double, val text: String)

/** A stable holder avoids reconstructing the interactive Vico chart during scrolling. */
private class TreatmentLabelData {
    @Volatile var markers: TreatmentMarkers = TreatmentMarkers(emptyList(), emptyList(), emptyList())
    @Volatile var notes: List<GraphNoteLabel> = emptyList()
}

/** Rotate treatment amounts upwards from left to right, like the older AAPS BG graph. */
private const val TREATMENT_LABEL_ANGLE = -45f
/** Vertical clearance from the treatment anchor to each rotated label's nearest edge. */
private val BOLUS_LABEL_CLEARANCE = 12.dp
private val CARBS_LABEL_CLEARANCE = 18.dp
private val TREATMENT_LABEL_EDGE = 3.dp

/**
 * One amount per treatment, above the BG curve for boluses and below it for carbs.
 * The original time/scroll transform is unchanged, preserving synchronized dragging and zoom.
 */
private class TreatmentAmountLabels(
    private val data: TreatmentLabelData,
    insulinColor: Color,
    carbsColor: Color
) : Decoration {
    private val insulinText = TextComponent(
        textStyle = TextStyle(color = insulinColor, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    )
    private val carbsText = TextComponent(
        textStyle = TextStyle(color = carbsColor, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    )

    private val noteText = TextComponent(
        textStyle = TextStyle(color = Color(0xFF808080), fontSize = 12.sp, fontWeight = FontWeight.Bold),
        lineCount = 1
    )

    override fun drawOverLayers(context: CartesianDrawingContext) {
        with(context) {
            if (ranges.xStep == 0.0) return
            val yRange = ranges.getYRange(Axis.Position.Vertical.Start)
            if (yRange.length <= 0.0) return

            fun drawLabel(marker: TreatmentMarker, insulin: Boolean) {
                val x = layerBounds.left + layerDimensions.startPadding +
                    layerDimensions.xSpacing * ((marker.x - ranges.minX) / ranges.xStep).toFloat() - scroll
                val y = layerBounds.bottom -
                    ((marker.y - yRange.minY) / yRange.length).toFloat() * layerBounds.height
                val component = if (insulin) insulinText else carbsText
                // Round floating-point amounts to readable treatment precision; no dose is changed.
                val rounded = if (insulin) round(marker.amount * 100.0) / 100.0
                    else round(marker.amount * 10.0) / 10.0
                val amountText = rounded.toString().removeSuffix(".0")
                val text = if (insulin) amountText else "${amountText}g"
                val bounds = component.getBounds(
                    context = context,
                    text = text,
                    rotationDegrees = TREATMENT_LABEL_ANGLE,
                    pad = false
                )
                val edge = TREATMENT_LABEL_EDGE.pixels
                // Don't show half a number cut off by a graph edge during scrolling.
                if (x - bounds.width / 2f < layerBounds.left + edge ||
                    x + bounds.width / 2f > layerBounds.right - edge) return

                // Draw around the label's *centre*, not its top/bottom anchor. With rotated
                // text, edge alignment can make the glyphs straddle the glucose trace even
                // when the nominal anchor is offset above or below it.
                val halfHeight = bounds.height / 2f
                val minCenterY = layerBounds.top + halfHeight + edge
                val maxCenterY = layerBounds.bottom - halfHeight - edge
                if (minCenterY > maxCenterY) return // Graph too short for this label.

                val clearance = (if (insulin) BOLUS_LABEL_CLEARANCE else CARBS_LABEL_CLEARANCE).pixels
                val desiredCenterY = if (insulin) {
                    y - halfHeight - clearance
                } else {
                    y + halfHeight + clearance
                }
                val labelCenterY = desiredCenterY.coerceIn(minCenterY, maxCenterY)
                component.draw(
                    context = context,
                    text = text,
                    x = x,
                    y = labelCenterY,
                    horizontalPosition = Position.Horizontal.Center,
                    verticalPosition = Position.Vertical.Center,
                    rotationDegrees = TREATMENT_LABEL_ANGLE
                )
            }
            data.markers.insulin.forEach { drawLabel(it, true) }
            data.markers.carbs.forEach { drawLabel(it, false) }

            data.notes.forEach { note ->
                val x = layerBounds.left + layerDimensions.startPadding +
                    layerDimensions.xSpacing * ((note.x - ranges.minX) / ranges.xStep).toFloat() - scroll
                val y = layerBounds.bottom -
                    ((note.y - yRange.minY) / yRange.length).toFloat() * layerBounds.height
                val edge = TREATMENT_LABEL_EDGE.pixels
                val startX = x + edge
                val right = layerBounds.right - edge
                val top = layerBounds.top + edge
                val bottom = layerBounds.bottom - edge
                val availableWidth = (right - startX).toInt()
                if (x < layerBounds.left || availableWidth < 24.dp.pixels || bottom <= top) return@forEach
                val bounds = noteText.getBounds(
                    context = context,
                    text = note.text,
                    maxWidth = availableWidth,
                    maxHeight = (bottom - top).toInt().coerceAtLeast(1),
                    rotationDegrees = TREATMENT_LABEL_ANGLE,
                    pad = false
                )
                if (bounds.width > availableWidth || bounds.height > bottom - top) return@forEach
                val bottomY = (y - edge).coerceIn(top + bounds.height, bottom)
                noteText.draw(
                    context = context,
                    text = note.text,
                    x = startX + bounds.width / 2f,
                    y = bottomY - bounds.height / 2f,
                    horizontalPosition = Position.Horizontal.Center,
                    verticalPosition = Position.Vertical.Center,
                    maxWidth = availableWidth,
                    maxHeight = (bottom - top).toInt().coerceAtLeast(1),
                    rotationDegrees = TREATMENT_LABEL_ANGLE
                )
            }
        }
    }
}

/**
 * The in-range belt between [low] and [high] on the BG axis, drawn under the layers. Vico's
 * `HorizontalBox` draws over them, and its translucent green then tinted every reading and marker
 * inside the belt, so a bolus looked one colour in range and another out of it.
 */
private data class InRangeBand(private val low: Double, private val high: Double, private val color: Color) : Decoration {

    override fun drawUnderLayers(context: CartesianDrawingContext) {
        with(context) {
            val yRange = ranges.getYRange(Axis.Position.Vertical.Start)
            if (yRange.length == 0.0) return
            fun canvasY(value: Double): Float =
                (layerBounds.bottom - ((value - yRange.minY) / yRange.length).toFloat() * layerBounds.height)
                    .coerceIn(layerBounds.top, layerBounds.bottom)
            val top = canvasY(high)
            val bottom = canvasY(low)
            if (bottom <= top) return
            with(mutableDrawScope) {
                drawRect(
                    color = this@InRangeBand.color,
                    topLeft = Offset(layerBounds.left, top),
                    size = Size(layerBounds.width, bottom - top)
                )
            }
        }
    }
}
