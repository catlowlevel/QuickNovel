package com.lagradost.quicknovel

import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.MediaPlayer
import android.os.SystemClock
import android.speech.tts.Voice
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.util.Log
import android.widget.Toast
import androidx.annotation.WorkerThread
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.toColorInt
import androidx.core.text.getSpans
import androidx.core.text.toSpanned
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.request.Disposable
import coil3.request.ImageRequest
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.google.mlkit.nl.translate.TranslateLanguage
import com.lagradost.cloudstream4.AppSettings
import com.lagradost.quicknovel.BaseApplication.Companion.context
import com.lagradost.quicknovel.BaseApplication.Companion.getKey
import com.lagradost.quicknovel.BaseApplication.Companion.getKeyClass
import com.lagradost.quicknovel.BaseApplication.Companion.removeKey
import com.lagradost.quicknovel.BaseApplication.Companion.setKey
import com.lagradost.quicknovel.BaseApplication.Companion.setKeyClass
import com.lagradost.quicknovel.BookDownloader2Helper.quickStreamCache
import com.lagradost.quicknovel.CommonActivity.TAG
import com.lagradost.quicknovel.CommonActivity.showToast
import com.lagradost.quicknovel.DataStore.getSharedPrefs
import com.lagradost.quicknovel.TTSHelper.parseTextToSpans
import com.lagradost.quicknovel.TTSHelper.preParseHtml
import com.lagradost.quicknovel.TTSHelper.ttsParseText
import com.lagradost.quicknovel.ai.AiChapter
import com.lagradost.quicknovel.ai.AiChapterTextViews
import com.lagradost.quicknovel.ai.AiFailure
import com.lagradost.quicknovel.ai.AiNextSummaryChapter
import com.lagradost.quicknovel.ai.AiOriginalPosition
import com.lagradost.quicknovel.ai.AiProviderException
import com.lagradost.quicknovel.ai.AiSummaryChapterSource
import com.lagradost.quicknovel.ai.AiSummaryOutput
import com.lagradost.quicknovel.ai.AiSummaryRenderer
import com.lagradost.quicknovel.downloader.BookDownloader.downloadChapter
import com.lagradost.quicknovel.downloader.BookFileHandle
import com.lagradost.quicknovel.downloader.BookFiles.resetApiLastRequestTime
import com.lagradost.quicknovel.downloader.BookReader
import com.lagradost.quicknovel.downloader.BookState
import com.lagradost.quicknovel.downloader.copy
import com.lagradost.quicknovel.mvvm.Resource
import com.lagradost.quicknovel.mvvm.letInner
import com.lagradost.quicknovel.mvvm.logError
import com.lagradost.quicknovel.mvvm.map
import com.lagradost.quicknovel.mvvm.safe
import com.lagradost.quicknovel.mvvm.safeApiCall
import com.lagradost.quicknovel.mvvm.safeAsync
import com.lagradost.quicknovel.mvvm.throwableToResource
import com.lagradost.quicknovel.providers.RedditProvider
import com.lagradost.quicknovel.ui.OrientationType
import com.lagradost.quicknovel.ui.ReadingType
import com.lagradost.quicknovel.ui.ScrollIndex
import com.lagradost.quicknovel.ui.ScrollVisibilityIndex
import com.lagradost.quicknovel.ui.UiText
import com.lagradost.quicknovel.ui.toScroll
import com.lagradost.quicknovel.ui.toUiText
import com.lagradost.quicknovel.ui.txt
import com.lagradost.quicknovel.util.Apis
import com.lagradost.quicknovel.util.CoilImagesPlugin
import com.lagradost.quicknovel.util.CoilImagesPlugin.CoilStore
import com.lagradost.quicknovel.util.Coroutines.ioSafe
import com.lagradost.quicknovel.util.Coroutines.runOnMainThread
import com.lagradost.quicknovel.util.countWords
import com.lagradost.quicknovel.util.translation.TranslationManager
import com.lagradost.quicknovel.util.translation.models.TranslatorAgents
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.SoftBreakAddsNewLinePlugin
import io.noties.markwon.html.HtmlPlugin
import io.noties.markwon.image.AsyncDrawable
import io.noties.markwon.image.AsyncDrawableSpan
import io.noties.markwon.image.ImageSizeResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.domain.TOCReference
import me.ag2s.epublib.epub.EpubReader
import me.ag2s.epublib.util.zip.AndroidZipFile
import org.commonmark.node.Node
import org.jsoup.Jsoup
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.BitSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import kotlin.reflect.KClass
import kotlin.reflect.KProperty

const val DEF_FONT_SIZE: Int = 14
const val DEF_HORIZONTAL_PAD: Int = 20
const val DEF_VERTICAL_PAD: Int = 0

class PreferenceDelegate<T : Any>(
    val key: String, val default: T, private val klass: KClass<T>
) {
    // simple cache to make it not get the key every time it is accessed, however this requires
    // that ONLY this changes the key
    private var cache: T? = null

    operator fun getValue(self: Any?, property: KProperty<*>) =
        cache ?: getKeyClass(key, klass.java).also { newCache -> cache = newCache } ?: default

    operator fun setValue(
        self: Any?,
        property: KProperty<*>,
        t: T?
    ) {
        cache = t
        if (t == null) {
            removeKey(key)
        } else {
            setKeyClass(key, t)
        }
    }
}

class PreferenceDelegateLiveView<T : Any>(
    val key: String, val default: T, klass: KClass<T>, private val _liveData: MutableLiveData<T>
) {
    // simple cache to make it not get the key every time it is accessed, however this requires
    // that ONLY this changes the key
    private var cache: T

    init {
        cache = getKeyClass(key, klass.java) ?: default
        _liveData.postValue(cache)
    }

    operator fun getValue(self: Any?, property: KProperty<*>) = cache

    operator fun setValue(
        self: Any?,
        property: KProperty<*>,
        t: T?
    ) {
        cache = t ?: default
        _liveData.postValue(cache)
        if (t == null) {
            removeKey(key)
        } else {
            setKeyClass(key, t)
        }
    }
}

abstract class AbstractBook {
    open fun chapterBrowserUrl(index: Int): String? = null
    abstract val id: Int
    abstract val offset: Int

    open fun resolveUrl(url: String): String {
        return url
    }

    abstract val canReload: Boolean

    abstract fun size(): Int
    abstract fun title(): String
    abstract fun getChapterTitle(index: Int): UiText
    abstract fun getLoadingStatus(index: Int): String?
    abstract fun playbackId(): String
    open fun legacyPlaybackIds(): List<String> = emptyList()
    abstract fun chapterId(index: Int): String

    @Throws
    open fun loadImage(image: String): InputStream? = null

