package ovh.plrapps.mapcompose.core

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Test the processing of tiles with several layers, and that overlay bitmaps are closed once drawn.
 */
class TileCollectorLayersTest {
    private val tileSize = 16
    private val invalidTile = byteArrayOf(1, 2, 3, 4)

    @OptIn(InternalComposeUiApi::class)
    @BeforeTest
    fun setup() {
        registerSkikoComposeImplementation()
    }

    @Test
    fun overlaysAreDrawnEvenWhenOneFailsToDecode() = runTest {
        val left = makePng(Color.Green, right = tileSize / 2)
        val bottom = makePng(Color.Blue, top = tileSize / 2)

        /* The failing overlay comes first, between two valid ones, then last */
        val overlaysList = listOf(
            listOf(invalidTile, left, bottom),
            listOf(left, invalidTile, bottom),
            listOf(left, null, bottom),
            listOf(left, bottom, invalidTile),
        )
        for (overlays in overlaysList) {
            val pixels = assertNotNull(collectTile(listOf(makePng(Color.Red)) + overlays)).toPixelMap()
            val last = tileSize - 1
            assertEquals(Color.Green, pixels[0, 0])
            assertEquals(Color.Red, pixels[last, 0])
            assertEquals(Color.Blue, pixels[0, last])
            assertEquals(Color.Blue, pixels[last, last])
        }
    }

    @Test
    fun previousOverlayIsClosed() {
        val first = assertNotNull(decodeOverlay(makePng(Color.Green), null))
        val second = assertNotNull(decodeOverlay(makePng(Color.Blue), first))
        assertTrue(first.asSkiaBitmap().isClosed)
        assertFalse(second.asSkiaBitmap().isClosed)

        /* The previous overlay should be closed even when the decoding fails */
        assertNull(decodeOverlay(invalidTile, second))
        assertTrue(second.asSkiaBitmap().isClosed)
    }

    @Test
    fun lastOverlayIsClosed() {
        val base = assertNotNull(
            makePng(Color.Red).toBuffer().decodeFirstLayer(true, false, 1, makeWorkerData())
        )
        val overlay = assertNotNull(decodeOverlay(makePng(Color.Green), null))

        val result = processFinalImage(base, overlay)
        assertTrue(overlay.asSkiaBitmap().isClosed)
        assertFalse(result.asSkiaBitmap().isClosed)
    }

    /** Runs the [TileCollector] on a single tile, with one layer per item of [tiles]. */
    private suspend fun collectTile(tiles: List<ByteArray?>): ImageBitmap? =
        coroutineScope {
            val tileSpecs = Channel<TileSpec>(capacity = Channel.RENDEZVOUS)
            val tilesOutput = Channel<Tile>(capacity = Channel.RENDEZVOUS)
            val layers = tiles.mapIndexed { i, bytes ->
                Layer("layer$i", TileStreamProvider { _, _, _ -> bytes?.toBuffer() })
            }
            val job = launch {
                TileCollector(1, false, tileSize).collectTiles(tileSpecs, tilesOutput, layers)
            }
            tileSpecs.send(TileSpec(0, 0, 0))
            val tile = tilesOutput.receive()
            job.cancel()
            tile.bitmap
        }

    private fun decodeOverlay(bytes: ByteArray, previousLayer: ImageBitmap?): ImageBitmap? =
        bytes.toBuffer().decodeOverlay(previousLayer, tileSize, false, 1, makeWorkerData())

    private fun ByteArray.toBuffer() = Buffer().apply { write(this@toBuffer) }

    /** A transparent tile, except the area which starts at [top] and ends at [right]. */
    private fun makePng(color: Color, top: Int = 0, right: Int = tileSize): ByteArray {
        val surface = Surface.makeRasterN32Premul(tileSize, tileSize)
        val paint = Paint().apply { this.color = color.toArgb() }
        surface.canvas.drawRect(
            Rect.makeLTRB(0f, top.toFloat(), right.toFloat(), tileSize.toFloat()), paint
        )
        return assertNotNull(surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)).bytes
    }
}
