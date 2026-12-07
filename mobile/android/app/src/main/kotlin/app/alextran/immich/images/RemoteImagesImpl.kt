package app.alextran.immich.images

import android.content.Context
import android.graphics.ImageDecoder
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import app.alextran.immich.INITIAL_BUFFER_SIZE
import app.alextran.immich.NativeBuffer
import app.alextran.immich.NativeByteBuffer
import app.alextran.immich.NativeImage
import app.alextran.immich.core.HttpClientManager
import kotlinx.coroutines.*
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

private const val MAX_PREALLOC_BYTES = 128 * 1024 * 1024

/**
 * How long a versioned avatar stays on disk.
 *
 * The avatar is the first thing the home screen paints after a cold start, but
 * Immich sends no Cache-Control at all for `/profile-image`, so OkHttp never
 * stored it and every launch went back to the server — over the tailnet that is
 * a round-trip to the embedded node, with a blank avatar until it answers. The
 * `?d=` query is a version token the server bumps whenever the picture changes,
 * which makes the response immutable per URL, so it can safely be pinned.
 */
private const val PROFILE_IMAGE_CACHE_SECONDS = 7L * 24 * 60 * 60

private fun isVersionedProfileImage(url: HttpUrl): Boolean =
  url.encodedPath.endsWith("/profile-image") && url.queryParameter("d") != null

/**
 * Whether the last fetch of a profile image URL was replayed from the disk
 * cache, keyed by URL. It is recorded by [OkHttpImageFetcher] right before it
 * hands the bytes back and consumed once by [RemoteImagesImpl.requestImage],
 * which forwards it to Dart so it shows up in the in-app log page.
 */
private val profileImageCacheHits = ConcurrentHashMap<String, Boolean>()

/**
 * Runs as a network interceptor, i.e. inside OkHttp's cache: by the time the
 * cache sees the response it already carries the seven-day lifetime and gets
 * written to disk. Responses replayed from the cache never reach here, which
 * is exactly what we want.
 */
private val profileImageCacheInterceptor = Interceptor { chain ->
  val request = chain.request()
  if (isVersionedProfileImage(request.url)) {
    val response = chain.proceed(request)
    if (response.isSuccessful) {
      response.newBuilder()
        .header("Cache-Control", "public, max-age=$PROFILE_IMAGE_CACHE_SECONDS, immutable")
        .removeHeader("Pragma")
        .removeHeader("Expires")
        .build()
    } else {
      response
    }
  } else {
    chain.proceed(request)
  }
}

private class RemoteRequest(val cancellationSignal: CancellationSignal)

/**
 * Splits the wall time of one request into the stages that can stall it, so the avatar timing in
 * the in-app log says where the seconds went: waiting for the fetcher (manager lock, first cache
 * open), OkHttp itself (dispatcher, cache lookup, headers), reading the body, waiting for a
 * decode thread, and decoding.
 */
private fun timings(
  startedAt: Long,
  fetchedAt: Long,
  dequeuedAt: Long,
  doneAt: Long,
  cacheHit: Boolean,
  timeline: LongArray?,
): Map<String, Long> {
  val base = mapOf(
    "cacheHit" to if (cacheHit) 1L else 0L,
    "fetchMs" to fetchedAt - startedAt,
    "decodeWaitMs" to dequeuedAt - fetchedAt,
    "decodeMs" to doneAt - dequeuedAt,
  )
  if (timeline == null || timeline.size < 3) {
    return base
  }
  return base + mapOf(
    "lockMs" to timeline[0] - startedAt,
    "headersMs" to timeline[1] - timeline[0],
    "bodyMs" to timeline[2] - timeline[1],
  )
}

/**
 * Stage timestamps of the last fetch of a URL, `[enqueuedAt, headersAt, bodyDoneAt]`. Written by
 * [OkHttpImageFetcher] and consumed once by [RemoteImagesImpl.requestImage]; only the avatar is
 * logged, so a plain map is enough.
 */
private val fetchTimeline = ConcurrentHashMap<String, LongArray>()

// Cheaper than parsing every URL: only the avatar needs the fast path.
private fun isProfileImageUrl(url: String) = url.contains("/profile-image")