    fun loadImageBitmap(image: String): Bitmap? {
        return try {
            // read file and not save
            val stream = this.loadImage(image)
            return if (stream != null) {
                BookDownloader2Helper.decodeSafeBitmap(data = stream.readBytes())
            } else null
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    @WorkerThread
    @Throws
    abstract suspend fun getChapterData(index: Int, reload: Boolean): String

    abstract fun expand(last: String): Boolean

    @WorkerThread
    @Throws
    protected abstract suspend fun posterBytes(): ByteArray?

    private var poster: Bitmap? = null

    init {
        ioSafe {
            poster = posterBytes()?.let { byteArray ->
                BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
            }
        }
    }

    fun poster(): Bitmap? {
        return poster
    }

    abstract fun author(): String?
}

class QuickBook(data: QuickStreamData) : AbstractBook() {
    @Volatile
    var data: QuickStreamData = data
        private set

    internal fun appendRefreshedChapters(fresh: QuickStreamData): QuickStreamData? {
        val updated = appendRefreshedChapters(data, fresh) ?: return null
        data = updated
        return updated
    }

    override fun chapterBrowserUrl(index: Int): String? =
        chapterBrowserUrlOrNull(data.data, index, ::resolveUrl)

    override fun playbackId(): String =
        ttsPlaybackBookKey("quick", data.meta.apiName, data.meta.author.orEmpty(), data.meta.name)

    override fun chapterId(index: Int): String = data.data[index].url

    override val id: Int = BookDownloader2Helper.generateId(
        apiName = data.meta.apiName,
        name = data.meta.name,
        author = data.meta.author
    )
    override val offset: Int = 0
    override fun resolveUrl(url: String): String {
        return Apis.getApiFromNameNull(data.meta.apiName)?.fixUrl(url) ?: url
    }

    override fun author(): String? {
        return data.meta.author
    }

    override val canReload = true

    override fun size(): Int {
        return data.data.size
    }

    override fun title(): String {
        return data.meta.name
    }

    override fun getChapterTitle(index: Int): UiText {
        return data.data[index].displayName.toUiText()
    }

    override fun getLoadingStatus(index: Int): String {
        return data.data[index].url
    }

    override suspend fun getChapterData(index: Int, reload: Boolean): String {
        val ctx = context ?: throw ErrorLoadingException("Invalid context")

        /**
         * Somewhat dirty to include it here, but it should work fine
         */
        val files = BookFileHandle(
            apiName = data.meta.apiName,
            author = data.meta.author,
            name = data.meta.name,
            fileDir = ctx.filesDir,
            cacheDir = ctx.cacheDir
        )
        files.directoryFile().mkdirs()
        val file = files.chapterFile(index)
        if (reload || !file.exists()) {
            val chapter = data.data[index]
            val api = Apis.getApiFromNameOrNull(data.meta.apiName)
                ?: throw ErrorLoadingException("No api")
            resetApiLastRequestTime(api = api, handle = null)
            val success = downloadChapter(
                files = files,
                api = api,
                chapterUrl = chapter.url,
                chapterName = chapter.name,
                chapterIndex = index,
            )
            if (!success) {
                throw ErrorLoadingException("Chapter failed")
            }
            BookState.updateDownloadState(id = files.id, notify = false) {
                copy(
                    downloadedChapters = downloadedChapters.copy().apply { set(index) },
                    pendingChapters = pendingChapters.copy().apply { clear(index) }
                )
            }
        }
        val text = file.readText()
        val newline = text.indexOf('\n')
        return text.substring(newline + 1)
    }

    override fun expand(last: String): Boolean {
        try {
            val elements =
                Jsoup.parse(last).allElements.filterNotNull()

            for (element in elements) {
                val href = element.attr("href") ?: continue

                val text =
                    element.ownText().replace(Regex("[\\[\\]().,|{}<>]"), "").trim()
                if (text.equals("next", true) || text.equals(
                        "next chapter",
                        true
                    ) || text.equals("next part", true)
                ) {
                    val name = RedditProvider.getName(href) ?: "Next"
                    data.data.add(ChapterData(name, href, null, null))
                    return true
                }
            }
        } catch (e: Exception) {
            logError(e)
        }
        return false
    }

    override suspend fun posterBytes(): ByteArray? {
        val poster = data.poster
        if (poster != null) {
            try {
                return MainActivity.app.get(poster).okhttpResponse.body.bytes()
            } catch (t: Throwable) {
                logError(t)
            }
        }
        return null
    }
}

class RegularBook(val data: EpubBook, private val sourceUri: String) : AbstractBook() {
    private val persistentId = epubPlaybackBookKey(data)
    override fun playbackId(): String = persistentId
    override fun legacyPlaybackIds(): List<String> = listOf(ttsPlaybackBookKey("epub", sourceUri))

    override fun chapterId(index: Int): String = allTocReferences[index].completeHref

    override val id: Int = BookReader.getId(data)
    override val offset: Int = BookReader.getOffset(data)

    private val spineIndexMap: Map<me.ag2s.epublib.domain.Resource?, Int> =
        data.spine.spineReferences.mapIndexed { index, ref -> ref.resource to index }.toMap()

    private fun getSpineIndex(res: me.ag2s.epublib.domain.Resource?): Int = spineIndexMap[res] ?: -1

    private val allTocReferences: List<TOCReference> = run {
        val flatTOC = mutableListOf<TOCReference>()
        fun flatten(refs: List<TOCReference>) {
            for (ref in refs) {
                if (getSpineIndex(ref.resource) == -1) continue

                val children = ref.children
                if (!children.isNullOrEmpty()) {
                    val childResources = children.mapNotNull { it.resource }.toSet()
                    if (ref.resource == null || !childResources.contains(ref.resource)) {
                        flatTOC.add(ref)
                    }
                    flatten(children)
                } else {
                    flatTOC.add(ref)
                }
            }
        }
        flatten(data.tableOfContents.tocReferences)

        val distinctTOC = flatTOC.distinctBy { getSpineIndex(it.resource) }
            .sortedBy { getSpineIndex(it.resource) }

        //this is to corrupted epubs
        if (distinctTOC.size <= 1) {
            data.spine.spineReferences
                .filter { it.isLinear }
                .mapIndexed { index, spineRef ->
                    val res = spineRef.resource
                    TOCReference(res.title ?: "Chapter ${index + 1}", res)
                }
        } else {
            val titleCounts = mutableMapOf<String, Int>()
            buildList {
                val firstSpineIdx = getSpineIndex(distinctTOC.firstOrNull()?.resource)
                // Some EPUBs, such as light novel EPUBs, have introductory images that aren't included in the TOC
                if (firstSpineIdx > 0) {
                    data.spine.getResource(0)?.let { firstSpineRes ->
                        add(TOCReference(data.title ?: "Cover", firstSpineRes))
                    }
                }
                addAll(distinctTOC)
            }.map { ref -> // Make each chapter title unique
                val rawTitle = ref.title ?: "Chapter"
                val count = (titleCounts[rawTitle] ?: 0) + 1
                titleCounts[rawTitle] = count
                if (count > 1) TOCReference(
                    rawTitle + "\u200B".repeat(count),
                    ref.resource,
                    ref.fragmentId,
                    ref.children
                )
                else ref

            }
        }
    }

    override val canReload = false

    override fun author(): String? {
        val author = data.metadata.authors.firstOrNull() ?: return null
        return listOfNotNull(author.firstname, author.lastname).joinToString(" ").ifBlank { null }
    }

    override fun loadImage(image: String): InputStream? {
        val decodedImage = try {
            URLDecoder.decode(image, "UTF-8")
        } catch (e: Exception) {
            image
        }
        val res = data.resources.resourceMap[decodedImage]
            ?: data.resources.resourceMap[image]
        return res?.inputStream
    }

    override fun size(): Int = allTocReferences.size

    override fun title(): String = data.title ?: "Unknown Book"

    override fun getChapterTitle(index: Int): UiText {
        return allTocReferences.getOrNull(index)?.title?.let(::chapterTitleText)?.toUiText()
            ?: txt(R.string.chapter_format, (index + 1).toString())
    }

    override fun getLoadingStatus(index: Int): String? = null

    private fun processResourceHtml(resource: org.jsoup.nodes.Document, basePath: String): String {
        resource.select("img, image").forEach { img ->
            val attrName = if (img.tagName() == "image") "xlink:href" else "src"
            var src = img.attr(attrName)
            if (src.isNotEmpty() && !src.startsWith("http") && !src.startsWith("data:")) {
                try {
                    val decodedSrc = URLDecoder.decode(src, "UTF-8")
                    src = resolveRelativePath(basePath, decodedSrc)
                } catch (e: Throwable) {
                    logError(e)
                }
            }
            val targetImg = if (img.tagName() == "image") {
                val newImg = resource.createElement("img")
                newImg.attr("src", src)
                img.replaceWith(newImg)
                newImg
            } else {
                img.attr("src", src)
                img
            }
            targetImg.before("<br/>")
            targetImg.after("<br/>")
        }
        return resource.body().html()
    }

    override suspend fun getChapterData(index: Int, reload: Boolean): String {
        val start = allTocReferences[index].resource
        val startIdx = data.spine.getResourceIndex(start)

        val end = allTocReferences.getOrNull(index + 1)?.resource
        val endIdx = data.spine.getResourceIndex(end)
        val builder = StringBuilder()

        val indices = if (endIdx != -1 && endIdx > startIdx) { //Normal epubs
            startIdx until endIdx
        } else if (startIdx != -1) { //when TOC order is different from Spine
            startIdx until (startIdx + 1)
        } else {
            IntRange.EMPTY
        }

        for (i in indices) {
            try {
                val ref = data.spine.spineReferences[i]

                // I have no idea, but nonlinear = stop?
                if (!ref.isLinear && i != startIdx) continue

                val html = ref.resource.reader.readText()
                val doc = Jsoup.parse(html)
                val basePath = ref.resource.href.substringBeforeLast("/", "")
                builder.append(processResourceHtml(doc, basePath))
            } catch (t: Throwable) {
                logError(t)
            }
        }

        //For corrupted EPUBs where the TOC contains orphaned resources.
        if (builder.isEmpty() && start != null) {
            try {
                val html = start.reader.readText()
                val doc = Jsoup.parse(html)
                val basePath = start.href.substringBeforeLast("/", "")
                builder.append(processResourceHtml(doc, basePath))
            } catch (t: Throwable) {
                logError(t)
            }
        }
        return builder.toString()
    }

    private fun resolveRelativePath(basePath: String, relativePath: String): String {
        val cleanRelative = relativePath.substringBefore("?").substringBefore("#")

        val fullPath = if (cleanRelative.startsWith("/") || basePath.isEmpty()) {
            cleanRelative
        } else {
            "$basePath/$cleanRelative"
        }

        val parts = fullPath.split("/")
        val resolvedParts = ArrayDeque<String>()

        for (part in parts) {
            when (part) {
                "", "." -> continue
                ".." -> if (resolvedParts.isNotEmpty()) resolvedParts.removeLast()
                else -> resolvedParts.addLast(part)
            }
        }
        return resolvedParts.joinToString("/")
    }

    override fun expand(last: String): Boolean = false

    override suspend fun posterBytes(): ByteArray? = data.coverImage?.data
}

class MLException(cause: Throwable) : Exception(cause)

data class LiveChapterData(
    val index: Int,
    /** Translated */
    val spans: List<TextSpan>,
    /** Translated */
    val rendered: Spanned,
    /** Non-Translated */
    val originalRendered: Spanned,
    /** Non-Translated */
    val originalSpans: ArrayList<TextSpan>,

    val title: UiText,
    val rawText: String,
    private val paragraphSource: LiveChapterData? = null,
    //val ttsLines: List<TTSHelper.TTSLine>
) {
    val originalPlainText: String = originalRendered.toString().trim()
    val wordCount: Int = countWords(rendered)

    private val paragraphPlan by lazy { paragraphFormatPlan(rendered) }
    private val joinedParagraphs by lazy {
        if (paragraphPlan.joins.isEmpty()) this
        else {
            val formatted = paragraphPlan.apply(rendered)
            copy(
                rendered = formatted,
                spans = parseTextToSpans(formatted, index),
                paragraphSource = this
            )
        }
    }

    internal fun paragraphs(join: Boolean): LiveChapterData {
        val source = paragraphSource ?: this
        return if (join) source.joinedParagraphs else source
    }

    internal fun sourceCharacter(character: Int): Int =
        paragraphSource?.paragraphPlan?.sourceCharacter(character) ?: character.coerceIn(
            0,
            rendered.length
        )

    internal fun displayCharacter(character: Int): Int =
        paragraphSource?.paragraphPlan?.displayCharacter(character) ?: character.coerceIn(
            0,
            rendered.length
        )

    internal val joinedSentences by lazy {
        paragraphSource?.paragraphPlan?.let { joinedSentenceRanges(rendered.toString(), it) }
            ?: emptyList()
    }

    internal fun scrollAt(character: Int) =
        ScrollIndex(index, spans.lastOrNull { it.start <= character }?.innerIndex ?: 0, character)

    // tts lines are lazy because not everyone uses tts
    val ttsLines by lazy {
        ttsParseText(rendered.substring(0, rendered.length), index)
    }
    internal val speechParagraphs by lazy { ttsParagraphRanges(rendered.toString()) }
}

data class ChapterUpdate(
    val data: ArrayList<SpanDisplay>,
    val seekToDesired: Boolean,
    // Keep speech parsing lazy; rule highlighting and playback use the exact same sentences.
    val ttsChapters: Map<Int, LiveChapterData> = emptyMap(),
)

data class ReaderChapterInfo(
    val index: Int,
    val title: UiText,
    val wordCount: Int?,
    val showingSummary: Boolean = false,
    val hasSummary: Boolean = false,
    val summaryTruncated: Boolean = false,
)

class ReadActivityViewModel : ViewModel() {
    lateinit var book: AbstractBook
    private lateinit var markwon: Markwon
    private lateinit var summaryRenderer: AiSummaryRenderer

    @Volatile
    private var isInApp: Boolean = true
    internal val followsBackgroundNarration: Boolean get() = !isInApp
    private var leftAppAt: ScrollIndex? = null
    internal val ttsRestorationTarget: TTSHelper.TTSLine?
        get() = ttsRestorationTarget(
            autoCenterTTS,
            currentTTSStatus,
            sentenceStarts.latest.value,
            _ttsLine.value
        )
    val translationManager = TranslationManager()

    fun leftApp() {
        scrollProgress.flush()
        synchronized(this) {
            leftAppAt = desiredIndex
            isInApp = false
        }
    }

    fun resumedApp() {
        val (leftAt, resumeAt) =
            synchronized(this) {
                isInApp = true
                (leftAppAt to desiredIndex).also { leftAppAt = null }
            }
        if (::ttsBookId.isInitialized) refreshPronunciationOverrides()

        // Running speech and paused selections restore centering after the chapter list is committed.
        // An ordinary bookmark seek would put the same sentence at the top and race that scroll.
        if (leftAt != null && resumeAt != null && leftAt != resumeAt) {
            if (ttsRestorationTarget != null) {
                updateReadArea()
            } else {
                scrollToDesired(resumeAt)
            }
        }
    }

    /** A sentence layout query may complete after resume; decide ownership when applying it. */
    internal fun followBackgroundNarration(position: ScrollIndex): Boolean = synchronized(this) {
        if (isInApp) return@synchronized false
        changeIndex(position, alsoTitle = false)
        true
    }

    //private lateinit var reducer: MarkwonReducer

    fun canReload(): Boolean {
        return book.canReload
    }

    fun chapterBrowserUrl(index: Int = currentIndex): String? =
        if (::book.isInitialized) book.chapterBrowserUrl(index) else null


    private val summaryChapterChanges = MutableStateFlow(0L)
    val summaryChapterSource = object : AiSummaryChapterSource {
        override val changes = summaryChapterChanges.asStateFlow()

        private fun sourceIndex(after: AiChapter): Int? {
            if (!::book.isInitialized || book.playbackId() != after.bookId) return null
            return (0 until book.size()).firstOrNull { book.chapterId(it) == after.chapterId }
        }

        override suspend fun next(after: AiChapter): AiNextSummaryChapter = chapterMutex.withLock {
            val index = sourceIndex(after) ?: return@withLock AiNextSummaryChapter.SourceChanged
            val next = index + 1
            if (next >= book.size()) return@withLock AiNextSummaryChapter.End
            val data = (chapterData[next] as? Resource.Success)?.value
            if (data != null) AiNextSummaryChapter.Loaded(summarySourceChapter(data))
            else AiNextSummaryChapter.Waiting(
                book.getChapterTitle(next).asStringNull(context) ?: ""
            )
        }

        override suspend fun loadedAfter(after: AiChapter): List<AiChapter> =
            chapterMutex.withLock {
                val index =
                    sourceIndex(after) ?: throw AiProviderException(AiFailure.SOURCE_CHANGED)
                buildList {
                    for (next in index + 1 until book.size()) {
                        val data = (chapterData[next] as? Resource.Success)?.value ?: break
                        add(summarySourceChapter(data))
                    }
                }
            }
    }

    /** Capture one original chapter atomically, independently of translated text and preloaded neighbors. */
    suspend fun summaryChapter(): AiChapter? = chapterMutex.withLock {
        if (!::book.isInitialized) return@withLock null
        val data = (chapterData[currentIndex] as? Resource.Success)?.value ?: return@withLock null
        summarySourceChapter(data)
    }

    fun isCurrentSummaryChapter(source: AiChapter): Boolean = ::book.isInitialized &&
            book.playbackId() == source.bookId && currentIndex in 0 until book.size() &&
            book.chapterId(currentIndex) == source.chapterId

    private fun summarySourceChapter(data: LiveChapterData) = AiChapter(
        book.playbackId(), book.chapterId(data.index),
        book.title(), data.title.asStringNull(context) ?: "", data.originalPlainText
    )

    private fun displayedChapter(data: LiveChapterData): LiveChapterData =
        (summaryTextViews.displayed(summarySourceChapter(data))?.content ?: data).paragraphs(
            joinBrokenParagraphs
        )

    private fun displayedWordCount(index: Int): Int? =
        (chapterData[index] as? Resource.Success)?.value?.let { displayedChapter(it).wordCount }
            ?: chapterWordCounts[index]

    private fun showingSummary(index: Int): Boolean =
        index in 0 until book.size() &&
                summaryTextViews.originalPosition(book.playbackId(), book.chapterId(index)) != null

    private fun stopNarrationForTextSwitch(index: Int) {
        if (currentIndex == index || _ttsLine.value?.index == index) {
            stopTTS()
            ttsSession?.interruptTTS()
            _ttsLine.postValue(null)
        }
    }

    suspend fun showSummary(source: AiChapter, output: AiSummaryOutput): Boolean =
        chapterMutex.withLock {
            if (!::book.isInitialized || book.playbackId() != source.bookId) return@withLock false
            val index =
                (0 until book.size()).firstOrNull { book.chapterId(it) == source.chapterId }
                    ?: return@withLock false
            val data = (chapterData[index] as? Resource.Success)?.value ?: return@withLock false
            if (data.originalPlainText != source.text || output.text.isBlank()) return@withLock false
            if (summaryTextViews.displayed(source)?.output == output) return@withLock true
            val content = summaryRenderer.chapter(data, output)
            val position =
                desiredIndex
                    ?.takeIf { it.index == index }
                    ?.let {
                        AiOriginalPosition(
                            it.innerIndex,
                            displayedChapter(data).sourceCharacter(it.char)
                        )
                    }
                    ?: AiOriginalPosition()
            summaryTextViews.show(source, output, content, position)
            stopNarrationForTextSwitch(index)
            if (currentIndex == index) {
                desiredTTSIndex = ScrollIndex(index, 0, 0)
                scrollToDesired(ScrollIndex(index, 0, 0))
            } else notifyChapterUpdate(index)
            true
        }

    suspend fun restoreOriginalChapter(): Boolean =
        chapterMutex.withLock {
            val data =
                (chapterData[currentIndex] as? Resource.Success)?.value ?: return@withLock false
            val position =
                summaryTextViews.restore(summarySourceChapter(data)) ?: return@withLock false
            stopNarrationForTextSwitch(data.index)
            val displayed = displayedChapter(data)
            val scroll = displayed.scrollAt(displayed.displayCharacter(position.character))
            desiredTTSIndex = scroll
            scrollToDesired(scroll)
            true
        }

    var mlSettings
        get() = getKey<MLSettings>(EPUB_CURRENT_ML, book.title()) ?: MLSettings(
            "en",
            "en",
            TranslatorAgents.OFFLINE
        )
        set(value) = setKey(EPUB_CURRENT_ML, book.title(), value)

    private val _chapterData: MutableLiveData<ChapterUpdate> =
        MutableLiveData<ChapterUpdate>(null)
    val chapter: LiveData<ChapterUpdate> = _chapterData

    // we use bool as we cant construct Nothing, does not represent anything
    val _loadingStatus: MutableLiveData<Resource<Boolean>> =
        MutableLiveData<Resource<Boolean>>(null)
    val loadingStatus: LiveData<Resource<Boolean>> = _loadingStatus

    private val _chaptersTitles: MutableLiveData<List<UiText>> =
        MutableLiveData<List<UiText>>(null)
    val chaptersTitles: LiveData<List<UiText>> = _chaptersTitles

    private val _title: MutableLiveData<String> =
        MutableLiveData<String>(null)
    val title: LiveData<String> = _title

    private val _chapterInfo = MutableLiveData<ReaderChapterInfo>()
    val chapterInfo: LiveData<ReaderChapterInfo> = _chapterInfo

    private val _bottomVisibility: MutableLiveData<Boolean> =
        MutableLiveData<Boolean>(false)
    val bottomVisibility: LiveData<Boolean> = _bottomVisibility

    private val _ttsStatus: MutableLiveData<TTSHelper.TTSStatus> =
        MutableLiveData<TTSHelper.TTSStatus>(TTSHelper.TTSStatus.IsStopped)
    val ttsStatus: LiveData<TTSHelper.TTSStatus> = _ttsStatus

    private val _ttsLine: MutableLiveData<TTSHelper.TTSLine?> =
        MutableLiveData<TTSHelper.TTSLine?>(null)
    val ttsLine: LiveData<TTSHelper.TTSLine?> = _ttsLine

    // Preserve speech starts across Home/return, independently of paused highlight selection.
    private val sentenceStarts = TTSSentenceStarts()
    internal val ttsSentenceStarting = sentenceStarts.latest

    private val _ttsProgress = MutableLiveData<TTSPlaybackProgress?>(null)
    val ttsProgress: LiveData<TTSPlaybackProgress?> = _ttsProgress

    /*  private val _orientation: MutableLiveData<OrientationType> =
          MutableLiveData<OrientationType>(null)
      val orientation: LiveData<OrientationType> = _orientation

      private val _backgroundColor: MutableLiveData<Int> =
          MutableLiveData<Int>(null)
      val backgroundColor: LiveData<Int> = _backgroundColor

      private val _textColor: MutableLiveData<Int> =
          MutableLiveData<Int>(null)
      val textColor: LiveData<Int> = _textColor

      private val _textSize: MutableLiveData<Int> =
          MutableLiveData<Int>(null)
      val textSize: LiveData<Int> = _textSize*/

    // private val _textFont: MutableLiveData<String> =
    //     MutableLiveData<String>(null)
    // val textFont: LiveData<String> = _textFont

    fun switchVisibility() {
        _bottomVisibility.postValue(!(_bottomVisibility.value ?: false))
    }


    private var chaptersTitlesInternal: ArrayList<UiText> = arrayListOf()

    var desiredIndex: ScrollIndex? = null
    var desiredTTSIndex: ScrollIndex? = null
    var chapterListReversed: Boolean = false

    private fun updateChapters() {
        for (idx in chaptersTitlesInternal.size until book.size()) {
            chaptersTitlesInternal.add(book.getChapterTitle(idx))
        }
        _chaptersTitles.postValue(chaptersTitlesInternal)
    }

    private val chapterMutex = Mutex()
    private val chapterExpandMutex = Mutex()

    private val requested: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    private val loading: HashSet<Int> = hashSetOf()
    private val chapterData = ConcurrentHashMap<Int, Resource<LiveChapterData>>()
    private val chapterWordCounts = ConcurrentHashMap<Int, Int>()
    private val summaryTextViews = AiChapterTextViews<LiveChapterData>()
    private val hasExpanded: HashSet<Int> = hashSetOf()

    @Volatile
    var currentIndex = Int.MIN_VALUE
        private set

    private fun publishChapterInfo() {
        val index = currentIndex
        val title = chaptersTitlesInternal.getOrNull(index) ?: return
        val source = (chapterData[index] as? Resource.Success)?.value?.let(::summarySourceChapter)
        val summary = source?.let { summaryTextViews.saved(it) }
        val info =
            ReaderChapterInfo(
                index,
                title,
                displayedWordCount(index),
                summary?.showing == true,
                summary != null,
                summary?.takeIf { it.showing }?.output?.truncated == true,
            )
        _chapterInfo.postValue(info)
    }


    /** lower padding for preloading current-chapterPaddingBottom*/
    private var initPaddingBottom = 1//these are to reduce loadings times
    private var chapterPaddingBottom: Int = 1

    /** upper padding, for preloading current+chapterPaddingTop */
    private var initPaddingTop = 1
    private var chapterPaddingTop: Int = 2

    fun reloadChapter(index: Int) = ioSafe {
        hasExpanded.clear() // will unfuck the rest
        val notify = chapterMutex.withLock {
            chapterData[index] is Resource.Failure
        }
        loadIndividualChapter(index, reload = true, notify = notify)
        updateReadArea(seekToDesired = false)
    }

    fun reTranslateChapter(index: Int) = ioSafe {
        hasExpanded.clear() // will unfuck the rest
        val notify = chapterMutex.withLock {
            chapterData[index] is Resource.Failure
        }
        loadIndividualChapter(index, reload = false, reTranslate = true, notify = notify)
        updateReadArea(seekToDesired = false)
    }

    fun reloadChapter() {
        reloadChapter(currentIndex)
    }

    fun refreshChapters() = ioSafe {
        hasExpanded.clear() // will unfuck the rest
        chapterMutex.withLock {
            chapterData.clear()
            summaryChapterChanges.update { it + 1 }
            chapterWordCounts.clear()
        }
        publishChapterInfo()
        _loadingStatus.postValue(Resource.Loading())
        loadIndividualChapter(currentIndex, reload = false, notify = true, postLoading = true)
        updateReadArea(seekToDesired = true)
    }

    private suspend fun updateIndexAsync(
        index: Int,
        notify: Boolean = true,
        postLoading: Boolean = false,
    ) {
        val range =
            if (!notify) (index - initPaddingBottom..index + initPaddingTop)
            else (index - chapterPaddingBottom..index + chapterPaddingTop)

        for (idx in range) {
            requested += idx
            loadIndividualChapter(idx, notify = notify, postLoading = postLoading)
        }

    }

    private fun updateIndex(index: Int) {
        val range = (index - chapterPaddingBottom..index + chapterPaddingTop)
        val needToLoad = range.any { !requested.contains(it) }
        if (needToLoad)
            ioSafe {
                updateIndexAsync(index)
            }
    }

    fun onScroll(visibility: ScrollVisibilityIndex?) {
        if (visibility == null || !isInApp || readerBackgroundWorkPending) return
        // dynamically increase padding in case of very small chapters with a maximum of 10 chapters
        val first = visibility.firstInMemory.index
        val last = visibility.lastInMemory.index
        chapterPaddingTop = minOf(10, maxOf(chapterPaddingTop, (last - first) + 1))

        val current = currentIndex

        val save = visibility.firstFullyVisible ?: visibility.firstInMemory
        val central = visibility.atScreenCenter ?: save
        // A central anchor must retain chapters still visible above it as well as below it.
        chapterPaddingBottom = minOf(10, maxOf(chapterPaddingBottom, central.index - first))
        desiredTTSIndex = visibility.firstFullyVisibleUnderLine?.toScroll()
        // Keep the top-line scroll bookmark so resume/rotation does not move the center to the top.
        changeIndex(save.toScroll(), alsoTitle = current != central.index, chapter = central.index)

        // update the read area if changed index
        if (current != central.index)
            updateReadArea()

        // load forwards and backwards
        updateIndex(visibility.firstInMemory.index)
        updateIndex(visibility.lastInMemory.index)
    }

    private fun chapterIdxToSpanDisplay(index: Int): List<SpanDisplay> {
        return when (val data = chapterData[index]) {
            null -> emptyList()
            is Resource.Loading -> {
                listOf<SpanDisplay>(LoadingSpanned(data.url, index))
            }

            is Resource.Success -> {
                displayedChapter(data.value).spans
            }

            is Resource.Failure -> listOf<SpanDisplay>(
                FailedSpanned(
                    reason = data.errorString.toUiText(),
                    index = index,
                    cause = data.cause
                )
            )
        }
    }

    // ChapterLoadSpanned(fromIndex, 0, index, text)
    private fun chapterIdxToSpanDisplayNextButton(index: Int, fromIndex: Int): SpanDisplay? {
        return chapterIdxToSpanDisplayNext(
            index,
            fromIndex
        ) { cIndex, innerIndex, loadIndex, name ->
            ChapterLoadSpanned(cIndex, innerIndex, loadIndex, name)
        }
    }

    private fun chapterIdxToSpanDisplayOverscrollButton(index: Int, fromIndex: Int): SpanDisplay? {
        return chapterIdxToSpanDisplayNext(
            index,
            fromIndex
        ) { cIndex, innerIndex, loadIndex, name ->
            ChapterOverscrollSpanned(cIndex, innerIndex, loadIndex, name)
        }
    }

    private fun chapterIdxToSpanDisplayNext(
        index: Int,
        fromIndex: Int,
        constructor: (Int, Int, Int, UiText) -> SpanDisplay
    ): SpanDisplay? {
        return when (val data = chapterData[index]) {
            is Resource.Loading -> LoadingSpanned(data.url, index)
            is Resource.Failure ->
                FailedSpanned(
                    reason = data.errorString.toUiText(),
                    index = index,
                    cause = data.cause
                )

            else -> chaptersTitlesInternal.getOrNull(index)
                ?.let { text -> constructor(fromIndex, 0, index, text) }
        }
    }

    private fun chapterHeader(index: Int, canReload: Boolean): ChapterStartSpanned {
        val source = (chapterData[index] as? Resource.Success)?.value?.let(::summarySourceChapter)
        val summary = source?.let { summaryTextViews.displayed(it) }
        return ChapterStartSpanned(
            index,
            0,
            chaptersTitlesInternal[index],
            canReload,
            displayedWordCount(index),
            showingSummary = summary != null,
            summaryTruncated = summary?.output?.truncated == true,
        )
    }

    private fun updateReadArea(seekToDesired: Boolean = false) {
        val cIndex = currentIndex
        val chapters = ArrayList<SpanDisplay>()
        val canReload = this.book.canReload
        when (readerType) {
            ReadingType.DEFAULT, ReadingType.INF_SCROLL -> {
                for (idx in cIndex - chapterPaddingBottom..cIndex + chapterPaddingTop) {
                    if (idx < chaptersTitlesInternal.size && idx >= 0)
                        chapters.add(
                            chapterHeader(idx, canReload)
                        )
                    chapters.addAll(chapterIdxToSpanDisplay(idx))
                }
            }

            ReadingType.BTT_SCROLL -> {
                chapterIdxToSpanDisplayNextButton(cIndex - 1, cIndex)?.let {
                    chapters.add(it)
                }

                chaptersTitlesInternal.getOrNull(cIndex)?.let {
                    chapters.add(chapterHeader(cIndex, canReload))
                }

                chapters.addAll(chapterIdxToSpanDisplay(cIndex))

                chapterIdxToSpanDisplayNextButton(cIndex + 1, cIndex)?.let {
                    chapters.add(it)
                }
            }

            ReadingType.OVERSCROLL_SCROLL -> {
                chapterIdxToSpanDisplayOverscrollButton(cIndex - 1, cIndex)?.let {
                    chapters.add(it)
                }

                chaptersTitlesInternal.getOrNull(cIndex)?.let {
                    chapters.add(chapterHeader(cIndex, canReload))
                }

                chapters.addAll(chapterIdxToSpanDisplay(cIndex))

                chapterIdxToSpanDisplayOverscrollButton(cIndex + 1, cIndex)?.let {
                    chapters.add(it)
                }
            }
        }

        val ttsChapters =
            chapters
                .filterIsInstance<TextSpan>()
                .map { it.index }
                .distinct()
                .mapNotNull { index ->
                    val chapter = chapterData[index]
                    if (chapter is Resource.Success) index to displayedChapter(chapter.value) else null
                }
                .toMap()
        _chapterData.postValue(
            ChapterUpdate(
                data = chapters,
                seekToDesired = seekToDesired,
                ttsChapters = ttsChapters
            )
        )
    }

    private fun notifyChapterUpdate(index: Int, seekToDesired: Boolean = false) {
        val cIndex = currentIndex
        if (cIndex - chapterPaddingBottom <= index && index <= cIndex + chapterPaddingTop) {
            updateReadArea(seekToDesired)
        }
    }

    private val markwonMutex = Mutex()

    @WorkerThread
    private suspend fun loadIndividualChapter(
        index: Int,
        reload: Boolean = false,
        notify: Boolean = true,
        reTranslate: Boolean = false,
        postLoading: Boolean = false,
    ) {
        if (index < 0) return

        // set loading and return early if already loading or return cache
        chapterMutex.withLock {
            if (loading.contains(index)) return
            if (!reload && !reTranslate && chapterData.containsKey(index)) {
                return
            }

            loading += index
            chapterWordCounts.remove(index)
            chapterData[index] = Resource.Loading(null)
            if (notify) notifyChapterUpdate(index)
        }
        if (index == currentIndex) publishChapterInfo()

        // we check for out of bounds and if it is out of bounds then try to expand it (Reddit next)
        // we lock it here to prevent duplicate loading when init
        chapterExpandMutex.withLock {
            val preSize = book.size()
            while (index >= book.size()) {
                // will only expand once per session per chapter
                if (hasExpanded.contains(book.size())) break
                hasExpanded += book.size()

                try {
                    // we assume that the text is cached
                    book.expand(book.getChapterData(book.size() - 1, reload = false))
                } catch (t: Throwable) {
                    logError(t)
                }
            }
            if (preSize != book.size()) updateChapters()

            // Keep the end check synchronized with appending refreshed chapters.
            if (index >= book.size()) {
                chapterMutex.withLock {
                    // only push one no more chapters
                    if (index == book.size()) {
                        chapterData[index] =
                            Resource.Failure(
                                null,
                                context?.getString(R.string.no_more_chapters) ?: "ERROR"
                            )
                    } else {
                        chapterData.remove(index)
                    }
                    loading -= index
                    if (notify) notifyChapterUpdate(index)
                }
                return
            }
        }

        // we have verified we are within bounds, then set the loading to the index url
        chapterMutex.withLock {
            chapterData[index] = Resource.Loading(book.getLoadingStatus(index))
            if (notify) notifyChapterUpdate(index)
        }

        // load the data and precalculate everything needed
        try {
            val data = safeApiCall {
                book.getChapterData(index, reload)
            }.map { text ->
                val settings = context?.let { AppSettings(it) }
                val rawText = preParseHtml(text, settings?.reader?.authorNotes?.get() ?: false)
                // val renderedBuilder = SpannableStringBuilder()
                // val lengths : IntArray
                // val nodes : Array<Node>
                val parsed: Node
                var rendered: Spanned
                val originalRendered: Spanned
                val originalSpans: ArrayList<TextSpan>
                var spans: ArrayList<TextSpan>

                markwonMutex.withLock {
                    parsed = markwon.parse(rawText)
                    rendered = markwon.render(parsed)

                    spans = parseTextToSpans(rendered, index)
                    originalSpans = spans
                    originalRendered = rendered

                    val asyncDrawables = rendered.getSpans<AsyncDrawableSpan>()
                    for (async in asyncDrawables) {
                        async.drawable.result =
                            book.loadImageBitmap(async.drawable.destination)?.toDrawable(
                                Resources.getSystem()
                            )
                    }

                    // translation may strip stuff, idk how to solve that in a clean way atm
                    translate(
                        rendered,
                        spans
                    ) { (progressChapter, progressInnerIndex, progressInnerTotal) ->
                        val progressText =
                            "${context?.getString(R.string.translating)} ${
                                book.getChapterTitle(
                                    progressChapter
                                )
                            } ($progressInnerIndex/$progressInnerTotal)"
                        if (postLoading) {
                            _loadingStatus.postValue(Resource.Loading(progressText))
                        } else {
                            chapterMutex.withLock {
                                chapterData[index] =
                                    Resource.Loading(progressText)
                                if (notify) notifyChapterUpdate(index)
                            }
                        }
                    }.let { (mlRender, mlSpans) ->
                        rendered = mlRender
                        spans = mlSpans
                    }
                }

                LiveChapterData(
                    index = index,
                    rendered = rendered,
                    spans = spans,
                    originalRendered = originalRendered,
                    originalSpans = originalSpans,
                    rawText = rawText,
                    title = book.getChapterTitle(index),
                )
            }

            // set the data and return
            chapterMutex.withLock {
                chapterData[index] = data
                if (data is Resource.Success) chapterWordCounts[index] = data.value.wordCount
            }
        } catch (t: Throwable) {
            // Tasks.await may throw
            chapterMutex.withLock {
                chapterData[index] = throwableToResource(t)
            }
        } finally {
            chapterMutex.withLock {
                loading -= index
                if (notify) notifyChapterUpdate(index)
            }
            summaryChapterChanges.update { it + 1 }
            if (index == currentIndex) publishChapterInfo()
        }
    }

    private fun hashString(text: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(text)
        val sb = StringBuilder()
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    private fun getFinalTranslatedText(
        spans: ArrayList<TextSpan>,
        translatedLines: List<String>
    ): Pair<SpannableStringBuilder, ArrayList<TextSpan>> {
        val builder = SpannableStringBuilder()
        val out = ArrayList<TextSpan>()
        spans.forEachIndexed { i, originalSpan ->
            val hasImage = originalSpan.text.getSpans<AsyncDrawableSpan>().isNotEmpty()
            val finalText =
                if (hasImage)
                    originalSpan.text
                else
                    (translatedLines.getOrNull(i) ?: return@forEachIndexed).toSpanned()
            val start = builder.length
            builder.append(finalText)
            val end = builder.length
            builder.append('\n')
            out.add(TextSpan(finalText, start, end, originalSpan.index, originalSpan.innerIndex))
        }
        return builder to out
    }


    @Throws(MLException::class)
    private suspend fun translate(
        text: Spanned,
        spans: ArrayList<TextSpan>,
        loading: suspend (Triple<Int, Int, Int>) -> Unit
    ): Pair<Spanned, ArrayList<TextSpan>> {
        try {
            val currentSettings = mlSettings
            if (spans.isEmpty() || currentSettings.isInvalid()) return text to spans
            val textHash = hashString(
                text.trim().toString().toByteArray()
            )
            val agentSuffix = currentSettings.agent.title.ifEmpty { TranslatorAgents.OFFLINE.title }

            //the file
            val filePrefix =
                "ml_${textHash}.${currentSettings.from}_to_${currentSettings.to}.$agentSuffix"

            // read from cache if it exists
            // we assume that parseTextToSpans is equivalent from restoring from the builder
            // aka out == parseTextToSpans(builder)
            val cachedData = safe {
                context?.cacheDir?.let { dir ->
                    val cache = File(dir, "$filePrefix.txt")
                    if (cache.exists()) {
                        Log.i(TAG, "Cache exists for $filePrefix")
                        val lines = cache.readLines()
                        val (builder, out) = getFinalTranslatedText(spans, lines)
                        return@safe builder to out
                    }
                }
                return@safe null
            }
            if (cachedData != null) return cachedData


            val translatedList = translationManager.translate(
                textList = spans.map { it.text.toString() },
                from = currentSettings.from,
                to = currentSettings.to,
                agent = currentSettings.agent,
                progress = { progress, total ->
                    loading.invoke(Triple(spans[0].index, progress, total))
                }
            )

            val (builder, out) = getFinalTranslatedText(spans, translatedList)

            // atomically write the file by rename
            safe {
                context?.cacheDir?.let {
                    val cache = File(it, "$filePrefix.tmp")
                    cache.writeText(builder.toString())
                    safe { File(it, "$filePrefix.txt").delete() } // just in case
                    cache.renameTo(File(it, "$filePrefix.txt"))
                }
            }

            return builder to out
        } catch (t: Throwable) {
            throw MLException(t)
        }
    }

    @Throws
    suspend fun requireMLDownload(): Boolean {
        val settings = MLSettings(from = mlFromLanguage, to = mlToLanguage, agent = currentAgent)
        if (settings.isInvalid() || settings.agent != TranslatorAgents.OFFLINE) {
            return false
        }
        return !translationManager.isModelDownloaded(settings.from, settings.to)
    }

    fun applyMLSettings(allowDownload: Boolean = true) = ioSafe {
        val settings = MLSettings(from = mlFromLanguage, to = mlToLanguage, agent = currentAgent)
        if (settings.isValid() && allowDownload && safeAsync { requireMLDownload() } == true) {
            _loadingStatus.postValue(Resource.Loading("Downloading language"))
        }
        initMLFromSettings(settings, allowDownload)
        reloadMLForAllChapters()
    }

    private suspend fun reloadMLForAllChapters() {
        _loadingStatus.postValue(Resource.Loading(context?.getString(R.string.translating)))
        chapterMutex.withLock {
            val cIndex = currentIndex
            val lower = cIndex - chapterPaddingBottom
            val upper = cIndex + chapterPaddingTop

            val keys =
                chapterData.keys.toTypedArray() // deep copy it to avoid ConcurrentModificationException

            // remove all irrelevant cache so we do not translate outdated shit
            for (key in keys) {
                if (key < lower || key > upper) {
                    chapterData.remove(key)
                }
            }

            // update the rem cache
            for (entry in chapterData.entries) {
                val value = entry.value
                if (value !is Resource.Success) continue
                val success = value.value

                try {
                    translate(
                        success.originalRendered,
                        success.originalSpans
                    ) { (progressChapter, progressInnerIndex, progressInnerTotal) ->
                        _loadingStatus.postValue(
                            Resource.Loading(
                                "${context?.getString(R.string.translating)} ${
                                    book.getChapterTitle(
                                        progressChapter
                                    )
                                } ($progressInnerIndex/$progressInnerTotal)"
                            )
                        )
                    }.let { (mlRender, mlSpans) ->
                        entry.setValue(
                            Resource.Success(
                                success.copy(
                                    rendered = mlRender,
                                    spans = mlSpans,
                                )
                            )
                        )
                    }
                } catch (t: Throwable) {
                    entry.setValue(
                        throwableToResource(t)
                    )
                }
            }
        }

        // update what we have read
        updateReadArea()
        //refreshChapters()
    }

    private suspend fun initMLFromSettings(settings: MLSettings, allowDownload: Boolean) {
        try {
            translationManager.release()

            if (settings.isValid() && settings.agent == TranslatorAgents.OFFLINE) {
                translationManager.prepareModel(
                    settings.from,
                    settings.to,
                    downloadIfNeeded = allowDownload
                )
            }
            mlSettings = settings
        } catch (_: TimeoutException) {
            showToast(R.string.unable_to_download_language)
            translationManager.release()
        } catch (t: Throwable) {
            logError(t)
        }
    }

    @Volatile
    private var readerBackgroundWorkPending = false
    private var refreshSavedChapterList = false

    /** Called after the first list has been committed and its saved scroll position restored. */
    fun onReaderContentDisplayed(): Boolean {
        if (!readerBackgroundWorkPending) return false
        readerBackgroundWorkPending = false
        val startIndex = currentIndex
        viewModelScope.launch(Dispatchers.IO) { updateIndexAsync(startIndex) }
        if (refreshSavedChapterList) {
            (book as? QuickBook)?.let { quickBook ->
                viewModelScope.launch(Dispatchers.IO) { refreshSavedChapters(quickBook) }
            }
        }
        return true
    }

    private suspend fun refreshSavedChapters(quickBook: QuickBook) {
        val saved = quickBook.data
        val sourceUrl = saved.sourceUrl ?: return
        try {
            val response =
                Apis.getApiFromName(saved.meta.apiName).load(sourceUrl, allowCache = false)
            currentCoroutineContext().ensureActive()
            val fresh =
                ((response as? Resource.Success)?.value as? StreamResponse)
                    ?.quickStreamData(saved.meta.apiName)
                    ?.copy(sourceUrl = sourceUrl) ?: return
            val updated =
                chapterExpandMutex.withLock {
                    val previousSize = quickBook.size()
                    val appended = quickBook.appendRefreshedChapters(fresh) ?: return@withLock null
                    chapterMutex.withLock {
                        // Discard an old end-of-book failure so newly appended chapters can load.
                        chapterData.keys.filter { it >= previousSize }
                            .forEach { chapterData.remove(it) }
                        requested.removeAll { it >= previousSize }
                        hasExpanded.remove(previousSize)
                    }
                    updateChapters()
                    summaryChapterChanges.update { it + 1 }
                    updateReadArea()
                    appended
                } ?: return
            try {
                context?.quickStreamCache()?.save(updated)
            } catch (error: IOException) {
                logError(error)
            }
            if (currentIndex >= saved.data.lastIndex) updateIndex(currentIndex)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logError(error)
        }
    }

    fun init(intent: Intent?, context: ReadActivity2) = ioSafe {
        refreshSavedChapterList = intent?.getBooleanExtra(EXTRA_REFRESH_CHAPTER_LIST, false) == true
        _loadingStatus.postValue(Resource.Loading())
        initTTSSession(context)

        val loadedBook = safeApiCall {
            if (intent == null) throw ErrorLoadingException("No intent")

            val data = intent.data ?: throw ErrorLoadingException("Empty intent")
            val isFromEpub = intent.type != "quickstream"

            val epub = if (isFromEpub) {
                val fd = context.contentResolver.openFileDescriptor(data, "r")
                    ?: throw ErrorLoadingException("Unable to open file descriptor")
                val zipFile = AndroidZipFile(fd, "")
                val book = EpubReader().readEpubLazy(zipFile, "utf-8")
                RegularBook(book, data.toString())
            } else {
                val input = context.contentResolver.openInputStream(data)
                    ?: throw ErrorLoadingException("Empty data")
                QuickBook(DataStore.mapper.readValue(input.reader().readText()))
            }

            if (epub.size() <= 0) {
                throw ErrorLoadingException("Empty book, failed to parse ${intent.type}")
            }
            epub
        }

        when (loadedBook) {
            is Resource.Success -> {
                init(loadedBook.value, context)

                initMLFromSettings(mlSettings, false)

                // cant assume we know a chapter max as it can expand

                val savedBookmark = getKey<ReaderBookmark>(EPUB_READER_BOOKMARK, book.playbackId())
                val savedChapter =
                    savedBookmark?.resolveChapter((0 until book.size()).map(book::chapterId))
                val desiredChapterIndex = savedChapter ?: legacyReaderChapter(
                    getKey<Int>(EPUB_CURRENT_POSITION, book.title()),
                    getKey<String>(EPUB_CURRENT_POSITION_CHAPTER, book.title()),
                    (0 until book.size()).map { book.getChapterTitle(it).asString(context) },
                )
                val loadedChapterIndex =
                    maxOf(desiredChapterIndex, 0)

                // we the current loaded thing here, but because loadedChapter can be >= book.size (expand) we have to check
                if (loadedChapterIndex < book.size()) {
                    _loadingStatus.postValue(
                        Resource.Loading(
                            book.getLoadingStatus(
                                loadedChapterIndex
                            )
                        )
                    )
                }

                currentIndex = loadedChapterIndex
                requested += loadedChapterIndex
                loadIndividualChapter(loadedChapterIndex, notify = false, postLoading = true)

                if (book.size() <= 0) {
                    _loadingStatus.postValue(
                        Resource.Failure(
                            null,
                            "Invalid chapter data when trying to load chapter $loadedChapterIndex when the book only has ${book.size()} chapters"
                        )
                    )
                    return@ioSafe
                }

                // if we are reading a book that sub/resize for some reason, this will clamp it into the correct range
                if (loadedChapterIndex >= book.size()) {
                    currentIndex = book.size() - 1
                    requested += currentIndex
                    loadIndividualChapter(currentIndex, notify = false, postLoading = true)
                    showToast("Resize $loadedChapterIndex -> $currentIndex", Toast.LENGTH_LONG)
                }

                val sourceChar =
                    savedBookmark?.character?.takeIf { savedChapter != null } ?: getKey(
                        EPUB_CURRENT_POSITION_SCROLL_CHAR, book.title()
                    ) ?: 0
                val char = chapterMutex.withLock {
                    (chapterData[currentIndex] as? Resource.Success)?.value?.let {
                        displayedChapter(it).displayCharacter(sourceChar)
                    }
                } ?: sourceChar
                val innerIndex = innerCharToIndex(currentIndex, char) ?: 0

                // don't update as you want to seek on update
                changeIndex(ScrollIndex(currentIndex, innerIndex, char))

                // Publish the resumed chapter before any neighbor fetch can delay or replace its initial seek.
                readerBackgroundWorkPending = true
                updateReadArea(seekToDesired = true)

                /*_loadingStatus.postValue(
                    Resource.Success(true)
                )*/
            }

            is Resource.Failure -> {
                _loadingStatus.postValue(
                    Resource.Failure(
                        loadedBook.cause,
                        loadedBook.errorString
                    )
                )
            }

            else -> throw NotImplementedError()
        }
    }

    fun init(book: AbstractBook, context: Context) {
        this.book = book
        summaryRenderer = AiSummaryRenderer(context.applicationContext)
        summaryChapterChanges.update { it + 1 }
        ttsBookId = book.playbackId()
        val prefs = context.getSharedPrefs()
        val migration = prefs.edit()
        synchronized(ttsOverrideWriteLock) {
            migrateReaderPreferences(
                ttsBookId, book.legacyPlaybackIds(),
                read = { prefs.getString(it, null) },
                write = { key, value -> migration.putString(key, value) },
            )
            migration.apply()
        }
        runCatching {
            TTSOverrideImportStore(context, ttsBookId).register(
                TTSOverrideBookInfo(
                    ttsBookId, book.title(), book.author(),
                    (book as? QuickBook)?.data?.meta?.apiName ?: "EPUB", book.legacyPlaybackIds(),
                )
            )
        }.onFailure(::logError)
        refreshPronunciationOverrides()
        ttsBookmark = getKey<TTSPlaybackBookmark>(EPUB_TTS_POSITION, ttsBookId)
        _title.postValue(book.title())

        updateChapters()
        val imageLoader: ImageLoader = SingletonImageLoader.get(context)

        val coilStore = object : CoilStore {
            override fun load(drawable: AsyncDrawable): ImageRequest {
                val newUrl = drawable.destination.substringAfter("&url=")
                val url =
                    book.resolveUrl(
                        if (newUrl.length > 8) { // we assume that it is not a stub url by length > 8
                            URLDecoder.decode(newUrl)
                        } else {
                            drawable.destination
                        }
                    )

                return ImageRequest.Builder(context)
                    .data(url)
                    .build()
            }

            override fun cancel(disposable: Disposable) {
                disposable.dispose()
            }
        }

        markwon = Markwon.builder(context)
            .usePlugin(HtmlPlugin.create { plugin -> plugin.excludeDefaults(false) })
            .usePlugin(CoilImagesPlugin.create(context, coilStore, imageLoader))
            .usePlugin(object :
                AbstractMarkwonPlugin() {
                override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                    builder.imageSizeResolver(object : ImageSizeResolver() {
                        override fun resolveImageSize(drawable: AsyncDrawable): Rect {
                            return drawable.result.bounds
                        }
                    })
                }
            })
            .usePlugin(SoftBreakAddsNewLinePlugin.create())
            .build()
        //reducer = MarkwonReducer.directChildren()
    }

