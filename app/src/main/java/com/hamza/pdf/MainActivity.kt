package com.hamza.pdf

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlin.math.roundToInt

data class Highlight(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class SearchHit(
    val page: Int,
    val boxes: List<Highlight>
)

class PdfDocument(
    private val renderer: PdfRenderer
) {
    val count = renderer.pageCount

    private var closed = false

    @Synchronized
    fun render(index: Int, width: Int): Bitmap {
        check(!closed)

        return renderer.openPage(index).use { page ->

            val ratio = page.height.toDouble() /
                page.width.toDouble()

            val w = minOf(
                width.toDouble(),
                1800.0,
                kotlin.math.sqrt(3000000.0 / ratio)
            ).roundToInt().coerceAtLeast(1)

            val h = (w * ratio)
                .roundToInt()
                .coerceAtLeast(1)

            val bitmap = Bitmap.createBitmap(
                w,
                h,
                Bitmap.Config.ARGB_8888
            )

            bitmap.eraseColor(android.graphics.Color.WHITE)

            page.render(
                bitmap,
                null,
                null,
                PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
            )

            bitmap
        }
    }

    @Synchronized
    fun search(index: Int, query: String): List<SearchHit> {
        check(!closed)

        return renderer.openPage(index).use { page ->

            page.searchText(query).map { result ->

                SearchHit(
                    page = index,
                    boxes = result.bounds.map { rect ->

                        Highlight(
                            rect.left / page.width,
                            rect.top / page.height,
                            rect.right / page.width,
                            rect.bottom / page.height
                        )
                    }
                )
            }
        }
    }

    @Synchronized
    fun close() {
        if (!closed) {
            closed = true
            renderer.close()
        }
    }
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val initialUri = if (
            intent.action == Intent.ACTION_VIEW
        ) {
            intent.data?.toString()
        } else null

        setContent {

            val dark = isSystemInDarkTheme()

            MaterialTheme(
                colorScheme = if (dark) {
                    darkColorScheme(
                        primary = Color(0xFFFF8A80)
                    )
                } else {
                    lightColorScheme(
                        primary = Color(0xFFC62828)
                    )
                }
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize()
                ) {
                    HamzaApp(initialUri)
                }
            }
        }
    }
}

