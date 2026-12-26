package ovh.plrapps.mapcompose.core

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.io.Source
import kotlinx.io.buffered
import ovh.plrapps.mapcompose.utils.IODispatcher
import kotlin.concurrent.Volatile
import kotlin.math.pow


/**
 * The engine of MapCompose. The view-model uses two channels to communicate with the [TileCollector]:
 * * one to send [TileSpec]s (a [SendChannel])
 * * one to receive [TileSpec]s (a [ReceiveChannel])
 *
 * The [TileCollector] encapsulates all the complexity that transforms a [TileSpec] into a [Tile].
 * ```
 *                                              _____________________________________________________________________
 *                                             |                           TileCollector             ____________    |
 *                                  tiles      |                                                    |  ________  |   |
 *              ---------------- [*********] <----------------------------------------------------- | | worker | |   |
 *             |                               |                                                    |  --------  |   |
 *             ↓                               |                                                    |  ________  |   |
 *  _____________________                      |                                   tileSpecs        | | worker | |   |
 * | TileCanvasViewModel |                     |    _____________________  <---- [**********] <---- |  --------  |   |
 *  ---------------------  ----> [*********] ----> | tileCollectorKernel |                          |  ________  |   |
 *                                tileSpecs    |    ---------------------  ----> [**********] ----> | | worker | |   |
 *                                             |                                   tileSpecs        |  --------  |   |
 *                                             |                                                    |____________|   |
 *                                             |                                                      worker pool    |
 *                                             |                                                                     |
 *                                              ---------------------------------------------------------------------
 * ```
 * This architecture is an example of Communicating Sequential Processes (CSP).
 *
 * @since 22/06/19
 */