    // ========================================  TTS STUFF ========================================

    var ttsSession: TTSSession? = null

    private val speechPlans = TTSSpeechPlans()

    private data class SpeechCacheEntry(
        val state: Pair<String, String?>,
        val lines: List<TTSPreparedSentence>
    )

    private val speechChapterCache = java.util.IdentityHashMap<LiveChapterData, SpeechCacheEntry>()
    internal val hasSpeechOverrides: Boolean get() = speechPlans.hasRules
    internal val pronunciationOverridesLive = MutableLiveData<List<TTSWordOverride>>(emptyList())

    internal fun pronunciationOverrideCollections(): TTSOverrideCollections =
        TTSOverrideCollections(
            global = getKey<TTSWordOverrides>(EPUB_TTS_WORD_OVERRIDES)?.rules.orEmpty(),
            local =
                if (::ttsBookId.isInitialized) getKey<TTSWordOverrides>(
                    ttsLocalOverrideKey(
                        ttsBookId
                    )
                )?.rules.orEmpty()
                else emptyList(),
        )

    internal fun pronunciationImportStore(): TTSOverrideImportStore? {
        if (!::ttsBookId.isInitialized) return null
        return context?.let {
            TTSOverrideImportStore(
                it,
                ttsBookId,
                ::refreshPronunciationOverrides
            )
        }
    }