// The full mimeTypes.raw set the server can serve (short + vendor forms).
private val RAW_MIME_TYPES = setOf(
  "image/3fr", "image/ari", "image/arw",
  "image/cap", "image/cin", "image/cr2",
  "image/cr3", "image/crw", "image/dcr",
  "image/dng", "image/erf", "image/fff",
  "image/iiq", "image/k25", "image/kdc",
  "image/mrw", "image/nef", "image/nrw",
  "image/orf", "image/ori", "image/pef",
  "image/psd", "image/raf", "image/raw",
  "image/rw2", "image/rwl", "image/sr2",
  "image/srf", "image/srw", "image/vnd.adobe.photoshop",
  "image/x-adobe-dng", "image/x-arriflex-ari", "image/x-canon-cr2",
  "image/x-canon-cr3", "image/x-canon-crw", "image/x-epson-erf",
  "image/x-fuji-raf", "image/x-hasselblad-3fr", "image/x-hasselblad-fff",
  "image/x-kodak-dcr", "image/x-kodak-k25", "image/x-kodak-kdc",
  "image/x-leica-rwl", "image/x-minolta-mrw", "image/x-nikon-nef",
  "image/x-nikon-nrw", "image/x-olympus-orf", "image/x-olympus-ori",
  "image/x-panasonic-raw", "image/x-panasonic-rw2", "image/x-pentax-pef",
  "image/x-phantom-cin", "image/x-phaseone-cap", "image/x-phaseone-iiq",
  "image/x-samsung-srw", "image/x-sigma-x3f", "image/x-sony-arw",
  "image/x-sony-sr2", "image/x-sony-srf", "image/x3f",
)

private fun mimeType(contentType: String?) = contentType?.substringBefore(';')?.trim()?.lowercase()

private fun isRawMime(contentType: String?) = mimeType(contentType) in RAW_MIME_TYPES

private fun decodeInCore(
  buffer: NativeByteBuffer,
  width: Long?,
  height: Long?,
  signal: CancellationSignal
): Map<String, Long>? {
  val info = IntArray(3)
  // The fetch is done, so cancelling now stops the decode instead.
  val cancelled = ByteBuffer.allocateDirect(1)
  signal.setOnCancelListener { NativeImage.cancel(cancelled) }

  val pointer = if (signal.isCanceled) 0L else NativeImage.decode(
    buffer.pointer,
    buffer.offset,
    width?.toInt() ?: 0,
    height?.toInt() ?: 0,
    MAX_PIXEL_SIZE,
    cancelled,
    info
  )

  return if (pointer == 0L) null else mapOf(
    "pointer" to pointer,
    "width" to info[0].toLong(),
    "height" to info[1].toLong(),
    "rowBytes" to info[2].toLong()
  )
}

class RemoteImagesImpl(context: Context) : RemoteImageApi {
  private val requestMap = ConcurrentHashMap<Long, RemoteRequest>()

  init {
    ImageFetcherManager.initialize(context)
  }

  companion object {
    val CANCELLED = Result.success<Map<String, Long>?>(null)

    // Shared, process-lifetime pool: RemoteImagesImpl is re-created per FlutterEngine, so a
    // per-instance pool would leak threads across engine restarts.
    private val decodeExecutor = Executors.newFixedThreadPool(2)

    // The avatar gets its own thread: on a cold start the two decode threads are already busy
    // with the first screen of thumbnails, so a shared pool would queue the avatar behind them.
    private val avatarDecodeExecutor = Executors.newSingleThreadExecutor()
  }