internal class TileCollector(
    private val workerCount: Int,
    private val optimizeForLowEndDevices: Boolean,
    private val tileSize: Int
) {
    @Volatile
    var isIdle: Boolean = true

    /**
     * Sets up the tile collector machinery. The architecture is inspired from
     * [Kotlin Conf 2018](https://www.youtube.com/watch?v=a3agLJQ6vt8).
     * It support back-pressure, and avoids deadlock in CSP taking into account recommendations of
     * this [article](https://medium.com/@elizarov/deadlocks-in-non-hierarchical-csp-e5910d137cc),
     * which is from the same author.
     *
     * @param [tileSpecs] channel of [TileSpec], which capacity should be [Channel.RENDEZVOUS].
     * @param [tilesOutput] channel of [Tile], which should be set as [Channel.RENDEZVOUS].
     */
    suspend fun collectTiles(
        tileSpecs: ReceiveChannel<TileSpec>,
        tilesOutput: SendChannel<Tile>,
        layers: List<Layer>
    ) = coroutineScope {
        val tilesToDownload = Channel<TileSpec>(capacity = Channel.RENDEZVOUS)
        val tilesDownloadedFromWorker = Channel<TileSpec>(capacity = 1)

        repeat(workerCount) {
            worker(
                tilesToDownload,
                tilesDownloadedFromWorker,
                tilesOutput,
                layers
            )
        }
        tileCollectorKernel(tileSpecs, tilesToDownload, tilesDownloadedFromWorker)
    }

    private fun CoroutineScope.worker(
        tilesToDownload: ReceiveChannel<TileSpec>,
        tilesDownloaded: SendChannel<TileSpec>,
        tilesOutput: SendChannel<Tile>,
        layers: List<Layer>,
    ) = launch(workerDispatcher) {

        val layerIds = layers.map { it.id }
        /* Use lazy, to ensure that we create Paint object **after** compose has started */
        val paint by lazy(LazyThreadSafetyMode.NONE) { Paint() }
        val workerData = makeWorkerData()

        for (spec in tilesToDownload) {
            if (layers.isEmpty()) {
                tilesDownloaded.send(spec)
                continue
            }

            val subSamplingRatio = 2.0.pow(spec.subSample).toInt()
            val bitmapForLayers = layers.map { layer ->
                async {
                    val source = layer.tileStreamProvider.getTileStream(spec.row, spec.col, spec.zoom)
                    BitmapForLayer(source?.buffered(), layer)
                }
            }.awaitAll()

            try {
                val firstLayerImage = bitmapForLayers.firstOrNull()?.source?.decodeFirstLayer(
                    hasLayers = layers.size > 1,
                    optimizeForLowEndDevices = optimizeForLowEndDevices,
                    subSamplingRatio = subSamplingRatio,
                    workerData = workerData
                ) ?: run {
                    tilesDownloaded.send(spec)
                    /* When the decoding failed or if there's nothing to decode, then send back the
                     * Tile just as in normal processing, so that the actor which submits tiles specs
                     * to the collector knows that this tile has been processed and does not
                     * immediately re-sends the same spec. */
                    tilesOutput.send(
                        Tile(
                            spec.zoom,
                            spec.row,
                            spec.col,
                            spec.subSample,
                            layerIds,
                            layers.map { it.alpha }
                        )
                    )
                    null
                } ?: continue // If the decoding of the first layer failed, skip the rest

                val resultImage = if (layers.size > 1) {
                    val canvas = Canvas(firstLayerImage)

                    var previousLayer: ImageBitmap? = null
                    for (result in bitmapForLayers.drop(1)) {
                        paint.alpha = result.layer.alpha
                        if (result.source == null) continue
                        previousLayer = result.source.decodeOverlay(
                            previousLayer = previousLayer,
                            tileSize = tileSize,
                            optimizeForLowEndDevices = optimizeForLowEndDevices,
                            subSamplingRatio = subSamplingRatio,
                            workerData = workerData
                        ) ?: continue
                        canvas.drawImage(
                            image = previousLayer,
                            topLeftOffset = Offset.Zero,
                            paint = paint
                        )
                    }

                    processFinalImage(firstLayerImage, previousLayer)
                } else firstLayerImage

                val tile = Tile(
                    spec.zoom,
                    spec.row,
                    spec.col,
                    spec.subSample,
                    layerIds,
                    layers.map { it.alpha }
                ).apply {
                    this.bitmap = resultImage
                }
                tilesOutput.send(tile)
                tilesDownloaded.send(spec)
            } finally {
                /* The collector owns the sources it obtained from the TileStreamProvider, so it
                 * closes them on every exit path - including the `continue` above, and cancellation
                 * at either `send`. A source left open holds a file descriptor until the GC
                 * finalizes it. */
                for (bitmapForLayer in bitmapForLayers) {
                    runCatching { bitmapForLayer.source?.close() }
                }
            }
        }
    }

    private fun CoroutineScope.tileCollectorKernel(
        tileSpecs: ReceiveChannel<TileSpec>,
        tilesToDownload: SendChannel<TileSpec>,
        tilesDownloadedFromWorker: ReceiveChannel<TileSpec>,
    ) = launch(Dispatchers.Default) {

        val specsBeingProcessed = mutableListOf<TileSpec>()

        while (true) {
            select<Unit> {
                tilesDownloadedFromWorker.onReceive {
                    specsBeingProcessed.remove(it)
                    isIdle = specsBeingProcessed.isEmpty()
                }
                tileSpecs.onReceive {
                    if (it !in specsBeingProcessed) {
                        /* Add it to the list of specs being processed */
                        specsBeingProcessed.add(it)
                        isIdle = false

                        /* Now download the tile */
                        tilesToDownload.send(it)
                    }
                }
            }
        }
    }

    private val workerDispatcher = IODispatcher.limitedParallelism(workerCount, "tileCollector")
}

internal expect fun makeWorkerData(): WorkerData
internal expect class WorkerData

internal expect fun Source.decodeFirstLayer(
    hasLayers: Boolean,
    optimizeForLowEndDevices: Boolean,
    subSamplingRatio: Int,
    workerData: WorkerData
): ImageBitmap?

internal expect fun Source.decodeOverlay(
    previousLayer: ImageBitmap?,
    tileSize: Int,
    optimizeForLowEndDevices: Boolean,
    subSamplingRatio: Int,
    workerData: WorkerData
): ImageBitmap?

internal expect fun processFinalImage(
    currentImage: ImageBitmap,
    previousLayer: ImageBitmap?
): ImageBitmap

private class BitmapForLayer(val source: Source?, val layer: Layer)