    internal fun updatePronunciationOverrides(collections: TTSOverrideCollections) {
        if (!::ttsBookId.isInitialized) return
        val appContext = context ?: return
        // Persist both scopes together so a transfer cannot lose a rule between writes.
        synchronized(ttsOverrideWriteLock) {
            appContext.getSharedPrefs().edit()
                .putString(
                    EPUB_TTS_WORD_OVERRIDES,
                    DataStore.mapper.writeValueAsString(TTSWordOverrides(collections.global))
                )
                .putString(
                    ttsLocalOverrideKey(ttsBookId),
                    DataStore.mapper.writeValueAsString(TTSWordOverrides(collections.local))
                )
                .apply()
        }
        val rules = collections.effectiveRules()
        speechPlans.update(rules)
        pronunciationOverridesLive.value = rules
    }

    private fun refreshPronunciationOverrides() {
        val rules = pronunciationOverrideCollections().effectiveRules()
        speechPlans.update(rules)
        pronunciationOverridesLive.postValue(rules)
    }

    internal fun speechParagraph(
        data: LiveChapterData,
        range: TTSParagraphRange
    ): TTSSpeechParagraph =
        speechPlans.paragraph(
            data.rendered.substring(range.start, range.end), range.start, data.index,
            data.ttsLines.filter { it.startChar >= range.start && it.endChar <= range.end })