@Composable
fun HamzaApp(initialUri: String?) {

    val context = LocalContext.current

    var selected by rememberSaveable {
        mutableStateOf(initialUri)
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->

        if (uri != null) {

            runCatching {
                context.contentResolver
                    .takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
            }

            selected = uri.toString()
        }
    }

    val current = selected

    if (current == null) {

        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {

            Text(
                text = "PDF",
                fontSize = 64.sp,
                color = MaterialTheme.colorScheme.primary
            )

            Text(
                text = "PDF Hamza",
                fontSize = 30.sp
            )

            Spacer(Modifier.height(12.dp))

            Text(
                text = "قرا ملفاتك بسهولة",
                fontSize = 18.sp
            )

            Spacer(Modifier.height(32.dp))

            Button(
                onClick = {
                    picker.launch(
                        arrayOf("application/pdf")
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Text(
                    text = "فتح PDF",
                    fontSize = 18.sp
                )
            }
        }

    } else {

        key(current) {
            ReaderScreen(
                uri = Uri.parse(current),
                onBack = { selected = null }
            )
        }
    }
}

@Composable
fun ReaderScreen(
    uri: Uri,
    onBack: () -> Unit
) {
    val context = LocalContext.current

    val prefs = remember {
        context.getSharedPreferences(
            "reading_progress",
            android.content.Context.MODE_PRIVATE
        )
    }

    val progressKey = uri.toString()

    var document by remember {
        mutableStateOf<PdfDocument?>(null)
    }

    var error by remember {
        mutableStateOf<String?>(null)
    }

    var showSearch by remember {
        mutableStateOf(false)
    }

    var query by remember {
        mutableStateOf("")
    }

    var activeQuery by remember {
        mutableStateOf("")
    }

    var searching by remember {
        mutableStateOf(false)
    }

    var searchError by remember {
        mutableStateOf(false)
    }

    val hits = remember {
        mutableStateListOf<SearchHit>()
    }

    var hitIndex by remember {
        mutableIntStateOf(0)
    }

    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex =
            prefs.getInt(progressKey, 0)
    )

    val scope = rememberCoroutineScope()

    BackHandler {
        if (showSearch) {
            showSearch = false
            activeQuery = ""
            hits.clear()
        } else {
            onBack()
        }
    }

    LaunchedEffect(uri) {

        var opened: PdfDocument? = null

        try {

            withContext(Dispatchers.IO) {

                val fd = requireNotNull(
                    context.contentResolver
                        .openFileDescriptor(uri, "r")
                )

                try {
                    opened = PdfDocument(PdfRenderer(fd))
                } catch (e: Throwable) {
                    fd.close()
                    throw e
                }
            }

            document = opened

            awaitCancellation()

        } catch (e: CancellationException) {

            throw e

        } catch (e: SecurityException) {

            error = "الملف محمي أو ماعندكش صلاحية تفتحو"

        } catch (e: Exception) {

            error = "تعذر فتح ملف PDF"

        } finally {

            withContext(NonCancellable + Dispatchers.IO) {
                opened?.close()
            }
        }
    }

    val pdf = document

    LaunchedEffect(pdf) {

        if (pdf != null) {

            snapshotFlow {
                listState.firstVisibleItemIndex
            }.collect { page ->

                prefs.edit()
                    .putInt(progressKey, page)
                    .apply()
            }
        }
    }

    LaunchedEffect(activeQuery, pdf) {

        hits.clear()
        hitIndex = 0
        searchError = false

        if (activeQuery.isBlank() || pdf == null) {
            searching = false
            return@LaunchedEffect
        }

        searching = true

        try {

            for (page in 0 until pdf.count) {

                ensureActive()

                val results = withContext(Dispatchers.IO) {
                    pdf.search(page, activeQuery)
                }

                if (results.isNotEmpty()) {

                    val firstResult = hits.isEmpty()

                    hits.addAll(results)

                    if (firstResult) {
                        listState.scrollToItem(page)
                    }
                }

                yield()
            }

        } catch (e: CancellationException) {

            throw e

        } catch (e: Exception) {

            searchError = true

        } finally {

            searching = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
    ) {

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {

            TextButton(onClick = onBack) {
                Text("←", fontSize = 26.sp)
            }

            Text(
                text = "PDF Hamza",
                modifier = Modifier.weight(1f),
                fontSize = 20.sp
            )

            TextButton(
                onClick = {
                    showSearch = !showSearch

                    if (!showSearch) {
                        activeQuery = ""
                        hits.clear()
                    }
                }
            ) {
                Text(if (showSearch) "إغلاق" else "بحث")
            }
        }

        if (showSearch) {

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {

                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("كلمة أو جملة") }
                )

                Spacer(Modifier.width(8.dp))

                Button(
                    onClick = {
                        activeQuery = query.trim()
                    },
                    enabled = query.isNotBlank()
                ) {
                    Text("بحث")
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {

                Text(
                    text = when {
                        searchError -> "تعذر إكمال البحث"
                        hits.isNotEmpty() ->
                            "${hitIndex + 1} / ${hits.size}"
                        searching -> "جاري البحث..."
                        activeQuery.isNotEmpty() ->
                            "ماكايناش نتائج"
                        else -> ""
                    },
                    modifier = Modifier.weight(1f)
                )

                TextButton(
                    enabled = hits.isNotEmpty(),
                    onClick = {

                        if (hits.isNotEmpty()) {

                            hitIndex = (
                                hitIndex - 1 + hits.size
                            ) % hits.size

                            val page = hits[hitIndex].page

                            scope.launch {
                                listState.scrollToItem(page)
                            }
                        }
                    }
                ) {
                    Text("▲")
                }

                TextButton(
                    enabled = hits.isNotEmpty(),
                    onClick = {

                        if (hits.isNotEmpty()) {

                            hitIndex = (
                                hitIndex + 1
                            ) % hits.size

                            val page = hits[hitIndex].page

                            scope.launch {
                                listState.scrollToItem(page)
                            }
                        }
                    }
                ) {
                    Text("▼")
                }
            }

            if (searching) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF888888))
        ) {

            if (error != null) {

                Text(
                    text = error ?: "",
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(16.dp),
                    color = Color.White
                )

            } else if (pdf == null) {

                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )

            } else {

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement =
                        Arrangement.spacedBy(6.dp)
                ) {

                    items(
                        count = pdf.count,
                        key = { it }
                    ) { page ->

                        PdfPage(
                            document = pdf,
                            index = page,
                            results = hits.filter {
                                it.page == page
                            },
                            selected = hits.getOrNull(hitIndex)
                        )
                    }
                }

                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp),
                    color = Color(0xBB000000),
                    shape = MaterialTheme.shapes.medium
                ) {

                    Text(
                        text = "${listState.firstVisibleItemIndex + 1} / ${pdf.count}",
                        color = Color.White,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun PdfPage(
    document: PdfDocument,
    index: Int,
    results: List<SearchHit>,
    selected: SearchHit?
) {

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth()
    ) {

        val width = constraints.maxWidth

        var bitmap by remember(document, index, width) {
            mutableStateOf<Bitmap?>(null)
        }

        var failed by remember(document, index, width) {
            mutableStateOf(false)
        }

        LaunchedEffect(document, index, width) {

            try {

                bitmap = withContext(Dispatchers.IO) {
                    document.render(index, width)
                }

            } catch (e: CancellationException) {

                throw e

            } catch (e: Exception) {

                failed = true
            }
        }

        val image = bitmap

        if (image == null) {

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.71f)
                    .background(Color.White),
                contentAlignment = Alignment.Center
            ) {

                if (failed) {

                    Text(
                        "تعذر عرض الصفحة",
                        color = Color.Black
                    )

                } else {

                    CircularProgressIndicator()
                }
            }

        } else {

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(
                        image.width.toFloat() / image.height
                    )
            ) {

                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = "Page ${index + 1}",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize()
                )

                Canvas(
                    modifier = Modifier.fillMaxSize()
                ) {

                    results.forEach { result ->

                        val highlight = if (result == selected) {
                            Color(0x99FF9800)
                        } else {
                            Color(0x88FFEB3B)
                        }

                        result.boxes.forEach { rect ->

                            drawRect(
                                color = highlight,
                                topLeft = Offset(
                                    rect.left * size.width,
                                    rect.top * size.height
                                ),
                                size = Size(
                                    (rect.right - rect.left) *
                                        size.width,
                                    (rect.bottom - rect.top) *
                                        size.height
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}
