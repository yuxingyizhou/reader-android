package top.yuxingyizhou.reader

import android.net.Uri
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import coil.size.Scale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun GridBookCover(item: HomeBook, api: ReaderApi, store: ReaderStore, slotHeight: Dp) {
    val book = item.display
    val remote = book.remote
    val image by produceState<Any?>(null, book, api, store) {
        value = withContext(Dispatchers.IO) {
            val file = book.local.firstNotNullOfOrNull { store.cover(it.fileRecord()) }
            val privateFile = if (file == null && remote?.privateCoverUrl != null) {
                try { store.cachedCover(remote, api) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            } else null
            file ?: privateFile ?: remote?.coverUrl?.takeIf { Uri.parse(it).scheme == "https" }
        }
    }
    GridCoverImage(image, book.title, book.local.isNotEmpty(), item.progress, slotHeight)
}

@Composable
internal fun GridCoverImage(image: Any?, title: String, offline: Boolean, progress: Double?, slotHeight: Dp) {
    val context = LocalContext.current
    val palette = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().height(slotHeight).clip(RoundedCornerShape(10.dp))) {
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val request = remember(image, width, height) {
            ImageRequest.Builder(context).data(image).size(width, height).allowHardware(false).scale(Scale.FIT).crossfade(false).build()
        }
        val painter = rememberAsyncImagePainter(request, contentScale = ContentScale.Fit)
        val drawable = (painter.state as? AsyncImagePainter.State.Success)?.result?.drawable
        if (drawable != null) {
            val ratio = drawable.intrinsicWidth.toFloat() / drawable.intrinsicHeight
            // Limit centered cropping to 12% of either dimension.
            val relative = ratio / (width.toFloat() / height)
            val fit = relative < .88f || relative > 1f / .88f
            if (fit) {
                // Upscale a tiny sample for a soft backdrop, including on pre-Android 12 devices.
                val backdrop = remember(drawable) { drawable.toBitmap(6, 8).asImageBitmap() }
                Image(backdrop, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
            }
            Image(painter, null, Modifier.matchParentSize(),
                contentScale = if (fit) ContentScale.Fit else ContentScale.Crop)
        } else {
            Box(Modifier.fillMaxSize().background(palette.secondaryContainer.copy(alpha=.6f))
                .padding(horizontal=8.dp), contentAlignment=Alignment.Center) {
                Text(title, color=palette.onSurfaceVariant, textAlign=TextAlign.Center,
                    fontSize=12.sp, lineHeight=17.sp, maxLines=3, overflow=TextOverflow.Ellipsis)
            }
        }
        if (offline && maxWidth >= 34.dp && maxHeight >= 22.dp) {
            val fontScale = LocalDensity.current.fontScale
            Text("EPUB", Modifier.align(Alignment.TopEnd).padding(4.dp)
                .background(Color.Black.copy(alpha=.57f), CircleShape)
                .padding(horizontal=5.dp,vertical=1.dp), color=Color.White,
                fontSize=(9f / fontScale.coerceAtLeast(1f)).sp,
                lineHeight=(12f / fontScale.coerceAtLeast(1f)).sp, maxLines=1)
        }
        if (progress != null && progress > 0.0) {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start=8.dp,end=8.dp, bottom=6.dp)
                .height(2.dp).clip(CircleShape).background(Color.White.copy(alpha=.75f))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress.toFloat().coerceAtMost(1f))
                    .background(palette.primary))
            }
        }
    }
}
