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

    val visibleItems = when (tab) {
        "收藏" -> results.filter { it.ip in favorites } + history.filter { it.ip in favorites && results.none { r -> r.ip == it.ip } }
        "历史" -> history
        else -> results
    }.filter { item ->
        regionFilter.isBlank() || listOf(item.country, item.region, item.isp).any { it.contains(regionFilter, ignoreCase = true) }
    }.distinctBy { it.ip }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wideWindow = maxWidth >= 700.dp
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
                    horizontal = if (wideWindow) 24.dp else 16.dp,
                    vertical = 12.dp
                )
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
                label = { Text("自定义 IP（支持多行或逗号分隔）") },
                minLines = 2,
                maxLines = 4
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(enabled = !running, onClick = {
                    scope.launch {
                        try {
                            message = "正在获取 Cloudflare 官方 IPv4 网段…"
                            val ips = expandRanges(loadRanges())
                            runScan(ips)
                        } catch (e: Exception) { message = "获取网段失败：${e.message}" }
                    }
                }) { Text(if (running) "测试中…" else "自动扫描") }
                OutlinedButton(enabled = !running, onClick = {
                    val ips = Regex("""(?:\d{1,3}\.){3}\d{1,3}""").findAll(customText).map { it.value }
                        .filter { ip -> ip.split(".").all { part -> part.toIntOrNull()?.let { it in 0..255 } == true } }.toList()
                    scope.launch { runScan(ips) }
                }) { Text("测试输入 IP") }
                OutlinedButton(enabled = !running, onClick = { results = emptyList(); message = "当前结果已清空" }) { Text("清空") }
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
                    ListItem(
                        headlineContent = { Text(item.ip, fontWeight = FontWeight.SemiBold) },
                        supportingContent = {
                            Column {
                                Text(item.location.ifBlank { item.status })
                                if (item.isp.isNotBlank()) Text(item.isp, style = MaterialTheme.typography.bodySmall)
                            }
                        },
                        trailingContent = {
                            Column(horizontalAlignment = Alignment.End) {
                                Text(item.latencyMs?.let { "${it} ms" } ?: "超时")
                                TextButton(onClick = { toggleFavorite(item.ip) }) {
                                    Text(if (item.ip in favorites) "★ 已收藏" else "☆ 收藏")
                                }
                            }
                        }
                    )
                    HorizontalDivider()
                }
                }
            }
        }
    }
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