  override fun requestImage(
    url: String,
    requestId: Long,
    preferEncoded: Boolean,
    width: Long?,
    height: Long?,
    callback: (Result<Map<String, Long>?>) -> Unit
  ) {
    val signal = CancellationSignal()
    requestMap[requestId] = RemoteRequest(signal)
    val startedAt = SystemClock.elapsedRealtime()
    val decodePool = if (isProfileImageUrl(url)) avatarDecodeExecutor else decodeExecutor

    ImageFetcherManager.fetch(
      url,
      signal,
      onSuccess = { buffer, contentType ->
        val fetchedAt = SystemClock.elapsedRealtime()
        val timeline = fetchTimeline.remove(url)
        val cacheHit = profileImageCacheHits.remove(url) == true
        if (signal.isCanceled) {
          requestMap.remove(requestId)
          buffer.free()
          return@fetch callback(CANCELLED)
        }

        // Neither Android nor Flutter can decode JPEG XL, or AVIF before Android 12, so this applies to
        // encoded requests too.
        val mime = mimeType(contentType)
        if (mime == "image/jxl" || (mime == "image/avif" && Build.VERSION.SDK_INT < Build.VERSION_CODES.S)) {
          decodePool.execute {
            val dequeuedAt = SystemClock.elapsedRealtime()
            val res = decodeInCore(buffer, width, height, signal)
            val doneAt = SystemClock.elapsedRealtime()
            buffer.free()
            requestMap.remove(requestId)
            callback(
              when {
                res != null -> Result.success(res + timings(startedAt, fetchedAt, dequeuedAt, doneAt, cacheHit, timeline))
                signal.isCanceled -> CANCELLED
                else -> Result.failure(IOException("Failed to decode $mime"))
              }
            )
          }
          return@fetch
        }

        // Decode natively when the caller wants pixels: Flutter's fallback decoder copies
        // 10-bit bitmaps (RGBA_1010102) as if they were rgba8888, garbling colors. Decode on a
        // dedicated pool - the fetch callback threads are shared with video streaming. On any
        // decode failure (including OOM on huge originals), hand Flutter the encoded bytes as
        // before.
        if (!preferEncoded && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          decodePool.execute {
            val dequeuedAt = SystemClock.elapsedRealtime()
            // The core decodes AVIF faster than Android, which still gets what the core can't, like grids.
            val fromCore = if (mime == "image/avif") decodeInCore(buffer, width, height, signal) else null
            val res = fromCore ?: if (signal.isCanceled) null else try {
              // The embedded preview a raw decodes to has no orientation, so read the container's.
              val orientation = if (isRawMime(contentType)) {
                readRawOrientation(NativeBuffer.wrap(buffer.pointer, buffer.offset), buffer.offset)
              } else {
                ExifInterface.ORIENTATION_NORMAL
              }
              val target = when (orientation) {
                ExifInterface.ORIENTATION_TRANSPOSE,
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_TRANSVERSE,
                ExifInterface.ORIENTATION_ROTATE_270 -> Size(height?.toInt() ?: 0, width?.toInt() ?: 0)
                else -> Size(width?.toInt() ?: 0, height?.toInt() ?: 0)
              }
              val source = ImageDecoder.createSource(NativeBuffer.wrap(buffer.pointer, buffer.offset))
              val bitmap = source.decodeBitmap(target, exactSize = true)
              if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) {
                bitmap.toNativeBuffer()
              } else {
                rotateToNativeBuffer(bitmap, orientation)
              }
            } catch (_: Throwable) {
              null
            }
            val doneAt = SystemClock.elapsedRealtime()
            requestMap.remove(requestId)
            when {
              // Deliver even if the request was cancelled meanwhile: re-checking here would orphan
              // res's malloc, and Dart frees the buffer itself when it sees the cancel.
              res != null -> {
                buffer.free()
                callback(Result.success(res + timings(startedAt, fetchedAt, dequeuedAt, doneAt, cacheHit, timeline)))
              }
              signal.isCanceled -> {
                buffer.free()
                callback(CANCELLED)
              }
              else -> callback(
                Result.success(
                  mapOf(
                    "pointer" to buffer.pointer,
                    "length" to buffer.offset.toLong(),
                  ) + timings(startedAt, fetchedAt, dequeuedAt, doneAt, cacheHit, timeline)
                )
              )
            }
          }
          return@fetch
        }

        requestMap.remove(requestId)
        callback(
          Result.success(
            mapOf(
              "pointer" to buffer.pointer,
              "length" to buffer.offset.toLong(),
            ) + timings(startedAt, fetchedAt, fetchedAt, fetchedAt, cacheHit, timeline)
          )
        )
      },
      onFailure = { e ->
        requestMap.remove(requestId)
        val result = if (signal.isCanceled) CANCELLED else Result.failure(e)
        callback(result)
      }
    )
  }

  override fun cancelRequest(requestId: Long) {
    requestMap.remove(requestId)?.cancellationSignal?.cancel()
  }

  override fun clearCache(callback: (Result<Long>) -> Unit) {
    CoroutineScope(Dispatchers.IO).launch {
      try {
        ImageFetcherManager.clearCache(callback)
      } catch (e: Exception) {
        callback(Result.failure(e))
      }
    }
  }
}

private object ImageFetcherManager {
  private lateinit var cacheDir: File
  private lateinit var fetcher: ImageFetcher
  private var fetcherUsesOkHttp = false
  private var initialized = false

  fun initialize(context: Context) {
    if (initialized) return
    synchronized(this) {
      if (initialized) return
      cacheDir = context.cacheDir
      fetcher = build()
      HttpClientManager.addClientChangedListener(::invalidate)
      initialized = true
    }
  }

