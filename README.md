# YouXuanIP Android

原生 Android 优选 IP 工具 v3.0（Kotlin + Jetpack Compose），最低支持 Android 10（API 29）。

## 当前实现

- 从 Cloudflare 官方 IPv4 列表获取 CIDR，并生成候选 IP
- TCP 端口连通性与延迟检测，可调整端口和超时
- 有上限的并发探测，结果按延迟排序
- 查询可用 IP 的国家、地区和 ISP 信息
- 自定义 IP 批量输入
- 按国家、地区或运营商关键词筛选
- 收藏列表与最近 100 条历史记录（本机保存）
- Cloudflare 下载/上传测速
- 扫描结果 CSV 分享/导出
- JSON 配置导入/导出（收藏、自定义 IP、筛选词、端口、超时）
- GitHub Actions 自动构建 APK；推送 v* 标签可创建 Release

## 构建与下载

推送到 main 或手动运行 Actions 后，在仓库 **Actions → Android Build → Artifacts** 下载 APK。推送版本标签（例如 `v3.0`）会尝试创建 GitHub Release 并附加 APK。

## 当前限制

这是根据现有 IPA 可提取信息逐步重写的 Android 原生版本，并非已验证与 iOS 2.9.2 完全一致。当前扫描针对官方网段抽样生成候选地址，并非全网段穷举；地理信息依赖第三方 IP 信息服务，测速结果受当前网络和测速节点影响。请勿将 TCP 端口延迟等同于完整 HTTPS/CDN 质量评估。
