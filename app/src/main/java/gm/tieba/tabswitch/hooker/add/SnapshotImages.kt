package gm.tieba.tabswitch.hooker.add

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.XposedContext.Companion.hookBeforeMethod
import gm.tieba.tabswitch.bridge.XposedBridge
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.dao.MAX_SNAPSHOT_IMAGES
import gm.tieba.tabswitch.dao.MAX_SNAPSHOT_IMAGE_BYTES
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.dao.ThreadSnapshotStore
import gm.tieba.tabswitch.dao.isSnapshotPlaceholder
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.util.Logger
import gm.tieba.tabswitch.util.toByteBuffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val LOADER_PACKAGE = "com.baidu.tbadk.core.util.resourceLoaderProc."

// 大图缓存通过最后一个斜杠和扩展名截取图片名，标记不能再含路径分隔符。
private const val IMAGE_MARKER = "#ts-snapshot-v2-"
private val imageFields = listOf("origin_src", "big_cdn_src", "cdn_src", "src", "big_src", "cdn_src_active")
private val imageHosts = setOf(
    "tiebapic.baidu.com", "imgsa.baidu.com", "imgsrc.baidu.com", "imgsrc.baidu.com.cn",
    "hiphotos.baidu.com", "tiebapic.cdn.bcebos.com"
)

