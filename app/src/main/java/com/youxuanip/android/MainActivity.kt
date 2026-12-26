package com.youxuanip.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SNIHostName

private const val PREFS = "youxuanip_store"
private const val KEY_FAVORITES = "favorites"
private const val KEY_HISTORY = "history"

data class ScanResult(
    val ip: String,
    val latencyMs: Long?,
    val status: String,
    val country: String = "",
    val region: String = "",
    val isp: String = ""
) {
    val location: String get() = listOf(country, region).filter { it.isNotBlank() }.joinToString(" · ")
}

data class SpeedResult(val downloadMbps: Double, val uploadMbps: Double)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { YouXuanScreen() } }
    }
}

@Composable
private fun YouXuanScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf("扫描") }
    var results by remember { mutableStateOf(emptyList<ScanResult>()) }
    var favorites by remember { mutableStateOf(prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()) }
    var history by remember { mutableStateOf(readHistory(prefs)) }
    var running by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("准备就绪。可扫描 Cloudflare 官方网段，也可输入自定义 IP。") }
    var customText by remember { mutableStateOf(prefs.getString("custom_ips", "").orEmpty()) }
    var regionFilter by remember { mutableStateOf(prefs.getString("region_filter", "").orEmpty()) }
    var scanPort by remember { mutableStateOf(prefs.getInt("scan_port", 443).toString()) }
    var timeoutMs by remember { mutableStateOf(prefs.getInt("timeout_ms", 2500).toString()) }
    var speedText by remember { mutableStateOf("尚未测速") }
    var speedResult by remember { mutableStateOf<SpeedResult?>(null) }
    var selectedIps by remember { mutableStateOf<Set<String>>(emptySet()) }
    var ipSpeeds by remember { mutableStateOf<Map<String, Double>>(emptyMap()) }
    var ipSpeedErrors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var speedTestingIps by remember { mutableStateOf<Set<String>>(emptySet()) }


    val exportConfigLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                val config = JSONObject().apply {
                    put("format", "youxuanip-config")
                    put("version", 1)
                    put("favorites", org.json.JSONArray(favorites.toList()))
                    put("customIps", customText)
                    put("regionFilter", regionFilter)
                    put("port", scanPort.toIntOrNull() ?: 443)
                    put("timeoutMs", timeoutMs.toIntOrNull() ?: 2500)
                }
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(config.toString(2)) }
                    ?: error("无法写入所选文件")
                message = "配置导出成功"
            }.onFailure { message = "配置导出失败：${it.message}" }
        }
    }
    val importConfigLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: error("无法读取所选文件")
                val config = JSONObject(raw)
                require(config.optString("format") == "youxuanip-config") { "配置文件格式不正确" }
                customText = config.optString("customIps", "")
                prefs.edit().putString("custom_ips", customText).apply()
                regionFilter = config.optString("regionFilter", "")
                prefs.edit().putString("region_filter", regionFilter).apply()
                scanPort = config.optInt("port", 443).toString()
                prefs.edit().putInt("scan_port", scanPort.toInt()).apply()
                timeoutMs = config.optInt("timeoutMs", 2500).toString()
                prefs.edit().putInt("timeout_ms", timeoutMs.toInt()).apply()
                val imported = buildSet {
                    val array = config.optJSONArray("favorites") ?: org.json.JSONArray()
                    for (i in 0 until array.length()) add(array.optString(i))
                }
                favorites = imported
                prefs.edit().putStringSet(KEY_FAVORITES, imported).apply()
                message = "配置导入成功：收藏 ${imported.size} 个 IP"
            }.onFailure { message = "配置导入失败：${it.message}" }
        }
    }

    fun saveFavorites(next: Set<String>) {
        favorites = next
        prefs.edit().putStringSet(KEY_FAVORITES, next).apply()
    }
    fun toggleFavorite(ip: String) {
        saveFavorites(if (ip in favorites) favorites - ip else favorites + ip)
    }
    fun saveHistory(item: ScanResult) {
        val next = (listOf(item) + history.filterNot { it.ip == item.ip }).take(100)
        history = next
        prefs.edit().putString(KEY_HISTORY, next.joinToString("\n") {
            listOf(it.ip, it.latencyMs?.toString().orEmpty(), it.status, it.country, it.region, it.isp)
                .joinToString("\t") { value -> value.replace("\t", " ").replace("\n", " ") }
        }).apply()
    }

    suspend fun loadRanges(): List<String> = withContext(Dispatchers.IO) {
        val connection = URL("https://www.cloudflare.com/ips-v4").openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        try {
            connection.inputStream.bufferedReader().use { it.readLines().filter(String::isNotBlank) }
        } finally { connection.disconnect() }
    }

    fun expandRanges(ranges: List<String>): List<String> {
        val output = linkedSetOf<String>()
        ranges.forEach { cidr ->
            val parts = cidr.split("/")
            val octets = parts[0].split(".").mapNotNull(String::toLongOrNull)
            val prefix = parts.getOrNull(1)?.toIntOrNull() ?: return@forEach
            if (octets.size != 4 || prefix !in 0..32) return@forEach
            val ipValue = octets.fold(0L) { acc, octet -> (acc shl 8) or octet }
            val hostBits = 32 - prefix
            val blockSize = 1L shl hostBits
            val network = (ipValue / blockSize) * blockSize
            val usable = (blockSize - 2).coerceAtLeast(1)
            val count = minOf(12L, usable)
            val step = (usable / count).coerceAtLeast(1)
            var offset = 1L
            repeat(count.toInt()) {
                val value = network + offset
                if (value < network + blockSize - 1) {
                    output += listOf(24, 16, 8, 0).joinToString(".") { shift -> ((value shr shift) and 255).toString() }
                }
                offset += step
            }
        }
        return output.take(120)
    }

    suspend fun probe(ip: String): ScanResult = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        try {
            Socket().use { it.connect(InetSocketAddress(ip, scanPort.toIntOrNull()?.coerceIn(1, 65535) ?: 443), timeoutMs.toIntOrNull()?.coerceIn(500, 15000) ?: 2500) }
            ScanResult(ip, (System.nanoTime() - start) / 1_000_000, "TCP ${scanPort} 可连接")
        } catch (_: Exception) {
            ScanResult(ip, null, "超时或不可达")
        }
    }

    suspend fun lookupGeo(item: ScanResult): ScanResult = withContext(Dispatchers.IO) {
        if (item.latencyMs == null) return@withContext item
        try {
            val url = URL("https://ipwho.is/${item.ip}")
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            try {
                val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                if (json.optBoolean("success", false)) item.copy(
                    country = json.optString("country"),
                    region = json.optString("region"),
                    isp = json.optJSONObject("connection")?.optString("isp").orEmpty()
                ) else item
            } finally { connection.disconnect() }
        } catch (_: Exception) { item }
    }

    // 支持直接输入 IPv4，也支持粘贴一个或多个 TXT 订阅地址。
    suspend fun resolveCustomInput(rawText: String): List<String> = withContext(Dispatchers.IO) {
        val ipPattern = Regex("""(?<![0-9.])(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?![0-9.])""")
        val found = linkedSetOf<String>()
        fun collectIps(text: String) {
            ipPattern.findAll(text).forEach { match ->
                val ip = match.value
                if (ip.split(".").all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }) found += ip
            }
        }
        collectIps(rawText)
        val urls = Regex("""https?://[^\s,，]+""", RegexOption.IGNORE_CASE)
            .findAll(rawText).map { it.value.trimEnd(')', ']', '}', '>', '，', ',', '。', ';') }.distinct().toList()
        urls.forEach { address ->
            val parsed = URL(address)
            require(parsed.protocol.equals("http", true) || parsed.protocol.equals("https", true)) { "仅支持 HTTP/HTTPS TXT 地址" }
            val connection = (parsed.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "YouXuanIP-Android/0.4")
                setRequestProperty("Accept", "text/plain,*/*")
            }
            try {
                val code = connection.responseCode
                require(code in 200..299) { "TXT 下载失败（HTTP " + code + "）：" + address }
                val body = connection.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= 2 * 1024 * 1024) { "TXT 文件超过 2 MiB 限制：" + address }
                        output.write(buffer, 0, n)
                    }
                    output.toByteArray().toString(Charsets.UTF_8)
                }
                collectIps(body)
            } finally { connection.disconnect() }
        }
        found.toList()
    }

    suspend fun scanCustomInput() {
        if (running) return
        running = true
        try {
            val hasUrl = Regex("""https?://[^\s,，]+""", RegexOption.IGNORE_CASE).containsMatchIn(customText)
            message = if (hasUrl) "正在下载 TXT 地址并提取 IPv4…" else "正在识别输入的 IPv4 地址…"
            val ips = resolveCustomInput(customText)
            if (ips.isEmpty()) {
                message = "TXT 下载完成，但没有识别到有效 IPv4 地址"
                return
            }
            message = "已识别 " + ips.size + " 个 IP，开始连通性测试…"
            runScan(ips)
        } catch (e: Exception) {
            message = "读取 TXT / IP 失败：" + (e.message ?: "网络错误")
        } finally { running = false }
    }

    suspend fun runScan(ips: List<String>) {
        if (ips.isEmpty()) { message = "没有识别到有效 IPv4 地址"; return }
        running = true
        results = emptyList()
        message = "正在测试 ${ips.size} 个 IP…"
        try {
            val tested = coroutineScope {
                val gate = Semaphore(16)
                ips.distinct().take(120).map { ip -> async { gate.withPermit { probe(ip) } } }.awaitAll()
            }
            val online = tested.filter { it.latencyMs != null }.sortedBy { it.latencyMs }
            message = "连通性测试完成，正在查询前 ${minOf(20, online.size)} 个可用 IP 的归属地…"
            val enriched = coroutineScope {
                online.take(20).map { async { lookupGeo(it) } }.awaitAll()
            }
            val merged = (enriched + online.drop(20) + tested.filter { it.latencyMs == null })
                .sortedBy { it.latencyMs ?: Long.MAX_VALUE }
            results = merged
            merged.forEach { saveHistory(it) }
            message = "完成：${online.size} 个可连接 / ${tested.size} 个已测试"
        } catch (e: Exception) {
            message = "测试失败：${e.message ?: "网络错误"}"
        } finally { running = false }
    }

    suspend fun measureSpeed(): SpeedResult = withContext(Dispatchers.IO) {
        fun transfer(path: String, upload: Boolean): Double {
            val url = URL("https://speed.cloudflare.com/$path")
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = 12000
            connection.readTimeout = 30000
            val bytes = if (upload) ByteArray(1_000_000) else null
            return try {
                val start = System.nanoTime()
                if (upload) {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/octet-stream")
                    connection.outputStream.use { it.write(bytes!!) }
                }
                val stream = connection.inputStream
                var total = 0L
                stream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                    }
                }
                val seconds = ((System.nanoTime() - start) / 1_000_000_000.0).coerceAtLeast(0.001)
                val measured = if (upload) bytes!!.size.toLong() else total
                (measured * 8.0 / seconds) / 1_000_000.0
            } finally { connection.disconnect() }
        }
        val down = transfer("__down?bytes=5000000", false)
        val up = transfer("__up", true)
        SpeedResult(down, up)
    }

    // 单次采样函数：用于快速筛选或候选 IP 的精确复测。
    suspend fun measureIpDownloadSample(ip: String, sampleBytes: Long, totalTimeoutMs: Long): Double = withContext(Dispatchers.IO) {
        val startedAt = System.nanoTime()
        val deadlineNanos = startedAt + totalTimeoutMs * 1_000_000L
        val raw = Socket()
        var stage = "TCP 连接"
        try {
            raw.tcpNoDelay = true
            raw.soTimeout = 4000
            raw.connect(InetSocketAddress(ip, 443), 3000)
            check(System.nanoTime() < deadlineNanos) { "TCP 连接超时" }

            stage = "TLS 握手"
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, "speed.cloudflare.com", 443, true) as javax.net.ssl.SSLSocket
            tls.soTimeout = 4000
            tls.sslParameters = tls.sslParameters.apply {
                serverNames = listOf(SNIHostName("speed.cloudflare.com"))
                endpointIdentificationAlgorithm = "HTTPS"
                applicationProtocols = arrayOf("http/1.1")
            }
            tls.startHandshake()
            check(System.nanoTime() < deadlineNanos) { "TLS 握手超时" }

            stage = "HTTP 响应头"
            val request = buildString {
                append("GET /__down?bytes=$sampleBytes HTTP/1.1\r\n")
                append("Host: speed.cloudflare.com\r\n")
                append("User-Agent: YouXuanIP-Android/0.4\r\n")
                append("Accept: */*\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Connection: close\r\n\r\n")
            }
            tls.outputStream.apply {
                write(request.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val input = java.io.BufferedInputStream(tls.inputStream, 32 * 1024)
            fun checkDeadline() {
                if (System.nanoTime() >= deadlineNanos) error("测速总超时（${totalTimeoutMs / 1000} 秒）")
            }
            fun readLineAscii(): String {
                val line = StringBuilder()
                var previous = -1
                while (true) {
                    checkDeadline()
                    val current = input.read()
                    if (current < 0) error("服务器提前关闭 HTTP 响应头")
                    if (previous == 13 && current == 10) {
                        if (line.isNotEmpty()) line.setLength(line.length - 1)
                        return line.toString()
                    }
                    line.append(current.toChar())
                    previous = current
                    if (line.length > 8192) error("HTTP 响应行过长")
                }
            }

            val statusLine = readLineAscii()
            if (!statusLine.startsWith("HTTP/1.1 200") && !statusLine.startsWith("HTTP/1.0 200")) {
                error("HTTP 请求失败：$statusLine")
            }
            val headers = mutableMapOf<String, String>()
            var headerBytes = statusLine.length
            while (true) {
                val line = readLineAscii()
                headerBytes += line.length
                if (headerBytes > 32768) error("HTTP 响应头过大")
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    headers[line.substring(0, separator).trim().lowercase()] =
                        line.substring(separator + 1).trim()
                }
            }

            val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
            val chunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            stage = "下载数据接收"
            val transferStartedAt = System.nanoTime()
            val buffer = ByteArray(32 * 1024)
            var total = 0L
            if (chunked) {
                while (total < sampleBytes) {
                    checkDeadline()
                    val sizeLine = readLineAscii().substringBefore(';').trim()
                    val chunkSize = sizeLine.toLongOrNull(16) ?: error("无效的 HTTP 分块长度")
                    if (chunkSize == 0L) {
                        while (readLineAscii().isNotEmpty()) Unit
                        break
                    }
                    var remaining = minOf(chunkSize, sampleBytes - total)
                    while (remaining > 0) {
                        checkDeadline()
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (n < 0) error("下载数据不完整：收到 $total 字节")
                        total += n
                        remaining -= n
                    }
                    if (total < sampleBytes && (input.read() != 13 || input.read() != 10)) {
                        error("HTTP 分块结束符异常")
                    }
                }
            } else {
                val targetBytes = if (contentLength >= 0) minOf(contentLength, sampleBytes) else sampleBytes
                while (total < targetBytes) {
                    checkDeadline()
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), targetBytes - total).toInt())
                    if (n < 0) error("下载数据不完整：收到 $total 字节")
                    total += n
                }
            }
            val elapsedSeconds = ((System.nanoTime() - transferStartedAt) / 1_000_000_000.0).coerceAtLeast(0.001)
            require(total > 0) { "服务器未返回下载数据" }
            total * 8.0 / elapsedSeconds / 1_000_000.0
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            throw IllegalStateException("$stage 超时", e)
        } catch (e: Exception) {
            throw IllegalStateException(e.message ?: "$stage 失败", e)
        } finally {
            runCatching { raw.close() }
        }
    }

    // 两阶段测速：4 MiB 快速初筛；达到 30 Mbps 的候选 IP 再用 16 MiB 精确复测。
    // 请求大小与实际采样量一致，避免请求近 100 MiB 后提前关闭连接。
    suspend fun measureIpDownload(ip: String): Double {
        val quickMbps = measureIpDownloadSample(ip, 4L * 1024L * 1024L, 12_000L)
        if (quickMbps < 30.0) return quickMbps
        return measureIpDownloadSample(ip, 16L * 1024L * 1024L, 12_000L)
    }
    val visibleItems = when (tab) {
        "收藏" -> results.filter { result -> result.ip in favorites } + history.filter { historic -> historic.ip in favorites && results.none { result -> result.ip == historic.ip } }
        "历史" -> history
        else -> results
    }.filter { item ->
        regionFilter.isBlank() || listOf(item.country, item.region, item.isp).any { it.contains(regionFilter, ignoreCase = true) }
    }.distinctBy { it.ip }

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val wideWindow = maxWidth >= 700.dp
        val compactWindow = maxWidth < 380.dp
        Row(Modifier.fillMaxSize()) {
            if (wideWindow) {
                NavigationRail {
                    Spacer(Modifier.height(12.dp))
                    listOf("扫描", "收藏", "历史", "测速", "设置").forEach { name ->
                        NavigationRailItem(
                            selected = tab == name,
                            onClick = { tab = name },
                            icon = { Text(when (name) { "扫描" -> "⌕"; "收藏" -> "★"; "历史" -> "◷"; "测速" -> "↗"; else -> "⚙" }) },
                            label = { Text(name) }
                        )
                    }
                }
            }
            Column(
                Modifier.weight(1f).fillMaxHeight().padding(
                    horizontal = if (wideWindow) 24.dp else 12.dp,
                    vertical = 12.dp
                ).widthIn(max = 900.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (!wideWindow) {
                    Text("优选IP", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text("Cloudflare IP 扫描 · 延迟优选 · 网络测速", color = MaterialTheme.colorScheme.secondary)
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("扫描", "收藏", "历史", "测速", "设置").forEach { name ->
                            FilterChip(selected = tab == name, onClick = { tab = name }, label = { Text(name) })
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Column(
                    Modifier.fillMaxSize().then(
                        if (tab == "设置" || tab == "测速") Modifier.verticalScroll(rememberScrollState())
                        else Modifier
                    )
                ) {

        if (tab == "设置") {
            Text("扫描设置", fontWeight = FontWeight.SemiBold)
            OutlinedTextField(value = scanPort, onValueChange = { scanPort = it.filter(Char::isDigit).take(5); prefs.edit().putInt("scan_port", scanPort.toIntOrNull() ?: 443).apply() },
                label = { Text("TCP 测试端口") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = timeoutMs, onValueChange = { timeoutMs = it.filter(Char::isDigit).take(5); prefs.edit().putInt("timeout_ms", timeoutMs.toIntOrNull() ?: 2500).apply() },
                label = { Text("单 IP 超时（毫秒）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = regionFilter, onValueChange = { regionFilter = it; prefs.edit().putString("region_filter", it).apply() },
                label = { Text("地区筛选关键词（国家/地区/运营商）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { exportConfigLauncher.launch("youxuanip-config.json") }) { Text("导出配置") }
                OutlinedButton(onClick = { importConfigLauncher.launch(arrayOf("application/json", "text/*")) }) { Text("导入配置") }
            }
            Text("配置包含收藏 IP、自定义 IP、地区筛选、端口和超时设置。")
        } else if (tab == "扫描") {

            OutlinedTextField(
                value = customText,
                onValueChange = { customText = it; prefs.edit().putString("custom_ips", it).apply() },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("自定义 IP / TXT 地址（支持多行、逗号或 URL）") },
                minLines = 2,
                maxLines = 4
            )
            if (compactWindow) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !running, modifier = Modifier.weight(1f), onClick = {
                    scope.launch {
                        try {
                            message = "正在获取 Cloudflare 官方 IPv4 网段…"
                            val ips = expandRanges(loadRanges())
                            runScan(ips)
                        } catch (e: Exception) { message = "获取网段失败：${e.message}" }
                    }
                        }) { Text(if (running) "测试中…" else "自动扫描") }
                        OutlinedButton(enabled = !running, modifier = Modifier.weight(1f), onClick = {
                    scope.launch { scanCustomInput() }
                        }) { Text("测试 IP / TXT") }
                    }
                    OutlinedButton(enabled = !running, modifier = Modifier.fillMaxWidth(), onClick = { results = emptyList(); message = "当前结果已清空" }) { Text("清空") }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !running, modifier = Modifier.weight(1f), onClick = { scope.launch { try { message = "正在获取 Cloudflare 官方 IPv4 网段…"; runScan(expandRanges(loadRanges())) } catch (e: Exception) { message = "获取网段失败：${e.message}" } } }) { Text(if (running) "测试中…" else "自动扫描") }
                    OutlinedButton(enabled = !running, modifier = Modifier.weight(1f), onClick = { scope.launch { scanCustomInput() } }) { Text("测试 IP / TXT") }
                    OutlinedButton(enabled = !running, onClick = { results = emptyList(); message = "当前结果已清空" }) { Text("清空") }
                }
            }
        } else if (tab == "测速") {
            Text("Cloudflare 网络测速", fontWeight = FontWeight.SemiBold)
            Text("通过 Cloudflare 测速节点测量当前网络下载与上传吞吐量。")
            Button(enabled = !running, onClick = {
                scope.launch {
                    running = true
                    speedText = "正在测速，请保持网络连接…"
                    try {
                        speedResult = measureSpeed()
                        speedText = "测速完成"
                    } catch (e: Exception) { speedText = "测速失败：${e.message ?: "网络错误"}" }
                    finally { running = false }
                }
            }) { Text(if (running) "测速中…" else "开始测速") }
            speedResult?.let {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text("下载速度", color = MaterialTheme.colorScheme.secondary)
                        Text(String.format("%.2f Mbps", it.downloadMbps), style = MaterialTheme.typography.headlineMedium)
                        Spacer(Modifier.height(12.dp))
                        Text("上传速度", color = MaterialTheme.colorScheme.secondary)
                        Text(String.format("%.2f Mbps", it.uploadMbps), style = MaterialTheme.typography.headlineMedium)
                    }
                }
            }
            Text(speedText)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (tab == "收藏") "已收藏 IP" else "最近测试记录", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                if (tab == "历史") TextButton(onClick = {
                    history = emptyList()
                    prefs.edit().remove(KEY_HISTORY).apply()
                }) { Text("清空历史") }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
        if (tab != "测速" && tab != "设置") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("结果：${visibleItems.size}", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                TextButton(enabled = visibleItems.isNotEmpty(), onClick = {
                    shareCsv(context, visibleItems)
                }) { Text("导出 CSV") }
            }
            HorizontalDivider()
            LazyColumn(Modifier.weight(1f)) {
                items(visibleItems, key = { it.ip }) { item ->
                    YouXuanIpCard(
                        item = item,
                        rank = visibleItems.indexOf(item) + 1,
                        favorite = item.ip in favorites,
                        onCopy = { context.getSystemService(android.content.ClipboardManager::class.java)
                            ?.setPrimaryClip(android.content.ClipData.newPlainText("IP", item.ip)) },
                        onRetest = { scope.launch {
                            message = "${item.ip} 正在重新检测 TCP 连通性…"
                            ipSpeeds = ipSpeeds - item.ip
                            ipSpeedErrors = ipSpeedErrors - item.ip
                            val fresh = probe(item.ip)
                            val geo = lookupGeo(fresh)
                            results = (listOf(geo) + results.filterNot { it.ip == item.ip }).sortedBy { it.latencyMs ?: Long.MAX_VALUE }
                            saveHistory(geo)
                            message = if (geo.latencyMs != null) "${item.ip} TCP 复测通过；下载尚未测速" else "${item.ip} TCP 复测失败：${geo.status}"
                        } },
                        selected = item.ip in selectedIps,
                        downloadMbps = ipSpeeds[item.ip],
                        downloadError = ipSpeedErrors[item.ip],
                        speedTesting = item.ip in speedTestingIps,
                        onSelect = { checked -> selectedIps = if (checked) selectedIps + item.ip else selectedIps - item.ip },
                        onSpeed = { if (item.ip !in speedTestingIps) scope.launch {
                            speedTestingIps = speedTestingIps + item.ip
                            ipSpeeds = ipSpeeds - item.ip
                            ipSpeedErrors = ipSpeedErrors - item.ip
                            message = "${item.ip} 正在进行 TLS / 下载测速…"
                            try {
                                val value = measureIpDownload(item.ip)
                                ipSpeeds = ipSpeeds + (item.ip to value)
                                ipSpeedErrors = ipSpeedErrors - item.ip
                                message = "${item.ip} 下载测速完成：${String.format("%.2f", value)} Mbps"
                            } catch (e: Exception) {
                                val reason = e.message ?: "连接错误"
                                ipSpeedErrors = ipSpeedErrors + (item.ip to reason)
                                message = "${item.ip} 下载测速失败：$reason（TCP 可用状态不会被覆盖）"
                            } finally { speedTestingIps = speedTestingIps - item.ip }
                        } },
                        onFavorite = { toggleFavorite(item.ip) }
                    )
                }
                }
            }
        }
    }
}

}

}