    private fun preparedSpeech(data: LiveChapterData): List<TTSPreparedSentence> {
        val state = speechPlans.stateKey
        synchronized(speechChapterCache) {
            speechChapterCache[data]?.takeIf { it.state == state }?.let { return it.lines }
        }
        val lines = data.speechParagraphs.flatMap { speechParagraph(data, it).sentences }
        if (state == speechPlans.stateKey) synchronized(speechChapterCache) {
            if (speechChapterCache.size >= 6 && !speechChapterCache.containsKey(data))
                speechChapterCache.remove(speechChapterCache.keys.first())
            speechChapterCache[data] = SpeechCacheEntry(state, lines)
        }
        return lines
    }

    internal fun overrideMatches(
        data: LiveChapterData,
        start: Int,
        end: Int
    ): List<TTSOverrideMatch> =
        if (!hasSpeechOverrides) emptyList() else data.speechParagraphs
            .filter { it.start < end && it.end > start }
            .flatMap { speechParagraph(data, it).preview.matches }
            .mapNotNull {
                val left = maxOf(start, it.start)
                val right = minOf(end, it.end)
                if (right > left) TTSOverrideMatch(left - start, right - start) else null
            }

    internal fun pronunciationPreviewContext(): TTSOverridePreviewContext {
        val line = ttsLine.value.takeIf { currentTTSStatus != TTSHelper.TTSStatus.IsStopped }
        val position = line?.let { ScrollIndex(it.index, 0, it.startChar) }
            ?: desiredTTSIndex ?: desiredIndex ?: return TTSOverridePreviewContext()
        val source = (chapterData[position.index] as? Resource.Success)?.value
            ?: return TTSOverridePreviewContext(line?.speakOutMsg.orEmpty())
        val data = displayedChapter(source)
        return ttsOverridePreviewContext(
            data.rendered.toString(), position.char,
            line?.let { TTSOverrideMatch(it.startChar, it.endChar) })
    }

