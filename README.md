# YouXuanIP Android

原生 Android 优选 IP 工具，使用 Kotlin + Jetpack Compose。

- 最低 Android 10（API 29）
- 从 Cloudflare 官方 IPv4 列表获取网段，并生成限量候选地址进行扫描
- TCP 443 连通性与延迟测试，并发执行、按延迟排序
- 自定义 IPv4 列表测试（支持多行、逗号或粘贴包含 IP 的文本）
- 对部分可用 IP 查询国家/地区与 ISP 信息
- 收藏 IP、保存最近 100 条扫描历史
- 导出扫描结果 CSV（通过 Android 分享面板保存或发送）
- Cloudflare 下载/上传吞吐测速
- GitHub Actions 自动构建 APK

## 构建 APK

推送到 `main` 或在 Actions 中手动运行工作流，完成后在该次运行的 **Artifacts** 下载 APK。推送 `v*` 标签会创建 GitHub Release 并附加 APK。

## 当前版本说明

当前为 0.2.0 功能迭代版。扫描结果是 TCP 443 连通性与往返耗时，不等同于 HTTPS 请求延迟；归属地查询依赖第三方 IP 查询服务；Cloudflare 测速结果受当前网络与测速节点影响。与 iOS 2.9.2 的完整界面和行为仍需继续逐项对照验证，未实现部分不会标记为完成。