@Composable
private fun YouXuanIpCard(
    item: ScanResult,
    rank: Int,
    favorite: Boolean,
    selected: Boolean,
    downloadMbps: Double?,
    downloadError: String?,
    speedTesting: Boolean,
    onSelect: (Boolean) -> Unit,
    onCopy: () -> Unit,
    onRetest: () -> Unit,
    onSpeed: () -> Unit,
    onFavorite: () -> Unit
) {
    var expanded by remember(item.ip) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 370.dp
        val latency = item.latencyMs
        val available = latency != null
        val accent = if (available) Color(0xFF20B86A) else Color(0xFFDB6262)
        Column(
            Modifier.fillMaxWidth().padding(vertical = 5.dp)
                .border(1.6.dp, Brush.linearGradient(listOf(Color(0xFF9B5DE5), Color(0xFF29A8E0), Color(0xFF25B77A))), RoundedCornerShape(22.dp))
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(22.dp))
                .padding(if (compact) 11.dp else 14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = selected, onCheckedChange = onSelect, modifier = Modifier.size(36.dp))
                Spacer(Modifier.width(6.dp))
                Text("#$rank", modifier = Modifier.background(Color(0xFFFFD36A), RoundedCornerShape(8.dp)).padding(horizontal = 9.dp, vertical = 5.dp), fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(7.dp))
                Text(if (available) "可用" else "不可用", color = accent, fontWeight = FontWeight.Bold)
                if (!compact) {
                    Spacer(Modifier.width(7.dp))
                    Text("${item.ip}:443", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 2)
                }
            }
            if (compact) {
                Text("${item.ip}:443", fontWeight = FontWeight.Bold, modifier = Modifier.fillMaxWidth().padding(start = 8.dp, top = 5.dp))
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (available) "复测通过" else "待复测", color = accent, style = MaterialTheme.typography.labelMedium)
                Text("TCP 连通性", color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelMedium)
            }
            Text("入口/出口地区：${item.location.ifBlank { "未知地区" }}", modifier = Modifier.padding(top = 8.dp), fontWeight = FontWeight.Medium)
            Row(Modifier.fillMaxWidth().padding(top = 10.dp).background(Color(0xFFE6E6E6), RoundedCornerShape(14.dp)).padding(if (compact) 7.dp else 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricCell("延迟", latency?.let { "$it ms" } ?: "--", Color(0xFF2588D8), Modifier.weight(1f))
                MetricCell("下载", downloadMbps?.let { String.format("%.2f Mbps", it) } ?: when { speedTesting -> "测速中"; downloadError != null -> "失败"; else -> "未测速" }, Color(0xFF9B5DE5), Modifier.weight(1f)),
                MetricCell("丢包", "--", Color(0xFF25A879), Modifier.weight(1f))
                MetricCell("评分", latency?.let { "${(100 - it / 5).coerceIn(0, 100)}" } ?: "--", Color(0xFFE0A52C), Modifier.weight(1f))
            }
            Spacer(Modifier.height(9.dp))
            Text(
                when {
                    downloadMbps != null -> "下载测速完成：${String.format("%.2f Mbps", downloadMbps)}"
                    speedTesting -> "下载测速进行中…"
                    downloadError != null -> "下载测速失败：$downloadError"
                    available -> "TCP 端口可用，下载尚未测速；点击下方按钮执行独立测速"
                    else -> "TCP 不可用，暂不执行下载测速"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (downloadError != null) Color(0xFFDB6262) else MaterialTheme.colorScheme.secondary
            )
            LinearProgressIndicator(progress = { if (available) (1f - (latency!!.toFloat() / 300f)).coerceIn(0.05f, 1f) else 0f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp), color = accent)
            Text("验证：TCP 端口连通性（TLS/持续下载状态以测速结果为准）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(top = 8.dp))
            Text("网络类型：公网 IP    来源：扫描结果", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(top = 5.dp))
            if (item.isp.isNotBlank()) Text("运营商：${item.isp}", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.align(Alignment.Start)) { Text(if (expanded) "收起详情 ▲" else "查看详情（入口 / 落地 / IP 信息） ▼") }
            if (expanded) {
                Text("IP：${item.ip}\n国家/地区：${item.location.ifBlank { "未知" }}\n运营商：${item.isp.ifBlank { "未知" }}\n检测状态：${item.status}", style = MaterialTheme.typography.bodySmall)
            }
            if (compact) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = onCopy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 2.dp)) { Text("复制") }
                    OutlinedButton(onClick = onRetest, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 2.dp)) { Text("重复测") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled = !speedTesting, onClick = onSpeed, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 2.dp)) { Text(if (speedTesting) "测速中" else "测速") }
                    OutlinedButton(onClick = onFavorite, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 2.dp)) { Text(if (favorite) "已收藏" else "收藏") }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    OutlinedButton(onClick = onCopy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text("复制") }
                    OutlinedButton(onClick = onRetest, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text("重复测") }
                    OutlinedButton(enabled = !speedTesting, onClick = onSpeed, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text(if (speedTesting) "测速中" else "测速") }
                    OutlinedButton(onClick = onFavorite, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp)) { Text(if (favorite) "已收藏" else "收藏") }
                }
            }
        }
    }
}

