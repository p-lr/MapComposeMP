package ovh.plrapps.mapcompose.state

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.clearSkikoComposeImplementation
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import org.jetbrains.skia.Surface
import ovh.plrapps.mapcompose.core.Layer
import ovh.plrapps.mapcompose.core.TileStreamProvider
import ovh.plrapps.mapcompose.core.Viewport
import ovh.plrapps.mapcompose.core.VisibleTilesResolver
import ovh.plrapps.mapcompose.ui.state.TileCanvasState
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * Compose registers its graphics backend when the UI starts. A `MapState` can be created before
 * that, so starting the tile collector must not require the backend.
 */
@OptIn(InternalComposeUiApi::class)
class TileCanvasStateEarlyStartTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @BeforeTest
    fun setup() {
        Dispatchers.setMain(Dispatchers.Default)
        clearSkikoComposeImplementation()
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        clearSkikoComposeImplementation()
        Dispatchers.resetMain()
    }

    @Test
    fun tilesAreProducedWhenStartedBeforeUi() = runBlocking {
        val state = TileCanvasState(
            parentScope = scope,
            tileSize = 256,
            visibleTilesResolver = VisibleTilesResolver(
                levelCount = 4,
                fullWidth = 1024,
                fullHeight = 1024,
                scaleProvider = { 1.0 }
            ),
            workerCount = 2,
            highFidelityColors = true
        )
        val png = Surface.makeRasterN32Premul(256, 256).makeImageSnapshot().encodeToData()!!.bytes
        val provider = TileStreamProvider { _, _, _ -> Buffer().apply { write(png) } }
        /* Two layers, so that the workers have to merge them */
        state.setLayers(listOf(Layer("a", provider), Layer("b", provider, 0.5f)))
        delay(300) // let the workers start without a backend

        registerSkikoComposeImplementation() // the UI starts
        state.setViewport(Viewport(0, 0, 512, 512))

        val done = withTimeoutOrNull(5000) {
            while (state.tilesToRender.count { it.bitmap != null } < 4) delay(20)
        }
        assertNotNull(done, "Expected 4 tiles with bitmaps, got ${state.tilesToRender.size} tiles")
        Unit
    }
}
