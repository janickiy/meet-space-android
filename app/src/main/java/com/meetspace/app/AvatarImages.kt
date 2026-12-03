package com.meetspace.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal val LocalAvatarImages = staticCompositionLocalOf<AvatarImageLoader?> { null }

/** An instance belongs to one origin/account and holds only bounded, private RAM thumbnails. */
internal class AvatarImageLoader(
    private val user: suspend (String) -> ByteArray,
    private val group: suspend (String) -> ByteArray,
    private val isCurrent: () -> Boolean,
) : Closeable {
    private data class Key(val id: String, val version: String, val group: Boolean)

    private val lock = Any()
    private var closed = false
    private val requests = ThumbnailRequests<Key>()
    private val cache = object : LruCache<Key, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }
    internal val cachedBytes get() = synchronized(lock) { cache.size() }

    /** The crop editor needs the original server image, rather than its list thumbnail. */
    suspend fun loadSource(id: String, isGroup: Boolean): Bitmap? = withContext(Dispatchers.IO) {
        if (synchronized(lock) { closed || !isCurrent() }) return@withContext null
        val bytes = (if (isGroup) group else user)(id)
        var decoded: Bitmap? = null
        try {
            decoded = decodeAvatarCropSource(bytes)
            currentCoroutineContext().ensureActive()
            if (synchronized(lock) { closed || !isCurrent() }) return@withContext null
            decoded.also { decoded = null }
        } finally { bytes.fill(0); decoded?.recycle() }
    }

    suspend fun load(id: String, version: String, isGroup: Boolean): Bitmap? {
        val key = Key(id, version, isGroup)
        return requests.load(key, cached = {
            synchronized(lock) { if (closed || !isCurrent()) null else cache.get(key) }
        }) fetch@{
            synchronized(lock) {
                if (closed || !isCurrent()) return@fetch null
            }
            var bitmap: Bitmap? = null
            var published = false
            try {
                val bytes = (if (isGroup) group else user)(id)
                bitmap = try { decodeAvatarThumbnail(bytes) } finally { bytes.fill(0) }
                currentCoroutineContext().ensureActive()
                val decoded = bitmap
                if (decoded != null) synchronized(lock) {
                    if (closed || !isCurrent()) return@fetch null
                    cache.put(key, decoded)
                    published = true
                }
                decoded
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            finally { if (!published) bitmap?.recycle() }
        }
    }

    override fun close() = synchronized(lock) {
        closed = true
        // Compose may still be drawing a departing frame: release references without recycling it.
        cache.evictAll()
    }
}