  fun fetch(
    url: String,
    signal: CancellationSignal,
    onSuccess: (NativeByteBuffer, String?) -> Unit,
    onFailure: (Exception) -> Unit,
  ) {
    activeFetcher().fetch(url, signal, onSuccess, onFailure)
  }

  /**
   * The tailnet switch flips [HttpClientManager.mediaViaOkHttp] at runtime, but the
   * fetcher is built once and clientChangedListeners only fire on mTLS changes.
   * Rebuild lazily on the first fetch after the switch; otherwise thumbnails keep
   * using Cronet, which cannot reach the embedded node, and time out.
   */
  private fun activeFetcher(): ImageFetcher = synchronized(this) {
    val wantOkHttp = HttpClientManager.mediaViaOkHttp
    if (!this::fetcher.isInitialized || wantOkHttp != fetcherUsesOkHttp) {
      val previous = if (this::fetcher.isInitialized) fetcher else null
      fetcher = build()
      previous?.drain()
    }
    fetcher
  }

  fun clearCache(onCleared: (Result<Long>) -> Unit) {
    fetcher.clearCache(onCleared)
  }

  private fun invalidate() {
    synchronized(this) {
      val oldFetcher = fetcher
      fetcher = build()
      oldFetcher.drain()
    }
  }

  private fun build(): ImageFetcher {
    // Cronet cannot use the tailnet proxy, so thumbnails take the OkHttp path
    // whenever the node is enabled (or mTLS is configured).
    fetcherUsesOkHttp = HttpClientManager.mediaViaOkHttp
    return if (fetcherUsesOkHttp) {
      OkHttpImageFetcher.create(cacheDir)
    } else {
      CronetImageFetcher()
    }
  }
}

private sealed interface ImageFetcher {
  fun fetch(
    url: String,
    signal: CancellationSignal,
    onSuccess: (NativeByteBuffer, String?) -> Unit,
    onFailure: (Exception) -> Unit,
  )

  fun drain()

  fun clearCache(onCleared: (Result<Long>) -> Unit)
}

private class CronetImageFetcher : ImageFetcher {
  private val stateLock = Any()
  private var activeCount = 0
  private var draining = false
  private var onCacheCleared: ((Result<Long>) -> Unit)? = null

  override fun fetch(
    url: String,
    signal: CancellationSignal,
    onSuccess: (NativeByteBuffer, String?) -> Unit,
    onFailure: (Exception) -> Unit,
  ) {
    synchronized(stateLock) {
      if (draining) {
        onFailure(IllegalStateException("Engine is draining"))
        return
      }
      activeCount++
    }

    val callback = FetchCallback(onSuccess, onFailure, ::onComplete)
    val requestBuilder = HttpClientManager.cronetEngine!!
      .newUrlRequestBuilder(url, callback, HttpClientManager.cronetExecutor)
    HttpClientManager.getAuthHeaders(url).forEach { (key, value) ->
      requestBuilder.addHeader(key, value)
    }
    val request = requestBuilder.build()
    // Cronet's disk cache can still use a read buffer after onCanceled, so only cancel between reads.
    signal.setOnCancelListener {
      callback.requestCancel = true
      if (!callback.receivingResponse) request.cancel()
    }
    request.start()
  }

  private fun onComplete() {
    val didDrain = synchronized(stateLock) {
      activeCount--
      draining && activeCount == 0
    }
    if (didDrain) {
      onDrained()
    }
  }

  override fun drain() {
    val didDrain = synchronized(stateLock) {
      if (draining) return
      draining = true
      activeCount == 0
    }
    if (didDrain) {
      onDrained()
    }
  }

  private fun onDrained() {
    val onCacheCleared = synchronized(stateLock) {
      val onCacheCleared = this.onCacheCleared
      this.onCacheCleared = null
      onCacheCleared
    } ?: return

    CoroutineScope(Dispatchers.IO).launch {
      val result = HttpClientManager.rebuildCronetEngine()
      synchronized(stateLock) { draining = false }
      onCacheCleared(result)
    }
  }

  override fun clearCache(onCleared: (Result<Long>) -> Unit) {
    synchronized(stateLock) {
      if (onCacheCleared != null) {
        return onCleared(Result.success(-1))
      }
      onCacheCleared = onCleared
    }
    drain()
  }

