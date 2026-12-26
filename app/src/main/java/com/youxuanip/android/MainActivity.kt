package com.youxuanip.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

data class ScanResult(val ip: String, val latencyMs: Long?, val status: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { YouXuanScreen() } }
    }
}

@Composable
private fun YouXuanScreen() {
    val scope = rememberCoroutineScope()
    var results by remember { mutableStateOf(emptyList<ScanResult>()) }
    var running by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("准备就绪：从 Cloudflare 官方 IPv4 网段获取候选地址") }

    suspend fun loadRanges(): List<String> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val connection = URL("https://www.cloudflare.com/ips-v4").openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        try {
            connection.inputStream.bufferedReader().use { it.readLines().filter(String::isNotBlank) }
        } finally { connection.disconnect() }
    }

    fun candidates(ranges: List<String>): List<String> = ranges.take(8).mapNotNull { cidr ->
        val parts = cidr.substringBefore("/").split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) null else "${parts[0]}.${parts[1]}.${parts[2]}.${(parts[3] + 1).coerceAtMost(254)}"
    }.distinct()

    suspend fun probe(ip: String): ScanResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, 443), 2500)
            }
            ScanResult(ip, (System.nanoTime() - start) / 1_000_000, "可连接")
        } catch (_: Exception) {
            ScanResult(ip, null, "超时/不可达")
        }
    }

    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text("优选IP", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Cloudflare IPv4 · TCP 443", color = MaterialTheme.colorScheme.secondary)
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !running, onClick = {
                scope.launch {
                    running = true
                    results = emptyList()
                    message = "正在获取官方网段…"
                    try {
                        val ips = candidates(loadRanges())
                        message = "正在并发测试 ${ips.size} 个候选 IP…"
                        val tested = coroutineScope {
                            ips.map { ip -> async { probe(ip) } }.awaitAll()
                        }
                        results = tested.sortedBy { it.latencyMs ?: Long.MAX_VALUE }
                        message = "测试完成：${results.count { it.latencyMs != null }} 个可连接"
                    } catch (e: Exception) {
                        message = "测试失败：${e.message ?: "网络错误"}"
                    } finally { running = false }
                }
            }) { Text(if (running) "测试中…" else "开始优选") }
            Spacer(Modifier.width(12.dp))
            OutlinedButton(onClick = { results = emptyList(); message = "结果已清空" }, enabled = !running) { Text("清空") }
        }
        Spacer(Modifier.height(12.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(12.dp))
        Text("测试结果（按延迟排序）", fontWeight = FontWeight.SemiBold)
        HorizontalDivider()
        LazyColumn {
            items(results) { item ->
                ListItem(
                    headlineContent = { Text(item.ip, fontWeight = FontWeight.Medium) },
                    supportingContent = { Text(item.status) },
                    trailingContent = { Text(item.latencyMs?.let { "${it} ms" } ?: "—") }
                )
                HorizontalDivider()
            }
        }
    }
}
