package com.scenecue

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.scenecue.data.dialogue.MockDialogueProvider
import com.scenecue.data.dialogue.OpenAiCompatibleDialogueProvider
import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.LiveSettingsStore
import com.scenecue.data.live.MockLiveAnalysisProvider
import com.scenecue.data.live.OpenAiCompatibleLiveProvider
import com.scenecue.data.live.PrefsLiveSettingsStore
import com.scenecue.data.local.JsonProjectStore
import com.scenecue.data.local.ProjectStore
import com.scenecue.data.plan.SceneCuePlanService
import com.scenecue.data.spatial.PairwisePreviewReranker
import com.scenecue.data.spatial.SpatialPreviewReranker
import com.scenecue.domain.dialogue.DialogueProvider
import com.scenecue.domain.engine.DirectorEngine
import com.scenecue.domain.live.LiveAnalysisCoordinator
import com.scenecue.domain.live.LiveAnalysisProvider
import com.scenecue.domain.live.LiveAnalysisSink
import com.scenecue.domain.plan.ProjectPlanService
import com.scenecue.domain.voice.SpeechInputRouter
import com.scenecue.domain.voice.VoiceOutput
import com.scenecue.platform.camera.CameraXController
import com.scenecue.platform.export.ProjectExporter
import com.scenecue.platform.export.RoughCutAssembler
import com.scenecue.platform.logging.SessionEventLogger
import com.scenecue.platform.media.GalleryTakeImporter
import com.scenecue.platform.media.ReferenceImageLoader
import com.scenecue.spatial.contract.SpatialEngine
import com.scenecue.spatial.engine.DecodedRgbImage
import com.scenecue.spatial.engine.LocalSpatialEngine
import java.io.ByteArrayOutputStream
import com.scenecue.platform.voice.AndroidSpeechRecognizerInput
import com.scenecue.platform.voice.AndroidTtsVoiceOutput
import com.scenecue.platform.voice.SherpaOnnxSpeechInput
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient

/**
 * Manual dependency container. Keep it deliberately small: no Hilt/Dagger yet.
 * Modules depend on interfaces from the domain layer, never on this container.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val projectStore: ProjectStore = JsonProjectStore(appContext.filesDir)
    val liveSettingsStore: LiveSettingsStore = PrefsLiveSettingsStore(appContext)
    private val liveHttpClient: OkHttpClient = OpenAiCompatibleLiveProvider.defaultClient()
    private val dialogueHttpClient: OkHttpClient = liveHttpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
    private val referenceImageLoader: ReferenceImageLoader = ReferenceImageLoader(appContext)
    val projectPlanService: ProjectPlanService = SceneCuePlanService(
        settingsStore = liveSettingsStore,
        client = liveHttpClient,
        referenceImageLoader = referenceImageLoader::load
    )
    val directorEngine: DirectorEngine = DirectorEngine()
    val voiceOutput: VoiceOutput = AndroidTtsVoiceOutput(appContext)
    private val sherpaSpeechInput: SherpaOnnxSpeechInput = SherpaOnnxSpeechInput(appContext)
    val speechInput: SpeechInputRouter = SpeechInputRouter(
        listOf(
            sherpaSpeechInput,
            AndroidSpeechRecognizerInput(appContext)
        )
    )

    fun warmUpSpeechInput() {
        sherpaSpeechInput.warmUp()
    }
    val cameraController: CameraXController = CameraXController(appContext)
    val spatialEngine: SpatialEngine = LocalSpatialEngine(
        rgbDecoder = { jpeg ->
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@LocalSpatialEngine null
            try {
                val pixels = IntArray(bmp.width * bmp.height)
                bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                DecodedRgbImage(bmp.width, bmp.height, pixels)
            } finally {
                bmp.recycle()
            }
        },
        previewJpegEncoder = { argb, width, height ->
            val bmp = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
            try {
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
                out.toByteArray()
            } finally {
                bmp.recycle()
            }
        }
    )
    val projectExporter: ProjectExporter = ProjectExporter(appContext)
    val roughCutAssembler: RoughCutAssembler = RoughCutAssembler(appContext)
    val galleryImporter: GalleryTakeImporter = GalleryTakeImporter(appContext)
    val previewReranker: SpatialPreviewReranker = PairwisePreviewReranker(
        settingsStore = liveSettingsStore,
        client = liveHttpClient
    )
    val sessionLogger: SessionEventLogger = SessionEventLogger(appContext)

    fun createLiveProvider(settings: LiveSettings): LiveAnalysisProvider =
        if (settings.isMockEffective) {
            MockLiveAnalysisProvider()
        } else {
            OpenAiCompatibleLiveProvider(
                apiKey = settings.apiKey,
                baseUrl = settings.baseUrl,
                model = settings.model,
                client = liveHttpClient
            )
        }

    fun createLiveCoordinator(
        provider: LiveAnalysisProvider,
        sink: LiveAnalysisSink,
        scope: CoroutineScope
    ): LiveAnalysisCoordinator = LiveAnalysisCoordinator(
        provider = provider,
        sink = sink,
        scope = scope
    )

    fun createDialogueProvider(settings: LiveSettings): DialogueProvider =
        if (settings.isMockEffective) {
            MockDialogueProvider()
        } else {
            OpenAiCompatibleDialogueProvider(
                apiKey = settings.apiKey,
                baseUrl = settings.baseUrl,
                model = settings.effectivePlanningModel,
                client = dialogueHttpClient
            )
        }
}