@Composable
internal fun AvatarImage(
    name: String,
    id: String? = null,
    version: String? = null,
    group: Boolean = false,
    size: Dp = 48.dp,
    modifier: Modifier = Modifier,
    shape: Shape = if (group) RoundedCornerShape(14.dp) else CircleShape,
    height: Dp = size,
    background: Color = MaterialTheme.colorScheme.primaryContainer,
    foreground: Color = MaterialTheme.colorScheme.primary,
    singleInitial: Boolean = false,
) {
    val loader = LocalAvatarImages.current
    val bitmap by key(loader, id, version, group) {
        // Clear the preceding account or revision before its replacement starts loading.
        produceState<Bitmap?>(null) {
            if (loader != null && !id.isNullOrBlank() && !version.isNullOrBlank()) value = loader.load(id, version, group)
        }
    }
    val label = if (name.isBlank()) "Аватар" else "Аватар $name"
    Box(modifier.size(size, height).clip(shape).background(background)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        val photo = bitmap
        if (photo != null) Image(remember(photo) { photo.asImageBitmap() }, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        else {
            val initials = remember(name, singleInitial) {
                name.trim().split(avatarWordSeparator).asSequence()
                    .mapNotNull { it.firstOrNull(Char::isLetterOrDigit)?.uppercaseChar() }
                    .take(if (singleInitial) 1 else 2).joinToString("")
            }
            Text(initials.ifBlank { "?" }, fontSize = (size.value * .34f).coerceIn(11f, 26f).sp,
                fontWeight = FontWeight.SemiBold, color = foreground)
        }
    }
}

private val avatarWordSeparator = Regex("\\s+")

internal data class AvatarEditTarget(val id: String, val version: String?, val group: Boolean = false)

/** Retained draft editor; the platform picker never uploads until the user confirms the crop. */
@Composable
internal fun rememberAvatarPicker(
    identityKey: String,
    enabled: Boolean,
    onPicked: (String, ByteArray) -> Unit,
    @Suppress("UNUSED_PARAMETER") onError: (String) -> Unit,
    existingAvatar: AvatarEditTarget? = null,
    title: String = "Фото профиля",
    operationRevision: Long = 0L,
    operationError: String? = null,
): () -> Unit {
    val context = LocalContext.current
    val resolver = context.applicationContext.contentResolver
    val activity = remember(context) {
        generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .take(16).filterIsInstance<android.app.Activity>().firstOrNull()
    }
    val owner: AvatarEditorViewModel = viewModel()
    val editor by owner.state.collectAsStateWithLifecycle()
    val loader = LocalAvatarImages.current
    val currentKey by rememberUpdatedState(identityKey)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentPicked by rememberUpdatedState(onPicked)
    val currentTarget by rememberUpdatedState(existingAvatar)
    val currentTitle by rememberUpdatedState(title)
    val revision by rememberUpdatedState(operationRevision)
    var launchedFor by rememberSaveable { mutableStateOf<String?>(null) }
    SideEffect { owner.bind(identityKey) }
    DisposableEffect(owner, identityKey) {
        onDispose { if (activity?.isChangingConfigurations != true) owner.deactivate(identityKey) }
    }
    LaunchedEffect(identityKey, operationRevision, operationError, existingAvatar?.version) {
        owner.acknowledge(identityKey, operationRevision, operationError, existingAvatar?.version)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val target = launchedFor
        launchedFor = null
        if (uri != null && target != null && target == currentKey && currentEnabled && owner.state.value?.key == target) {
            owner.replace(target) {
                resolver.openInputStream(uri)?.use { input ->
                    val encoded = readAvatarInput(input)
                    try { decodeAvatarCropSource(encoded) } finally { encoded.fill(0) }
                } ?: throw IllegalArgumentException("Не удалось открыть изображение.")
            }
        }
    }
    val choose = {
        if (currentEnabled && launchedFor == null && owner.state.value?.saving != true && owner.state.value?.loading != true) {
            launchedFor = currentKey
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }
    editor?.takeIf { it.key == identityKey }?.let { draft ->
        AvatarCropDialog(draft.title, draft.source, draft.crop, draft.loading, draft.saving, draft.error,
            onCrop = { owner.crop(identityKey, it) }, onChoose = choose,
            onSave = {
                if (currentEnabled) owner.submit(identityKey, revision) { bytes -> currentPicked("image/jpeg", bytes) }
            }, onDismiss = { owner.close(identityKey) })
    }
    return {
        if (currentEnabled) {
            val key = currentKey
            val existing = currentTarget
            owner.open(key, currentTitle, existing?.version) {
                if (existing?.version != null) loader?.loadSource(existing.id, existing.group)
                    ?: throw IllegalArgumentException("Не удалось открыть фото. Выберите другое изображение.")
                else null
            }
        }
    }
}

internal suspend fun readAvatarInput(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = input.read(buffer)
        if (count == -1) break
        require(count <= MAX_AVATAR_CROP_INPUT_BYTES - output.size()) { "Выберите изображение размером до 8 МБ." }
        output.write(buffer, 0, count)
    }
    require(output.size() > 0) { "Выбранный файл пуст." }
    return output.toByteArray()
}

private fun decodeAvatarThumbnail(bytes: ByteArray): Bitmap? {
    if (bytes.isEmpty() || bytes.size > 256 * 1024) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..4096 || bounds.outHeight !in 1..4096 || bounds.outWidth.toLong() * bounds.outHeight > 4_000_000) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 256) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 })
}
