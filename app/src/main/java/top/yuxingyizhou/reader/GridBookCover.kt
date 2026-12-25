package top.yuxingyizhou.reader

import android.net.Uri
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
    // Only the transparent slot has a fixed height. Clip and decorate the fitted image itself.
    BoxWithConstraints(Modifier.fillMaxWidth().height(slotHeight), contentAlignment = Alignment.BottomCenter) {
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val request = remember(image, width, height) {
            ImageRequest.Builder(context).data(image).size(width, height).scale(Scale.FIT).crossfade(false).build()
        }
        val painter = rememberAsyncImagePainter(request, contentScale = ContentScale.Fit)
        val drawable = (painter.state as? AsyncImagePainter.State.Success)?.result?.drawable
        val ratio = drawable?.let { it.intrinsicWidth.toFloat() / it.intrinsicHeight }
            ?.takeIf { it > 0 && it.isFinite() } ?: (1f / 1.46f)
        val w = minOf(maxWidth, maxHeight * ratio)
        val h = minOf(maxHeight, maxWidth / ratio)
        Box(Modifier.size(w, h).clip(RoundedCornerShape(10.dp))) {
            if (drawable != null) {
                Image(painter, null, Modifier.matchParentSize(), contentScale = ContentScale.Fit)
            } else {
                Box(Modifier.fillMaxSize().background(palette.secondaryContainer.copy(alpha=.6f))
                    .padding(horizontal=8.dp), contentAlignment=Alignment.Center) {
                    Text(title, color=palette.onSurfaceVariant, textAlign=TextAlign.Center,
                        fontSize=12.sp, lineHeight=17.sp, maxLines=3, overflow=TextOverflow.Ellipsis)
                }
            }
            if (offline && w >= 34.dp && h >= 22.dp) {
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
}
