package io.github.shashtwat.atmosphere

import io.github.shashtwat.atmosphere.ui.Nt
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawBehind
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.key
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.shashtwat.atmosphere.engine.AtmosphereRenderer
import io.github.shashtwat.atmosphere.engine.SourceLoader
import io.github.shashtwat.atmosphere.ui.NButton
import io.github.shashtwat.atmosphere.ui.NothingTheme
import io.github.shashtwat.atmosphere.ui.NtGroup
import io.github.shashtwat.atmosphere.ui.NtHeader
import io.github.shashtwat.atmosphere.ui.NtItem
import io.github.shashtwat.atmosphere.ui.NtSwitch
import io.github.shashtwat.atmosphere.ui.NtTopBar
import io.github.shashtwat.atmosphere.ui.nt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * The app's one screen (launcher icon, or the wallpaper's settings in the system picker):
 * a live preview of the unlock morph, choose a photo, apply.
 */
class MainActivity : ComponentActivity() {
    /** An image shared from another app (Photos, a gallery): opens straight into the preview. */
    private var shared by mutableStateOf<android.net.Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) shared = sharedImage(intent)
        setContent {
            NothingTheme {
                Box(Modifier.fillMaxSize().background(nt.surfacePrimary)) { WallpaperScreen(::isActive, ::applyWallpaper, shared) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sharedImage(intent)?.let { shared = it }
    }

    private fun sharedImage(intent: Intent?): android.net.Uri? =
        if (intent?.action == Intent.ACTION_SEND) androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, android.net.Uri::class.java)
        else null

    /** Atmosphere is already the wallpaper: a new photo needs no system screen, the service reloads it. */
    private fun isActive(): Boolean = runCatching {
        WallpaperManager.getInstance(this).wallpaperInfo?.component == ComponentName(this, AtmosphereWallpaperService::class.java)
    }.getOrDefault(false)

    private fun applyWallpaper() {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, ComponentName(this, AtmosphereWallpaperService::class.java))
        runCatching { startActivity(intent) }.onFailure { startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)) }
    }
}

@Composable
private fun WallpaperScreen(isActive: () -> Boolean, onApply: () -> Unit, shared: android.net.Uri? = null) {
    val context = LocalContext.current
    val prefs = remember { AtmosphereSettings.prefs(context) }
    var busy by remember { mutableStateOf(false) }
    // A photo picked here is a draft: only the preview page shows it until Apply.
    // Saveable, so a recreate with the preview page open keeps its draft.
    rememberSaveable { ImageStore.clearDraft(context); true }
    var applied by remember { mutableStateOf(prefs.getString("picked_uri", null)?.let(android.net.Uri::parse)) }
    /** The photo on the preview page; null while the grid is showing. */
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    /** The draft is decoded and saved, so the preview can load it. */
    var ready by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var folderKey by remember { mutableStateOf(0) }
    // First launch: a welcome page, then a guided pick until the first Apply. A share skips it.
    var onboarded by remember { mutableStateOf(shared != null || prefs.getBoolean(K_ONBOARDED, false)) }
    var guided by rememberSaveable { mutableStateOf(!prefs.getBoolean(K_APPLIED_ONCE, false)) }
    fun finishOnboarding() { onboarded = true; prefs.edit().putBoolean(K_ONBOARDED, true).apply() }

    // Tapping a photo opens its preview page at once; the photo is prepared behind a spinner.
    fun select(uri: android.net.Uri) {
        draft = uri.toString(); ready = false
        scope.launch {
            val ok = withContext(Dispatchers.Default) { runCatching { ImageStore.save(context, uri, draft = true) }.isSuccess }
            if (draft != uri.toString()) return@launch
            if (ok) ready = true
            else { draft = null; Toast.makeText(context, "Couldn't open that image", Toast.LENGTH_SHORT).show() }
        }
    }
    fun close() { draft = null; ready = false; ImageStore.clearDraft(context) }

    /**
     * With Atmosphere already the wallpaper the running service just reloads the photo, no system
     * screen; otherwise Android's own apply screen opens (it can't be skipped for a live wallpaper
     * the user hasn't chosen yet).
     */
    fun apply() {
        val uri = draft?.let(android.net.Uri::parse) ?: return
        busy = true
        scope.launch {
            val committed = withContext(Dispatchers.Default) { ImageStore.commitDraft(context) }
            busy = false
            if (!committed) return@launch
            applied = uri
            draft = null; ready = false
            guided = false
            prefs.edit().putString("picked_uri", uri.toString()).putBoolean(K_APPLIED_ONCE, true).putBoolean(K_ONBOARDED, true).apply()
            AtmosphereSettings(System.currentTimeMillis()).save(prefs, context)
            if (isActive()) Toast.makeText(context, "Wallpaper set", Toast.LENGTH_SHORT).show() else onApply()
        }
    }
    // Read the shared image now, while this activity still holds the sender's read grant.
    LaunchedEffect(shared) { shared?.let(::select) }
    // Any single image from storage (system file picker).
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) select(uri)
    }
    BackHandler(enabled = draft != null) { close() }

    Box(Modifier.fillMaxSize()) {
        // The grid stays composed under the preview page, so closing it lands exactly where you were.
        Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())) {
            NtTopBar(
                "Atmosphere",
                bottomPadding = 4.dp, action = { ChooseFolderButton { folderKey++ } },
            )
            if (guided) Text(
                "Tap a picture to preview it", fontSize = 14.sp, color = nt.textSecondary,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
            )
            WallpaperGrid(applied, null, enabled = draft == null, folderKey = folderKey) { select(it) }
            // Room for the bottom bar.
            Spacer(Modifier.navigationBarsPadding().height(104.dp))
        }
        val stroke = nt.border.copy(alpha = 0.6f)
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(nt.surfacePrimary)
                // Hairline on top so the bar reads apart from the grid scrolling under it.
                .drawBehind { drawLine(stroke, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
                .navigationBarsPadding().padding(16.dp),
        ) {
            NButton("Choose image", { picker.launch(arrayOf("image/*")) }, Modifier.weight(1f), primary = false)
        }

        AnimatedVisibility(
            draft != null,
            enter = slideInVertically(tween(320, easing = FastOutSlowInEasing)) { it / 6 } + fadeIn(tween(220)),
            exit = slideOutVertically(tween(240)) { it / 6 } + fadeOut(tween(200)),
        ) {
            Column(
                Modifier.fillMaxSize().background(nt.surfacePrimary)
                    // Swallow touches so nothing reaches the grid underneath.
                    .pointerInput(Unit) { detectTapGestures { } }
                    .statusBarsPadding().navigationBarsPadding(),
            ) {
                NtTopBar("Preview", onBack = ::close)
                Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
                    val frame = Modifier.fillMaxHeight().aspectRatio(9f / 19.5f).clip(RoundedCornerShape(28.dp))
                    // Keyed on the draft: a fresh preview loads the new photo from its first frame.
                    if (ready) key(draft) { PreviewPhone(frame) }
                    else Box(frame.background(nt.surfaceTertiary), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = nt.iconPrimary)
                    }
                    if (busy) CircularProgressIndicator(color = nt.iconPrimary)
                }
                // Not the wallpaper yet: say what Android's confirm screen will ask, before it does.
                val firstApply = remember(draft) { !isActive() }
                if (firstApply) Text(
                    "Next, Android asks where to use it. Choose \"Home screen and lock screen\".",
                    fontSize = 13.sp, color = nt.textSecondary, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp),
                )
                NButton("Apply", ::apply, Modifier.fillMaxWidth().padding(16.dp), enabled = ready && !busy)
            }
        }

        AnimatedVisibility(!onboarded, enter = fadeIn(tween(1)), exit = fadeOut(tween(280))) {
            Welcome(onSkip = ::finishOnboarding, onPick = { guided = true; finishOnboarding() })
        }
    }
}