    private lateinit var ttsBookId: String
    @Volatile
    private var ttsBookmark: TTSPlaybackBookmark? = null
    @Volatile
    private var resumeTTSPosition = true
    @Volatile
    private var ttsStartIndex: ScrollIndex? = null

    private fun initTTSSession(context: Context) {
        refreshPronunciationOverrides()
        runOnMainThread {
            val session = TTSSession(context, ::parseAction, ttsPlaybackControl)
            ttsSession = session
            // Warm up silently while the book loads; reading and warm-up share the same engine.
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    session.requireTTS()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    logError(error)
                }
            }
        }
    }

    private val ttsPlaybackControl = TTSPlaybackControl()

    @Volatile
    private var _currentTTSStatus: TTSHelper.TTSStatus = TTSHelper.TTSStatus.IsStopped
    var currentTTSStatus: TTSHelper.TTSStatus
        get() = _currentTTSStatus
        set(value) = synchronized(this@ReadActivityViewModel) {
            val previous = _currentTTSStatus
            _currentTTSStatus = value
            if (value == TTSHelper.TTSStatus.IsStopped) {
                speechPlans.clear()
                pronunciationOverridesLive.postValue(speechPlans.rules)
                ttsPlaybackControl.reset()
                sentenceStarts.clear()
                _ttsProgress.postValue(null)
            } else ttsPlaybackControl.signal()
            playDummySound()
            _ttsStatus.postValue(value)
            if (previous == TTSHelper.TTSStatus.IsStopped && value == TTSHelper.TTSStatus.IsRunning) {
                startTTSWorker()
            }
            TTSNotifications.updatePlaybackState(value)
        }

    fun stopTTS() {
        currentTTSStatus = TTSHelper.TTSStatus.IsStopped
    }

    fun setTTSLanguage(locale: Locale?) {
        ttsSession?.setLanguage(locale)
    }

    fun setTTSVoice(voice: Voice?) {
        ttsSession?.setVoice(voice)
    }

    fun pauseTTS() {
        val ttsSession = ttsSession ?: return
        if (!ttsSession.ttsInitialized()) return
        if (currentTTSStatus == TTSHelper.TTSStatus.IsRunning) {
            currentTTSStatus = TTSHelper.TTSStatus.IsPaused
        }
    }

    internal fun pauseForTTSPreview() {
        if (currentTTSStatus == TTSHelper.TTSStatus.IsRunning) {
            currentTTSStatus = TTSHelper.TTSStatus.IsPaused
            ttsSession?.interruptTTS()
        }
    }

    fun startTTS(fromVisibleText: Boolean = false) {
        synchronized(this) {
            if (!::book.isInitialized || !::ttsBookId.isInitialized) return
            if (currentTTSStatus == TTSHelper.TTSStatus.IsStopped) {
                resumeTTSPosition = !fromVisibleText
                ttsStartIndex = desiredTTSIndex ?: desiredIndex
            }
            currentTTSStatus = TTSHelper.TTSStatus.IsRunning
        }
    }

    fun forwardsTTS() {
        skipTTS(1)
    }

    fun backwardsTTS() {
        skipTTS(-1)
    }

    private fun skipTTS(offset: Int) {
        synchronized(this) {
            if (ttsSession?.ttsInitialized() != true || currentTTSStatus == TTSHelper.TTSStatus.IsStopped) return
            ttsPlaybackControl.skip(offset)
        }
    }

    fun playTTS() {
        startTTS()
    }

    fun pausePlayTTS() {
        if (currentTTSStatus == TTSHelper.TTSStatus.IsRunning) {
            currentTTSStatus = TTSHelper.TTSStatus.IsPaused
        } else if (currentTTSStatus == TTSHelper.TTSStatus.IsPaused) {
            currentTTSStatus = TTSHelper.TTSStatus.IsRunning
        }
    }

    fun isTTSRunning(): Boolean {
        return currentTTSStatus == TTSHelper.TTSStatus.IsRunning
    }


    private val ttsThreadMutex = Mutex()

    fun startTTSWorker() = ioSafe {
        TTSNotificationService.start(this@ReadActivityViewModel, context ?: return@ioSafe)
    }

    suspend fun startTTSThread() = coroutineScope {
        val ttsSession = ttsSession ?: return@coroutineScope
        try {
            val ttsStartTime = SystemClock.elapsedRealtime()
            var ttsEndTime = ttsStartTime + ttsTimer
            val ttsHasTimer = ttsEndTime > ttsStartTime
            var pausedSince: Long? = null

            fun accountForPause() {
                if (currentTTSStatus == TTSHelper.TTSStatus.IsPaused) {
                    if (pausedSince == null) pausedSince = SystemClock.elapsedRealtime()
                } else {
                    pausedSince?.let { ttsEndTime += SystemClock.elapsedRealtime() - it }
                    pausedSince = null
                }
            }

            if (ttsThreadMutex.isLocked) return@coroutineScope
            ttsThreadMutex.withLock {
                ttsSession.register()
                ttsSession.setSpeed(ttsSpeed)
                ttsSession.setPitch(ttsPitch)

                suspend fun awaitLines(chapter: Int): List<TTSPreparedSentence>? {
                    loadIndividualChapter(chapter)
                    while (isActive && currentTTSStatus != TTSHelper.TTSStatus.IsStopped) {
                        when (val data = chapterMutex.withLock { chapterData[chapter] }) {
                            is Resource.Success -> return preparedSpeech(displayedChapter(data.value))
                            is Resource.Loading -> delay(100)
                            is Resource.Failure -> {
                                showToast(data.errorString)
                                return null
                            }

                            null -> {
                                showToast(R.string.got_null_data)
                                return null
                            }
                        }
                    }
                    return null
                }

                val visible = ttsStartIndex ?: desiredTTSIndex ?: desiredIndex
                val bookmark =
                    ttsBookmark?.takeIf {
                        resumeTTSPosition &&
                                !showingSummary(visible?.index ?: currentIndex) &&
                                summaryTextViews.originalPosition(
                                    book.playbackId(),
                                    it.chapterId
                                ) == null
                    }

                fun bookmarkedChapter(): Int? =
                    bookmark?.resolveChapter((0 until book.size()).map { book.chapterId(it) })

                var resumeChapter = bookmarkedChapter()
                if (
                    bookmark != null &&
                    resumeChapter == null &&
                    bookmark.chapter >= book.size() &&
                    bookmark.sentence >= 0 &&
                    bookmark.chapterId.isNotBlank()
                ) {
                    // Some providers discover their following chapters only as they are loaded.
                    loadIndividualChapter(bookmark.chapter, notify = false)
                    resumeChapter = bookmarkedChapter()
                }

                var index =
                    resumeChapter ?: visible?.index?.coerceIn(0, book.size() - 1) ?: return@withLock
                val initialLines = awaitLines(index) ?: return@withLock
                var ttsInnerIndex = if (resumeChapter != null) {
                    chapterMutex.withLock {
                        val data = (chapterData[index] as? Resource.Success)?.value
                        if (data == null) bookmark?.resolvePrepared(initialLines) { it }
                            ?: initialLines.size
                        else {
                            val displayed = displayedChapter(data)
                            val migrated = bookmark?.let { saved ->
                                if (saved.character != null) saved else saved.copy(
                                    character =
                                        legacyTtsSentenceCharacter(
                                            data.rendered.toString(),
                                            saved.sentence
                                        )
                                )
                            }
                            migrated?.resolvePrepared(initialLines, displayed::displayCharacter)
                                ?: initialLines.size
                        }
                    }
                } else {
                    initialLines.atSource(visible?.char ?: 0) ?: initialLines.size
                }

                if (resumeChapter != null) {
                    initialLines.getOrNull(ttsInnerIndex)?.source?.let { line ->
                        val inner = innerCharToIndex(index, line.startChar) ?: 0
                        desiredTTSIndex = ScrollIndex(index, inner, line.startChar)
                        val restored = ScrollIndex(index, inner, line.startChar)
                        if (autoCenterTTS) {
                            // Publish the restored chapter without first pinning its sentence to the top.
                            changeIndex(restored)
                            updateReadArea()
                        } else scrollToDesired(restored)
                    }
                }

                suspend fun savePosition(chapter: Int, prepared: TTSPreparedSentence) {
                    if (showingSummary(chapter)) return
                    val line = prepared.source
                    val data = chapterMutex.withLock {
                        if (currentTTSStatus == TTSHelper.TTSStatus.IsStopped) return
                        (chapterData[chapter] as? Resource.Success)?.value
                    } ?: return
                    val displayed = displayedChapter(data)
                    val character = displayed.sourceCharacter(line.startChar)
                    val position = TTSPlaybackBookmark(
                        chapter,
                        data.ttsLines.sentenceAtCharacter(character) ?: 0,
                        book.chapterId(chapter),
                        character,
                        displayed.sourceCharacter(prepared.paragraphStart),
                        prepared.fingerprint,
                        prepared.ordinal,
                    )
                    synchronized(this@ReadActivityViewModel) {
                        if (currentTTSStatus == TTSHelper.TTSStatus.IsStopped) return
                        if (ttsBookmark != position) {
                            setKey(EPUB_TTS_POSITION, ttsBookId, position)
                            ttsBookmark = position
                        }
                        rememberNarrationPosition(
                            ReaderBookmark(
                                chapter,
                                position.chapterId,
                                character
                            )
                        )
                    }
                }

                var publishedSpeechPlan: String? = null
                var pendingSelection: TTSPreparedSentence? = initialLines.getOrNull(ttsInnerIndex)
                var notifiedChapterAndStatus: Pair<Int, TTSHelper.TTSStatus>? = null
                while (isActive && currentTTSStatus != TTSHelper.TTSStatus.IsStopped) {
                    var lines = awaitLines(index) ?: break
                    pendingSelection?.takeIf { it.source.index == index }?.let {
                        ttsInnerIndex = lines.cursorIndex(it)
                    }
                    pendingSelection = null
                    // Empty chapters have no narration progress; don't retain the previous chapter.
                    if (lines.isEmpty()) _ttsProgress.postValue(null)

                    fun notify() {
                        val chapterAndStatus = index to currentTTSStatus
                        if (notifiedChapterAndStatus == chapterAndStatus) return
                        TTSNotifications.notify(
                            book.title(),
                            chaptersTitlesInternal[index],
                            book.poster(),
                            chapterAndStatus.second,
                            context
                        )
                        notifiedChapterAndStatus = chapterAndStatus
                    }
                    notify()

                    // this is because if you go back one line you will be on the previous chapter with
                    // a negative innerIndex, this makes the wrapping good
                    if (ttsInnerIndex < 0) {
                        ttsInnerIndex += lines.size
                    }

                    updateIndex(index)

                    //preload next chapter
                    val nextChapter = index + 1
                    viewModelScope.launch(Dispatchers.IO) {
                        val exists =
                            chapterMutex.withLock { chapterData[nextChapter] is Resource.Success }
                        if (!exists)
                            loadIndividualChapter(nextChapter)
                    }
                    var navigated = false
                    // speak all lines
                    while (ttsInnerIndex < lines.size && ttsInnerIndex >= 0) {
                        ensureActive()

                        // auto stop
                        accountForPause()
                        val currentTimeRemaining =
                            ttsEndTime - (pausedSince ?: SystemClock.elapsedRealtime())
                        if (ttsHasTimer) {
                            if (currentTimeRemaining < 0) {
                                currentTTSStatus = TTSHelper.TTSStatus.IsStopped
                            } else {
                                ttsTimeRemaining.postValue(currentTimeRemaining)
                            }
                        }

                        if (currentTTSStatus == TTSHelper.TTSStatus.IsStopped) break

                        val candidate = lines[ttsInnerIndex]
                        val data = chapterMutex.withLock {
                            (chapterData[index] as? Resource.Success)?.value?.let(::displayedChapter)
                        } ?: break
                        val range =
                            data.speechParagraphs.firstOrNull { it.start == candidate.paragraphStart }
                                ?: break
                        val paragraph = speechPlans.enter(
                            data.rendered.substring(range.start, range.end), range.start, index,
                            data.ttsLines.filter { it.startChar >= range.start && it.endChar <= range.end },
                        )
                        val selected = paragraph.sentences.firstOrNull {
                            it.fingerprint == candidate.fingerprint && it.ordinal == candidate.ordinal
                        } ?: paragraph.sentences.atSource(candidate.source.startChar)
                            ?.let(paragraph.sentences::get)
                        // Rebuild future paragraphs after edits; resolve the cursor by source/plan, never a stale index.
                        lines = awaitLines(index) ?: break
                        ttsInnerIndex = selected?.let { choice ->
                            lines.indexOfFirst { it.fingerprint == choice.fingerprint && it.ordinal == choice.ordinal }
                                .takeIf { it >= 0 }
                        } ?: lines.atSource(candidate.source.startChar) ?: lines.size
                        if (ttsInnerIndex !in lines.indices) break
                        val prepared = lines[ttsInnerIndex]
                        if (prepared.paragraphStart != paragraph.start) continue
                        if (publishedSpeechPlan != paragraph.fingerprint) {
                            publishedSpeechPlan = paragraph.fingerprint
                            pronunciationOverridesLive.postValue(speechPlans.rules)
                        }
                        val line = prepared.source
                        val next = lines.getOrNull(ttsInnerIndex + 1)
                        savePosition(index, prepared)
                        if (currentTTSStatus == TTSHelper.TTSStatus.IsStopped) break

                        // if we are outside the app, then we post new desired location
                        // as otherwise the scroll overrides it
                        // this is done to scroll to latest when we go back to the app
                        if (followsBackgroundNarration) {
                            innerCharToIndex(index, line.startChar)?.let {
                                followBackgroundNarration(
                                    ScrollIndex(
                                        index,
                                        it,
                                        line.startChar
                                    )
                                )
                            }
                        }


                        // post visual
                        _ttsLine.postValue(line)
                        _ttsProgress.postValue(TTSPlaybackProgress.fromSource(data.ttsLines, line))

                        // A paused session can move its highlight without ever queueing speech.
                        val wasPaused = currentTTSStatus == TTSHelper.TTSStatus.IsPaused
                        if (wasPaused) {
                            ttsSession.interruptTTS()
                            ttsPlaybackControl.awaitWhile {
                                currentTTSStatus == TTSHelper.TTSStatus.IsPaused && !ttsPlaybackControl.hasPendingSkip
                            }
                        }
                        accountForPause()
                        if (wasPaused) notify()
                        if (currentTTSStatus == TTSHelper.TTSStatus.IsStopped) break

                        val skip = ttsPlaybackControl.takeSkip()
                        if (skip != 0) {
                            val fresh = awaitLines(index) ?: break
                            val current = fresh.indexOfFirst {
                                it.fingerprint == prepared.fingerprint && it.ordinal == prepared.ordinal
                            }.takeIf { it >= 0 } ?: fresh.atSource(line.startChar)
                            ?: fresh.lastIndex
                            if (current < 0) break
                            val target =
                                TTSSentencePosition(index, current).movedBy(skip, book.size()) {
                                    awaitLines(it)?.size
                                } ?: return@withLock
                            index = target.chapter
                            ttsInnerIndex = target.sentence
                            pendingSelection = awaitLines(index)?.getOrNull(ttsInnerIndex)
                            navigated = true
                            break
                        }
                        // Refresh a paused sentence from its source anchor before queueing speech again.
                        if (wasPaused) continue
                        if (currentTTSStatus != TTSHelper.TTSStatus.IsRunning) continue

                        val spokenLine = prepared.spoken
                        sentenceStarts.started(line)
                        // Start centering as this sentence is selected, including the first cold read.
                        val waitFor = ttsSession.speak(
                            spokenLine,
                            next?.takeIf { it.paragraphStart == prepared.paragraphStart && it.fingerprint == prepared.fingerprint }?.spoken
                        ) {
                            currentTTSStatus != TTSHelper.TTSStatus.IsRunning || ttsPlaybackControl.hasPendingSkip
                        }

                        if (!ttsSession.isValidTTS()) {
                            currentTTSStatus = TTSHelper.TTSStatus.IsStopped
                        }

                        var interrupted = false
                        ttsSession.waitForOr(waitFor, {
                            currentTTSStatus != TTSHelper.TTSStatus.IsRunning || ttsPlaybackControl.hasPendingSkip
                        }) {
                            interrupted = true
                            notify()
                        }

                        // Revisit this sentence after a pause/skip; only completed speech advances.
                        if (
                            interrupted ||
                            currentTTSStatus != TTSHelper.TTSStatus.IsRunning ||
                            ttsPlaybackControl.hasPendingSkip
                        ) {
                            continue
                        }
                        _ttsProgress.postValue(
                            TTSPlaybackProgress.fromSource(
                                data.ttsLines, line,
                                finished = next == null || next.source.startChar >= line.endChar
                            )
                        )
                        val fresh = awaitLines(index) ?: break
                        ttsInnerIndex = fresh.cursorIndex(prepared, after = true)
                        lines = fresh
                    }
                    if (currentTTSStatus == TTSHelper.TTSStatus.IsStopped) break
                    if (navigated) continue

                    // this may case a bug where you cant seek back if the entire chapter is none
                    // but this is better than restarting the chapter
                    if (ttsInnerIndex > 0 || lines.isEmpty()) {
                        // goto next chapter and set inner to 0
                        index++
                        ttsInnerIndex = 0
                    } else if (index > 0) {
                        index--
                    } else {
                        ttsInnerIndex = 0
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {

        } catch (t: Throwable) {
            logError(t)
        } finally {
            currentTTSStatus = TTSHelper.TTSStatus.IsStopped
            TTSNotifications.notify(
                book.title(),
                "".toUiText(),
                book.poster(),
                TTSHelper.TTSStatus.IsStopped,
                context
            )
            ttsSession.interruptTTS()
            ttsSession.unregister()
            _ttsLine.postValue(null)
            _ttsProgress.postValue(null)
            ttsTimeRemaining.postValue(null)
        }
    }

    fun parseAction(input: TTSHelper.TTSActionType): Boolean {
        val ttsSession = ttsSession ?: return false

        // validate that the action makes sense
        if (
            (currentTTSStatus == TTSHelper.TTSStatus.IsPaused && input == TTSHelper.TTSActionType.Pause) ||
            (currentTTSStatus != TTSHelper.TTSStatus.IsPaused && input == TTSHelper.TTSActionType.Resume) ||
            (currentTTSStatus == TTSHelper.TTSStatus.IsStopped && input == TTSHelper.TTSActionType.Stop) ||
            (currentTTSStatus != TTSHelper.TTSStatus.IsRunning && input == TTSHelper.TTSActionType.Next)
        ) {
            return false
        }

        if (!ttsSession.ttsInitialized()) return false

        when (input) {
            TTSHelper.TTSActionType.Pause -> pauseTTS()
            TTSHelper.TTSActionType.Resume -> startTTS()
            TTSHelper.TTSActionType.Stop -> stopTTS()
            TTSHelper.TTSActionType.Next -> forwardsTTS()
        }

        return true
    }

    fun innerCharToIndex(index: Int, char: Int): Int? {
        // the lock is so short it does not matter I *hope*
        return runBlocking {
            chapterMutex.withLock { chapterData[index] }?.letInner { live ->
                // todo binary search, but strip all but TextSpan first
                displayedChapter(live).spans.lastOrNull { it.start <= char }?.innerIndex
            }
        }
    }

    /** sets the metadata and global vars used as well as keys */
    private val scrollProgress = ReaderProgressSaver<ReaderBookmark>(::persistReaderPosition)
    private var narrationResumeBookmark: ReaderBookmark? = null
    private var lastScrollMs: Long = 0
    private var scrollSaveJob: kotlinx.coroutines.Job? = null

    /** A lifecycle/layout callback can still report chapters above the last spoken sentence. */
    @Synchronized
    internal fun rememberNarrationPosition(position: ReaderBookmark) {
        narrationResumeBookmark = position
        saveReaderProgress(position)
    }

    /** Reading manually after stopping narration takes ownership of the resume position. */
    @Synchronized
    fun onReaderNavigation() {
        if (currentTTSStatus == TTSHelper.TTSStatus.IsStopped) narrationResumeBookmark = null
    }

    @Synchronized
    private fun changeIndex(
        scrollIndex: ScrollIndex,
        alsoTitle: Boolean = true,
        chapter: Int = scrollIndex.index
    ) {
        desiredIndex = scrollIndex
        currentIndex = chapter
        if (alsoTitle) publishChapterInfo()

        if (!::book.isInitialized || scrollIndex.index !in 0 until book.size()) return
        val chapterId = book.chapterId(scrollIndex.index)
        val originalCharacter =
            summaryTextViews.originalPosition(book.playbackId(), chapterId)?.character
        val sourceCharacter = (chapterData[scrollIndex.index] as? Resource.Success)?.value?.let {
            displayedChapter(it).sourceCharacter(scrollIndex.char)
        } ?: scrollIndex.char
        saveReaderProgress(
            narrationResumeBookmark ?: ReaderBookmark(
                scrollIndex.index,
                chapterId,
                originalCharacter ?: sourceCharacter
            )
        )
    }

    private fun saveReaderProgress(position: ReaderBookmark) {
        scrollProgress.update(position)
        // Throttle preference map copies, and let at most one periodic save run at a time.
        if (scrollSaveJob?.isActive != true && System.currentTimeMillis() > lastScrollMs + 1000L) {
            lastScrollMs = System.currentTimeMillis()
            scrollSaveJob = viewModelScope.launch(Dispatchers.IO) { scrollProgress.flush() }
        }
    }

    private fun persistReaderPosition(position: ReaderBookmark) {
        val ctx = context ?: return
        if (!::book.isInitialized || position.chapter !in 0 until book.size()) return
        val id = book.id.toString()
        val title = book.title()
        val correctedPosition = book.offset + position.chapter
        val bits = (getKey<ByteArray>(EPUB_BITSET_POSITION, id)?.let { BitSet.valueOf(it) }
            ?: BitSet()).apply { set(correctedPosition) }.toByteArray()

        // one editor + one apply for all keys: each separate edit copies the whole prefs map
        val editor = DataStore.editor(ctx)
        editor.setKey(EPUB_READER_BOOKMARK, book.playbackId(), position)
        editor.setKey(
            EPUB_CURRENT_POSITION_READ_AT,
            "$title/${position.chapter}",
            System.currentTimeMillis()
        )
        editor.setKey(EPUB_CURRENT_POSITION_SCROLL_CHAR, title, position.character)
        editor.setKey(EPUB_CURRENT_POSITION, title, position.chapter)
        editor.setKey(EPUB_CURRENT_VISUAL_POSITION, id, correctedPosition)
        editor.setKey(EPUB_BITSET_POSITION, id, bits)
        editor.setKey(
            EPUB_CURRENT_POSITION_CHAPTER,
            title,
            book.getChapterTitle(position.chapter).asString(ctx)
        )
        editor.apply()
    }

    fun scrollToDesired(scrollIndex: ScrollIndex) {
        changeIndex(scrollIndex)
        updateReadArea(seekToDesired = true)
    }

    fun seekToChapter(index: Int) = ioSafe {
        // sanity check
        if (index < 0 || index >= book.size()) return@ioSafe

        // we wont allow chapter switching and tts at the same time, stop it
        if (currentTTSStatus != TTSHelper.TTSStatus.IsStopped) {
            currentTTSStatus = TTSHelper.TTSStatus.IsStopped
        }
        onReaderNavigation()

        // set loading
        _loadingStatus.postValue(Resource.Loading())

        // load the chapters
        updateIndexAsync(index, notify = false, postLoading = true)
        // Save chapter identity, title and character together, including an unscrolled chapter.
        changeIndex(ScrollIndex(index, 0, 0))
        scrollProgress.flush()
        desiredTTSIndex = ScrollIndex(index, 0, 0)

        // push the update
        updateReadArea(seekToDesired = true)
        // update the view
        publishChapterInfo()
        //_loadingStatus.postValue(Resource.Success(true))
    }

    /*private fun changeIndex(index: Int, updateArea: Boolean = true) {
        val realNewIndex = minOf(index, book.size() - 1)
        if (currentIndex == realNewIndex) return
        setKey(EPUB_CURRENT_POSITION, book.title(), realNewIndex)
        currentIndex = realNewIndex
        if (updateArea) updateReadArea()
        publishChapterInfo()
    }*/


    // FUCK ANDROID WITH ALL MY HEART
    // SEE https://stackoverflow.com/questions/45960265/android-o-oreo-8-and-higher-media-buttons-issue WHY
    private var dummySound: MediaPlayer? = null

    private fun playDummySound() {
        val appContext = context?.applicationContext ?: return
        viewModelScope.launch(Dispatchers.Main.immediate) {
            dummySound?.release()
            val player = MediaPlayer()
            dummySound = player
            fun finish() {
                if (dummySound === player) {
                    dummySound = null
                    player.release()
                }
            }
            try {
                appContext.resources.openRawResourceFd(R.raw.dummy_sound_500ms).use { source ->
                    player.setDataSource(source.fileDescriptor, source.startOffset, source.length)
                }
                player.setOnPreparedListener { if (dummySound === player) player.start() }
                player.setOnCompletionListener { finish() }
                player.setOnErrorListener { _, _, _ ->
                    finish()
                    true
                }
                player.prepareAsync()
            } catch (error: Throwable) {
                finish()
                logError(error)
            }
        }
    }

    override fun onCleared() {
        dummySound?.release()
        dummySound = null
        //println("onCleared===${System.currentTimeMillis()}")
        scrollProgress.flush()
        ttsSession?.release()
        ttsSession = null
        translationManager.release()
        if (::book.isInitialized) {
            BookDownloader2.chapterReadChanged(book.title())
        }
    }


    private var readerTypeInternal by PreferenceDelegate(
        EPUB_READER_TYPE,
        ReadingType.DEFAULT.prefValue,
        Int::class
    )

    var readerType
        get() = ReadingType.fromSpinner(readerTypeInternal)
        set(value) {
            readerTypeInternal = value.prefValue
            updateReadArea(seekToDesired = true)
        }


    var scrollWithVolume by PreferenceDelegate(EPUB_SCROLL_VOL, true, Boolean::class)
    private var paragraphFormattingEnabled by PreferenceDelegate(
        EPUB_JOIN_BROKEN_PARAGRAPHS,
        false,
        Boolean::class
    )
    val joinBrokenParagraphs: Boolean
        get() = paragraphFormattingEnabled

    fun setParagraphFormatting(enabled: Boolean) = viewModelScope.launch {
        chapterMutex.withLock {
            if (enabled == joinBrokenParagraphs) return@withLock
            fun remap(position: ScrollIndex?): ScrollIndex? {
                position ?: return null
                val data =
                    (chapterData[position.index] as? Resource.Success)?.value ?: return position
                val before = displayedChapter(data)
                val after = before.paragraphs(enabled)
                return after.scrollAt(after.displayCharacter(before.sourceCharacter(position.char)))
            }

            val reading = remap(desiredIndex)
            val narration = remap(desiredTTSIndex)
            val starting = remap(ttsStartIndex)
            val leftAt = remap(leftAppAt)
            // Existing utterances/highlights refer to the old paragraph coordinates.
            stopTTS()
            ttsSession?.interruptTTS()
            _ttsLine.postValue(null)
            paragraphFormattingEnabled = enabled
            desiredTTSIndex = narration
            ttsStartIndex = starting
            leftAppAt = leftAt
            if (reading != null) {
                changeIndex(reading)
                scrollProgress.flush()
            }
            publishChapterInfo()
            updateReadArea(seekToDesired = true)
        }
    }

    var ttsLock by PreferenceDelegate(EPUB_TTS_LOCK, true, Boolean::class)
    //var ttsOSSpeed by PreferenceDelegate(EPUB_TTS_OS_SPEED, true, Boolean::class)

    private var ttsSpeedKey by PreferenceDelegate(EPUB_TTS_SET_SPEED, 1.0f, Float::class)
    private var ttsPitchKey by PreferenceDelegate(EPUB_TTS_SET_PITCH, 1.0f, Float::class)

    var ttsSpeed: Float
        get() = ttsSpeedKey
        set(value) {
            ttsSession?.setSpeed(value)
            ttsSpeedKey = value
        }

    var ttsPitch: Float
        get() = ttsPitchKey
        set(value) {
            ttsSession?.setPitch(value)
            ttsPitchKey = value
        }


    val textFontLive: MutableLiveData<String> = MutableLiveData(null)
    var textFont by PreferenceDelegateLiveView(EPUB_FONT, "", String::class, textFontLive)
    val textSizeLive: MutableLiveData<Int> = MutableLiveData(null)
    var textSize by PreferenceDelegateLiveView(
        EPUB_TEXT_SIZE,
        DEF_FONT_SIZE,
        Int::class,
        textSizeLive
    )

    val bionicReadingLive: MutableLiveData<Boolean> = MutableLiveData(null)
    var bionicReading by PreferenceDelegateLiveView(
        EPUB_TEXT_BIONIC,
        false,
        Boolean::class,
        bionicReadingLive
    )

    val isTextSelectableLive: MutableLiveData<Boolean> = MutableLiveData(null)
    var isTextSelectable by PreferenceDelegateLiveView(
        EPUB_TEXT_SELECTABLE,
        false,
        Boolean::class,
        isTextSelectableLive
    )

    val orientationLive: MutableLiveData<Int> = MutableLiveData(null)
    var orientation by PreferenceDelegateLiveView(
        EPUB_LOCK_ROTATION,
        OrientationType.DEFAULT.prefValue,
        Int::class, orientationLive
    )

    val textColorLive: MutableLiveData<Int> = MutableLiveData(null)
    var textColor by PreferenceDelegateLiveView(
        EPUB_TEXT_COLOR, "#cccccc".toColorInt(), Int::class, textColorLive
    )

    val textVerticalPaddingLive: MutableLiveData<Float> = MutableLiveData(null)
    var textVerticalPadding by PreferenceDelegateLiveView(
        EPUB_TEXT_VERTICAL_PADDING, 7.5f, Float::class, textVerticalPaddingLive
    )

    val backgroundColorLive: MutableLiveData<Int> = MutableLiveData(null)
    var backgroundColor by PreferenceDelegateLiveView(
        EPUB_BG_COLOR, "#292832".toColorInt(), Int::class, backgroundColorLive
    )

    val showBatteryLive: MutableLiveData<Boolean> = MutableLiveData(null)
    var showBattery by PreferenceDelegateLiveView(
        EPUB_HAS_BATTERY, true, Boolean::class, showBatteryLive
    )

    val showTimeLive: MutableLiveData<Boolean> = MutableLiveData(null)
    var showTime by PreferenceDelegateLiveView(
        EPUB_HAS_TIME, true, Boolean::class, showTimeLive
    )

    val floatingTTSControlsLive = MutableLiveData<Boolean>()
    var floatingTTSControls by
    PreferenceDelegateLiveView(
        EPUB_TTS_FLOATING_CONTROLS,
        false,
        Boolean::class,
        floatingTTSControlsLive
    )

    val autoCenterTTSLive = MutableLiveData<Boolean>()
    var autoCenterTTS by PreferenceDelegateLiveView(
        EPUB_TTS_AUTO_CENTER,
        false,
        Boolean::class,
        autoCenterTTSLive
    )

    val blurUpcomingTTSLive = MutableLiveData<Boolean>()
    var blurUpcomingTTS by PreferenceDelegateLiveView(
        EPUB_TTS_BLUR_UPCOMING, false, Boolean::class, blurUpcomingTTSLive
    )

    val paddingHorizontalLive: MutableLiveData<Int> = MutableLiveData(null)
    var paddingHorizontal by PreferenceDelegateLiveView(
        EPUB_TEXT_PADDING, DEF_HORIZONTAL_PAD, Int::class, paddingHorizontalLive
    )

    val paddingVerticalLive: MutableLiveData<Int> = MutableLiveData(null)
    var paddingVertical by PreferenceDelegateLiveView(
        EPUB_TEXT_PADDING_TOP, DEF_VERTICAL_PAD, Int::class, paddingVerticalLive
    )

    //val time12HLive: MutableLiveData<Boolean> = MutableLiveData(null)
    //var time12H by PreferenceDelegateLiveView(
    //    EPUB_TWELVE_HOUR_TIME, false, Boolean::class, time12HLive
    //)

    val screenAwakeLive: MutableLiveData<Boolean> = MutableLiveData(null)
    var screenAwake by PreferenceDelegateLiveView(
        EPUB_KEEP_SCREEN_ACTIVE, true, Boolean::class, screenAwakeLive
    )

    // in milliseconds
    val ttsTimerLive: MutableLiveData<Long> = MutableLiveData(null)
    var ttsTimer by PreferenceDelegateLiveView(
        EPUB_SLEEP_TIMER, 0, Long::class, ttsTimerLive
    )

    val ttsTimeRemaining: MutableLiveData<Long?> = MutableLiveData(null)

    val mlFromLanguageLive: MutableLiveData<String> = MutableLiveData(null)
    var mlFromLanguage by PreferenceDelegateLiveView(
        EPUB_ML_FROM_LANGUAGE,
        TranslateLanguage.ENGLISH,
        String::class,
        mlFromLanguageLive
    )

    val mlToLanguageLive: MutableLiveData<String> = MutableLiveData(null)
    var mlToLanguage by PreferenceDelegateLiveView(
        EPUB_ML_TO_LANGUAGE,
        TranslateLanguage.ENGLISH,
        String::class,
        mlToLanguageLive
    )

    val mlTranslationAgentLive: MutableLiveData<String> =
        MutableLiveData(TranslatorAgents.OFFLINE.name)
    var mlTranslationAgent by PreferenceDelegateLiveView(
        "ml_translation_agent",
        TranslatorAgents.OFFLINE.name,
        String::class,
        mlTranslationAgentLive
    )
    val currentAgent
        get() = try {
            TranslatorAgents.valueOf(mlTranslationAgent)
        } catch (e: Exception) {
            TranslatorAgents.OFFLINE
        }
    /*
   // Moved up to ensure correct initialization order. Having it lower caused a race condition  // where the default 'false' value was loaded before the actual saved preference.
    var mlSettings
        get() = getKey<MLSettings>(EPUB_CURRENT_ML, book.title()) ?: MLSettings("en", "en", false)
        set(value) = setKey(EPUB_CURRENT_ML, book.title(), value)

        */

    data class MLSettings(
        @JsonProperty("from")
        val from: String,
        @JsonProperty("to")
        val to: String,
        @JsonProperty("agent")
        val agent: TranslatorAgents = TranslatorAgents.OFFLINE
    ) {
        companion object {
            const val AUTO_LANG = "auto"
            val map = listOf(
                "af" to "Afrikaans",
                "ar" to "Arabic",
                "be" to "Belarusian",
                "bg" to "Bulgarian",
                "bn" to "Bengali",
                "ca" to "Catalan",
                "cs" to "Czech",
                "cy" to "Welsh",
                "da" to "Danish",
                "de" to "German",
                "el" to "Greek",
                "en" to "English",
                "eo" to "Esperanto",
                "es" to "Spanish",
                "et" to "Estonian",
                "fa" to "Persian",
                "fi" to "Finnish",
                "fr" to "French",
                "ga" to "Irish",
                "gl" to "Galician",
                "gu" to "Gujarati",
                "he" to "Hebrew",
                "hi" to "Hindi",
                "hr" to "Croatian",
                "ht" to "Haitian",
                "hu" to "Hungarian",
                "id" to "Indonesian",
                "is" to "Icelandic",
                "it" to "Italian",
                "ja" to "Japanese",
                "ka" to "Georgian",
                "kn" to "Kannada",
                "ko" to "Korean",
                "lt" to "Lithuanian",
                "lv" to "Latvian",
                "mk" to "Macedonian",
                "mr" to "Marathi",
                "ms" to "Malay",
                "mt" to "Maltese",
                "nl" to "Dutch",
                "no" to "Norwegian",
                "pl" to "Polish",
                "pt" to "Portuguese",
                "ro" to "Romanian",
                "ru" to "Russian",
                "sk" to "Slovak",
                "sl" to "Slovenian",
                "sq" to "Albanian",
                "sv" to "Swedish",
                "sw" to "Swahili",
                "ta" to "Tamil",
                "te" to "Telugu",
                "th" to "Thai",
                "tl" to "Tagalog",
                "tr" to "Turkish",
                "uk" to "Ukrainian",
                "ur" to "Urdu",
                "vi" to "Vietnamese",
                "zh" to "Chinese",
            ).sortedBy { (key, value) -> value }.toMap()

            val mapOnline = mapOf(AUTO_LANG to "Auto") + map
            val mapList = map.toList()
            val mapOnlineList = mapOnline.toList()
            fun fromShortToDisplay(from: String): String {
                return mapOnline[from] ?: "Unknown"
            }
        }

        val fromDisplay get() = fromShortToDisplay(from)
        val toDisplay get() = fromShortToDisplay(to)

        fun isInvalid(): Boolean = !isValid()

        fun isValid(): Boolean {
            if (from.isBlank() || to.isBlank()) {
                // nonsense
                return false
            }

            val all = TranslateLanguage.getAllLanguages()

            //If the user wants to translate to a language that doesn't exist,
            //or wants to auto-detect their own language, do not allow it.
            if (!all.contains(to)) {
                // no translation
                return false
            }

            // no support for auto yet (for offlineTranslations), see https://developers.google.com/ml-kit/language/identification/android
            //If the source language does not exist
            //and the user did not select auto-detect language, do not allow it.
            if (!all.contains(from) && !(agent != TranslatorAgents.OFFLINE && from == AUTO_LANG)) {
                return false
            }

            if (from == to) {
                // identity function
                return false
            }

            return true
        }
    }
}