@Composable
private fun MetricCell(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = Color.DarkGray, style = MaterialTheme.typography.labelSmall)
        Text(value, color = color, fontWeight = FontWeight.Bold)
    }
}

private fun readHistory(prefs: android.content.SharedPreferences): List<ScanResult> {
    return prefs.getString(KEY_HISTORY, "").orEmpty().lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
        val p = line.split("\t")
        if (p.isEmpty()) null else ScanResult(
            ip = p[0],
            latencyMs = p.getOrNull(1)?.toLongOrNull(),
            status = p.getOrNull(2).orEmpty(),
            country = p.getOrNull(3).orEmpty(),
            region = p.getOrNull(4).orEmpty(),
            isp = p.getOrNull(5).orEmpty()
        )
    }.toList()
}

private fun shareCsv(context: Context, items: List<ScanResult>) {
    val csv = buildString {
        appendLine("IP,Latency(ms),Status,Country,Region,ISP")
        items.forEach { item ->
            val values = listOf(item.ip, item.latencyMs?.toString().orEmpty(), item.status, item.country, item.region, item.isp)
            appendLine(values.joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" })
        }
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/csv"
        putExtra(Intent.EXTRA_SUBJECT, "优选IP扫描结果")
        putExtra(Intent.EXTRA_TEXT, csv)
    }
    context.startActivity(Intent.createChooser(intent, "导出扫描结果"))
}