  private class FetchCallback(
    private val onSuccess: (NativeByteBuffer, String?) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val onComplete: () -> Unit,
  ) : UrlRequest.Callback() {
    private var buffer: NativeByteBuffer? = null
    private var error: Exception? = null
    @Volatile var receivingResponse = false
    @Volatile var requestCancel = false

    override fun onRedirectReceived(request: UrlRequest, info: UrlResponseInfo, newUrl: String) {
      request.followRedirect()
    }

    override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
      receivingResponse = true
      if (requestCancel) return request.cancel()
      if (info.httpStatusCode !in 200..299) {
        error = IOException("HTTP ${info.httpStatusCode}: ${info.httpStatusText}")
        return request.cancel()
      }

      try {
        // Content-Length is a size hint only. With Content-Encoding (gzip/br/...),
        // Cronet auto-decompresses and writes decompressed bytes to our buffer, which
        // may exceed the wire/compressed Content-Length. Always use the growable
        // buffer path so we can't overflow.
        val contentLength = info.allHeaders["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
        // Cap the up-front alloc: Content-Length is untrusted and can be huge or near
        // Int.MAX_VALUE (overflowing `+1`). For larger responses the grow path takes over.
        val initialSize = if (contentLength in 1..MAX_PREALLOC_BYTES) contentLength + 1 else INITIAL_BUFFER_SIZE
        buffer = NativeByteBuffer(initialSize)
        request.read(buffer!!.wrapRemaining())
      } catch (e: Exception) {
        error = e
        return request.cancel()
      }
    }

    override fun onReadCompleted(
      request: UrlRequest,
      info: UrlResponseInfo,
      byteBuffer: ByteBuffer
    ) {
      if (requestCancel) return request.cancel()
      try {
        // Always pass a fresh wrap so byteBuffer.position() represents only the
        // bytes Cronet wrote in this iteration. Reusing the caller-supplied
        // ByteBuffer breaks advance(): Cronet's position keeps accumulating
        // across reads, which would double-count previous iterations' bytes.
        val buf = buffer!!.run {
          advance(byteBuffer.position())
          ensureHeadroom()
          wrapRemaining()
        }
        request.read(buf)
      } catch (e: Exception) {
        error = e
        return request.cancel()
      }
    }

    override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
      val contentType = info.allHeaders.entries
        .firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value?.firstOrNull()
      onSuccess(buffer!!, contentType)
      onComplete()
    }

    override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: CronetException) {
      buffer?.free()
      onFailure(error)
      onComplete()
    }

    override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
      buffer?.free()
      onFailure(error ?: OperationCanceledException())
      onComplete()
    }
  }

}

/**
 * Disk caches are per process and shared by every fetcher generation.
 *
 * A fetcher is rebuilt whenever the media transport flips between Cronet and OkHttp, and it used
 * to build a fresh [Cache] on the same directory each time. DiskLruCache locks its journal, and
 * re-opening it means re-reading (and possibly rebuilding) the journal over a gigabyte directory.
 * Closing the old one on drain would also pull the directory out from under the replacement.
 *
 * The avatar gets a cache of its own. DiskLruCache serialises everything behind one lock, and on a
 * cold start the first screen of thumbnails writes into the 1 GiB cache continuously - every
 * completeEdit can trim the cache, deleting files and rewriting the journal while holding that
 * lock. A cache-served avatar then waits seconds for a lookup that should take microseconds.
 */
private object ImageCacheStore {
  private const val AVATAR_CACHE_BYTES = 64L * 1024 * 1024

  @Volatile private var thumbnails: Cache? = null
  @Volatile private var avatars: Cache? = null

  fun thumbnails(cacheDir: File): Cache = thumbnails ?: synchronized(this) {
    thumbnails ?: Cache(File(File(cacheDir, "okhttp"), "thumbnails"), HttpClientManager.MEDIA_CACHE_SIZE_BYTES)
      .also { thumbnails = it }
  }

  fun avatars(cacheDir: File): Cache = avatars ?: synchronized(this) {
    avatars ?: Cache(File(File(cacheDir, "okhttp"), "avatars"), AVATAR_CACHE_BYTES).also { avatars = it }
  }
}

/**
 * How many calls the avatar's private dispatcher runs at once. It only ever carries one or two
 * requests, so the point is isolation, not throughput.
 */
private const val AVATAR_MAX_REQUESTS = 4