// 恢复的快照也可能来自外部文件。仅允许贴吧图片地址，重定向同样逐跳检查。
internal fun snapshotImageUrl(raw: String): String? {
    if (raw.length !in 1..4096) return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    if ((uri.scheme != "https" && uri.scheme != "http") || uri.userInfo != null || uri.port != -1) return null
    val host = uri.host?.lowercase() ?: return null
    if (host !in imageHosts && !host.endsWith(".hiphotos.baidu.com")) return null
    if (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") return null
    return "https:" + raw.substringAfter(':').substringBefore('#')
}

internal class SnapshotPicture(val urls: List<String>) {
    val key = MessageDigest.getInstance("SHA-256").digest(urls.first().toByteArray()).toHexString()
}

// 兼容窗口三个版本的 PbList 用 first_floor，PbPage 还会在 first_floor_post 和
// post_list 重复同一楼。按图片去重下载，回放则要修改每一处引用。只处理 type=3 的配图。
internal fun snapshotPictures(response: Any, visit: (Any, SnapshotPicture) -> Unit) {
    val data = XposedHelpers.getObjectField(response, "data") ?: return
    fun field(obj: Any?, name: String) = runCatching { XposedHelpers.getObjectField(obj, name) }.getOrNull()
    val posts = sequenceOf(field(data, "first_floor"), field(data, "first_floor_post")) +
        (field(data, "post_list") as? List<*>).orEmpty().asSequence()
    for (post in posts.filterNotNull()) {
        for (name in listOf("content", "pic_content", "no_pic_content")) {
            val parts = field(post, name) as? List<*> ?: continue
            for (part in parts) {
                if (part == null || field(part, "type") != 3) continue
                val urls = imageFields.mapNotNull { key ->
                    (field(part, key) as? String)?.let(::snapshotImageUrl)
                }.distinct()
                if (urls.isNotEmpty()) visit(part, SnapshotPicture(urls))
            }
        }
    }
}

// 使用 fragment 隔离宿主的内存缓存键，未命中时原 URL 仍可联网加载。
internal fun linkSnapshotPictures(response: Any, tid: String, saved: Set<String>): Int {
    var linked = 0
    snapshotPictures(response) { part, picture ->
        if (picture.key !in saved) return@snapshotPictures
        // src 有时只有相对路径，富文本与查看器对几种地址的优先级也不同。
        val suffix = IMAGE_MARKER + tid + "-" + picture.key
        for (name in imageFields) {
            val url = XposedHelpers.getObjectField(part, name) as? String
            if (url.isNullOrEmpty() && name != "cdn_src" && name != "big_cdn_src") continue
            val target = url?.let(::snapshotImageUrl) ?: picture.urls.first()
            XposedHelpers.setObjectField(part, name, target + suffix)
        }
        linked++
    }
    return linked
}

private val markerPattern = Regex("([1-9][0-9]{0,18})-([0-9a-f]{64})")

internal fun snapshotImageRef(url: String): Pair<String, String>? {
    val index = url.indexOf(IMAGE_MARKER)
    if (index < 0 || snapshotImageUrl(url.substring(0, index)) == null) return null
    val match = markerPattern.matchEntire(url.substring(index + IMAGE_MARKER.length)) ?: return null
    return match.groupValues[1] to match.groupValues[2]
}

internal object SnapshotImages {
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val loggedReplay = AtomicBoolean()
    private val replayExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TiebaTS-SnapshotReplay").apply { isDaemon = true }
    }
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TiebaTS-SnapshotImages").apply { isDaemon = true }
    }
    private val diskFile by lazy {
        runCatching { findClass(LOADER_PACKAGE + "BigImageLoaderProc").getMethod("getFileInfo", String::class.java) }.getOrNull()
    }
    private val cachedPreview by lazy {
        runCatching {
            findClass(LOADER_PACKAGE + "AbstractImageLoaderProc").getMethod(
                "loadBdImageFromLocal", String::class.java, Int::class.javaPrimitiveType
            )
        }.getOrNull()
    }
    // 23.1.1.0 BdImage 改为 uf。直接从加载器的具体返回类型取类，避免误绑旧版同名类。
    private val imageType by lazy {
        cachedPreview?.returnType ?: findClass("com.baidu.adp.widget.ImageView.BdImage")
    }
    private val rawBitmap by lazy {
        imageType.declaredMethods.single {
            it.name in setOf("getRawBitmap", "p") && it.parameterCount == 0 && it.returnType == Bitmap::class.java
        }
    }
    private val imageConstructor by lazy {
        imageType.getConstructor(Bitmap::class.java, Boolean::class.javaPrimitiveType,
            String::class.java, ByteArray::class.java)
    }

    // 只排队 tid。执行时重读已提交的快照，预览升级后以最终保存的首屏为准。
    fun schedule(tid: String) {
        if (!pending.add(tid)) return
        try {
            executor.execute {
                pending.remove(tid)
                runCatching { collect(tid) }.onFailure { Logger.log("快照图片保存失败 tid=$tid: $it") }
            }
        } catch (failure: Throwable) {
            pending.remove(tid)
            Logger.log("快照图片排队失败 tid=$tid: $failure")
        }
    }

    private fun collect(tid: String) {
        if (!getBoolean("collect_snapshot")) return
        val snapshot = ThreadSnapshotStore.get(tid) ?: return
        if (snapshot.data.isEmpty()) return
        val response = parseSavedSnapshot(tid, snapshot.data) ?: return
        val saved = ThreadSnapshotStore.imageKeys(tid)
        val missing = linkedMapOf<String, SnapshotPicture>()
        snapshotPictures(response) { _, picture ->
            if (picture.key !in saved && saved.size + missing.size < MAX_SNAPSHOT_IMAGES) {
                missing[picture.key] = picture
            }
        }
        if (missing.isEmpty()) return
        var added = 0
        for ((key, picture) in missing) {
            if (!getBoolean("collect_snapshot") || pending.contains(tid)) break
            val bytes = picture.urls.firstNotNullOfOrNull { url ->
                if (!getBoolean("collect_snapshot") || !ThreadSnapshotStore.contains(tid)) return
                cachedImage(url) ?: runCatching { download(url) }.getOrNull()
            } ?: picture.urls.firstNotNullOfOrNull(::readPreview) ?: continue
            if (!getBoolean("collect_snapshot")) break
            if (ThreadSnapshotStore.saveImage(snapshot, key, bytes)) {
                added++
            } else if (key !in ThreadSnapshotStore.imageKeys(tid)) {
                // 恢复可能抢先补了这一张。仅在快照失效或额度已满时停止后续下载。
                break
            }
        }
        Logger.log("快照图片 tid=$tid 待保存=${missing.size} 已保存=$added")
    }

    private fun cachedImage(url: String): ByteArray? = runCatching {
        val file = diskFile?.invoke(null, url) as? File ?: return null
        if (file.length() !in 1L..MAX_SNAPSHOT_IMAGE_BYTES.toLong()) return null
        file.inputStream().use { toByteBuffer(it, MAX_SNAPSHOT_IMAGE_BYTES).array() }.takeIf(::usableImage)
    }.getOrNull()

    // 老快照原链接失效时，尝试保留宿主已看过的静态预览。三版富文本加载类型均为 17/18/38。
    private fun readPreview(url: String): ByteArray? {
        val load = cachedPreview ?: return null
        for (type in listOf(17, 18, 38)) {
            val bytes = runCatching {
                val image = load.invoke(null, url, type) ?: return@runCatching null
                val bitmap = rawBitmap.invoke(image) as? Bitmap ?: return@runCatching null
                if (bitmap.isRecycled || bitmap.byteCount > MAX_SNAPSHOT_IMAGE_BYTES) return@runCatching null
                if (isPlaceholderPreview(bitmap.width, bitmap.height, bitmap::getPixel)) return@runCatching null
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) return@runCatching null
                if (output.size() in 1..MAX_SNAPSHOT_IMAGE_BYTES) output.toByteArray() else null
            }.getOrNull()
            if (bytes != null) return bytes
        }
        return null
    }

    private fun download(url: String): ByteArray? {
        var target = URL(url)
        repeat(3) {
            val connection = target.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 6000
                connection.readTimeout = 10000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Referer", "https://tieba.baidu.com/")
                when (connection.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: return null
                        target = URL(snapshotImageUrl(URL(target, location).toString()) ?: return null)
                    }
                    HttpURLConnection.HTTP_OK -> {
                        val size = connection.contentLengthLong
                        if (size > MAX_SNAPSHOT_IMAGE_BYTES || size == 0L) return null
                        val bytes = connection.inputStream.use { toByteBuffer(it, MAX_SNAPSHOT_IMAGE_BYTES).array() }
                        if (size > 0 && bytes.size.toLong() != size) return null
                        return bytes.takeIf(::usableImage)
                    }
                    else -> return null
                }
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    private fun usableImage(bytes: ByteArray) = !isSnapshotPlaceholder(bytes) && bounds(bytes) != null

    private fun bounds(bytes: ByteArray): BitmapFactory.Options? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return options.takeIf { it.outWidth > 0 && it.outHeight > 0 }
    }

    // 图片加载器 的后台任务先调 getFromLocal(url,key,w,h,取消对象,Object[])，
    // 返回非空 BdImage 才结束查找。只挂具体返回类型，跳过泛型桥接方法。
    fun hook() {
        hookSafely("collect_snapshot", "Fresco") { hookFresco() }
        for (loader in listOf("AbstractImageLoaderProc", "ImageLoaderProc", "BigImageLoaderProc")) {
            hookSafely("collect_snapshot", loader) {
                val method = findClass(LOADER_PACKAGE + loader).declaredMethods.single { method ->
                    val types = method.parameterTypes
                    method.name == "getFromLocal" && method.returnType == imageType && !method.isBridge &&
                        types.size == 6 && types[0] == String::class.java && types[1] == String::class.java &&
                        types[2] == Int::class.javaPrimitiveType && types[3] == Int::class.javaPrimitiveType &&
                        !types[4].isPrimitive && types[5] == Array<Any>::class.java
                }
                hookBeforeMethod(method) { param ->
                    val url = param.args[0] as? String ?: return@hookBeforeMethod
                    val (tid, key) = snapshotImageRef(url) ?: return@hookBeforeMethod
                    if (!getBoolean("collect_snapshot")) return@hookBeforeMethod
                    val bytes = ThreadSnapshotStore.image(tid, key) ?: return@hookBeforeMethod
                    val options = bounds(bytes) ?: return@hookBeforeMethod
                    // 保留原始压缩数据给大图查看器，限制单次位图解码的像素数。
                    options.inJustDecodeBounds = false
                    options.inSampleSize = snapshotSampleSize(options.outWidth, options.outHeight)
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return@hookBeforeMethod
                    val gif = options.outMimeType == "image/gif"
                    val raw = if (gif || loader == "BigImageLoaderProc") bytes else null
                    param.result = imageConstructor.newInstance(bitmap, gif, param.args[1], raw)
                    logReplay(tid, bytes.size, loader)
                }
            }
        }
    }

    // 正文 TbRichTextImage 走 Fresco。三版 NetworkFetchProducer 均经 NetworkFetcher 接口
    // 调用 fetch(FetchState, Callback)，钩实现类的桥接入口，避开各版不同名的具体状态类型。
    private fun hookFresco() {
        val producers = "com.facebook.imagepipeline.producers."
        val fetcher = findClass(producers + "NetworkFetcher")
        val state = findClass(producers + "FetchState")
        val callback = findClass(producers + "NetworkFetcher\$Callback")
        val getUri = state.getMethod("getUri")
        val respond = callback.getMethod("onResponse", java.io.InputStream::class.java, Int::class.javaPrimitiveType)
        val fail = callback.getMethod("onFailure", Throwable::class.java)
        // 23.0.1.0 / 22.15.5.0 / 22.15.1.1，另两版的同名类均未实现 NetworkFetcher。
        // 23.1.1.0 xh8 实现 NetworkFetcher，旧版同名类没有 fetch 桥接方法。
        val method = listOf("xh8", "ff8", "od8", "h48").firstNotNullOf { name ->
            runCatching {
                val type = findClass("com.baidu.tieba.$name")
                if (!fetcher.isAssignableFrom(type)) return@runCatching null
                type.getDeclaredMethod("fetch", state, callback).takeIf { it.returnType == Void.TYPE }
            }.getOrNull()
        }
        hookBeforeMethod(method) { param ->
            val url = getUri.invoke(param.args[0])?.toString() ?: return@hookBeforeMethod
            val (tid, key) = snapshotImageRef(url) ?: return@hookBeforeMethod
            if (!getBoolean("collect_snapshot")) return@hookBeforeMethod
            val receiver = param.thisObject
            val args = param.args.copyOf()
            // 与补图下载分开调度，避免一个失效链接阻塞本地回放。取消收藏后仍可走原请求。
            replayExecutor.execute {
                val bytes = runCatching { ThreadSnapshotStore.image(tid, key) }.getOrNull()
                runCatching {
                    if (bytes == null) {
                        XposedBridge.invokeOriginalMethod(method, receiver, args)
                    } else {
                        respond.invoke(args[1], bytes.inputStream(), bytes.size)
                        logReplay(tid, bytes.size, "Fresco")
                    }
                }.onFailure { error -> runCatching { fail.invoke(args[1], error) } }
            }
            param.result = null
        }
    }

    private fun logReplay(tid: String, size: Int, loader: String) {
        if (loggedReplay.compareAndSet(false, true)) {
            Logger.log("快照图片本地回放 tid=$tid size=$size loader=$loader")
        }
    }
}

// 宿主的预览缓存只返回解码后的位图，无法比对 JPEG 摘要。匹配实测尺寸及徽标、背景的多个色点。
internal fun isPlaceholderPreview(width: Int, height: Int, pixel: (Int, Int) -> Int): Boolean {
    if (width != 238 || height != 238) return false
    fun matches(x: Int, y: Int, rgb: Int): Boolean {
        val actual = pixel(x, y)
        for (shift in 0..16 step 8) {
            val delta = ((actual shr shift) and 255) - ((rgb shr shift) and 255)
            if (delta !in -16..16) return false
        }
        return true
    }
    return matches(60, 60, 0xf6deb0) && matches(225, 60, 0xc8befb) && matches(90, 90, 0x332e92) &&
        matches(150, 90, 0xef648e) && matches(120, 150, 0x2eb6ff) && matches(225, 225, 0xf5ccde)
}

internal fun snapshotSampleSize(width: Int, height: Int): Int {
    var sample = 1
    while ((width.toLong() / sample) * (height.toLong() / sample) > 4_194_304L ||
        maxOf(width, height) / sample > 8192) sample *= 2
    return sample
}