private const val K_ONBOARDED = "onboarded"
private const val K_APPLIED_ONCE = "applied_once"

/** First launch: what Atmosphere does, shown live, then straight to picking a photo. */
@Composable
private fun Welcome(onSkip: () -> Unit, onPick: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(nt.surfacePrimary)
            .pointerInput(Unit) { detectTapGestures { } }
            .statusBarsPadding().navigationBarsPadding(),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp)) {
            Spacer(Modifier.weight(1f))
            Text(
                "Skip", fontSize = 15.sp, color = nt.textSecondary,
                modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onSkip).padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
            PreviewPhone(Modifier.fillMaxHeight().aspectRatio(9f / 19.5f).clip(RoundedCornerShape(28.dp)))
        }
        Text(
            "Atmosphere", fontFamily = Nt.NType, fontSize = 32.sp, color = nt.textPrimary,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp),
        )
        Text(
            "Your photo stays sharp on the lock screen. Unlock, and it melts into a soft field of its own colours on your home screen.",
            fontSize = 15.sp, color = nt.textSecondary, lineHeight = 21.sp,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp),
        )
        NButton("Pick a wallpaper", onPick, Modifier.fillMaxWidth().padding(16.dp))
    }
}

/** Live preview running the wallpaper renderer, looping the unlock morph. */
@Composable
private fun PreviewPhone(modifier: Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val holder = remember { object { lateinit var view: GLSurfaceView; lateinit var renderer: AtmosphereRenderer; lateinit var loader: SourceLoader } }
    AndroidView(
        factory = { ctx ->
            GLSurfaceView(ctx).apply {
                setEGLContextClientVersion(3); setEGLConfigChooser(8, 8, 8, 0, 0, 0); preserveEGLContextOnPause = true
                holder.view = this
                holder.loader = SourceLoader(ctx.applicationContext, draft = true) { holder.renderer }
                holder.renderer = AtmosphereRenderer(ctx.applicationContext, { requestRender() }, { holder.loader.reload() })
                setRenderer(holder.renderer); renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                // The preview plays the unlock on repeat: photo, morph, settled effect, again.
                holder.renderer.setLocked(false, animate = false)
                holder.loader.start(); holder.renderer.startMorphLoop()
            }
        },
        modifier = modifier.background(Color.Black),
    )
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> { holder.view.onResume(); holder.renderer.startMorphLoop() }
                Lifecycle.Event.ON_PAUSE -> holder.view.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs); holder.loader.close() }
    }
}