private class OkHttpImageFetcher private constructor(
  private val client: OkHttpClient,
  private val avatarClient: OkHttpClient,
) : ImageFetcher {
  private val stateLock = Any()
  private var activeCount = 0
  private var draining = false

  companion object {
    fun create(cacheDir: File): OkHttpImageFetcher {
      val client = HttpClientManager.getClient().newBuilder()
        .cache(ImageCacheStore.thumbnails(cacheDir))
        .addNetworkInterceptor(profileImageCacheInterceptor)
        .build()

      // Same connection pool, but its own dispatcher and its own cache: the timeline's burst of
      // thumbnails can neither queue the avatar nor hold the disk cache lock it needs.
      val avatarClient = client.newBuilder()
        .cache(ImageCacheStore.avatars(cacheDir))
        .dispatcher(Dispatcher().apply {
          maxRequests = AVATAR_MAX_REQUESTS
          maxRequestsPerHost = AVATAR_MAX_REQUESTS
        })
        .build()

      return OkHttpImageFetcher(client, avatarClient)
    }
  }

  private fun shutdown() {
    // The cache is shared with the next generation, so it stays open; only this generation's
    // threads go away. Idle connections expire on their own keep-alive.
    client.dispatcher.executorService.shutdown()
    avatarClient.dispatcher.executorService.shutdown()
  }

  private fun onComplete() {
    val shouldClose = synchronized(stateLock) {
      activeCount--
      draining && activeCount == 0
    }
    if (shouldClose) {
      shutdown()
    }
  }

  override fun fetch(
    url: String,
    signal: CancellationSignal,
    onSuccess: (NativeByteBuffer, String?) -> Unit,
    onFailure: (Exception) -> Unit,
  ) {
    synchronized(stateLock) {
      if (draining) {
        return onFailure(IllegalStateException("Client is draining"))
      }
      activeCount++
    }

    val request = Request.Builder().url(url).build()
    // The avatar rides a dispatcher of its own so the first screen of thumbnails cannot queue it.
    val call = (if (isVersionedProfileImage(request.url)) avatarClient else client).newCall(request)
    val enqueuedAt = SystemClock.elapsedRealtime()
    signal.setOnCancelListener(call::cancel)

    call.enqueue(object : Callback {
      override fun onFailure(call: Call, e: IOException) {
        fetchTimeline.remove(url)
        onFailure(e)
        onComplete()
      }

      override fun onResponse(call: Call, response: Response) {
        val headersAt = SystemClock.elapsedRealtime()
        if (isVersionedProfileImage(response.request.url)) {
          // A replayed response carries cacheResponse; a network response does not.
          val fromCache = response.cacheResponse != null
          profileImageCacheHits[call.request().url.toString()] = fromCache
          Log.i("ImmichImages", "profile-image ${if (fromCache) "hit" else "miss"} code=${response.code}")
        }
        response.use {
          if (!response.isSuccessful) {
            return onFailure(IOException("HTTP ${response.code}: ${response.message}")).also { onComplete() }
          }

          val body = response.body
            ?: return onFailure(IOException("Empty response body")).also { onComplete() }

          if (call.isCanceled()) {
            onFailure(OperationCanceledException())
            return onComplete()
          }

          body.source().use { source ->
            val length = body.contentLength().toInt()
            val buffer = NativeByteBuffer(if (length > 0) length else INITIAL_BUFFER_SIZE)
            try {
              if (length > 0) {
                val wrapped = NativeBuffer.wrap(buffer.pointer, length)
                while (wrapped.hasRemaining()) {
                  if (call.isCanceled()) throw OperationCanceledException()
                  if (source.read(wrapped) == -1) throw EOFException()
                }
                buffer.advance(length)
              } else {
                while (true) {
                  if (call.isCanceled()) throw OperationCanceledException()
                  val bytesRead = source.read(buffer.wrapRemaining())
                  if (bytesRead == -1) break
                  buffer.advance(bytesRead)
                  buffer.ensureHeadroom()
                }
              }
              fetchTimeline[url] = longArrayOf(enqueuedAt, headersAt, SystemClock.elapsedRealtime())
              onSuccess(buffer, response.header("Content-Type"))
            } catch (e: Exception) {
              fetchTimeline.remove(url)
              buffer.free()
              onFailure(e)
            }
            onComplete()
          }
        }
      }
    })
  }

  override fun drain() {
    val shouldClose = synchronized(stateLock) {
      if (draining) return
      draining = true
      activeCount == 0
    }
    if (shouldClose) {
      shutdown()
    }
  }

  override fun clearCache(onCleared: (Result<Long>) -> Unit) {
    try {
      val thumbnails = client.cache!!
      val avatars = avatarClient.cache
      val size = thumbnails.size() + (avatars?.size() ?: 0)
      thumbnails.evictAll()
      avatars?.evictAll()
      onCleared(Result.success(size))
    } catch (e: Exception) {
      onCleared(Result.failure(e))
    }
  }
}
