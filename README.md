# YouXuanIP Android

原生 Android 版优选 IP 工具（Kotlin + Jetpack Compose）。

- 最低 Android：10（API 29）
- 官方 Cloudflare IPv4 网段拉取
- TCP 443 连通性与延迟测试
- 并发扫描、按延迟排序
- CSV 导出
- GitHub Actions 自动构建 APK

> 当前仓库先建立可持续构建的原生 Android 基础版本。与 iOS 2.9.2 的完整功能、页面和交互逐项对齐，仍需结合 IPA 的界面与实际行为继续迭代；本仓库不会把尚未实现的功能标记为已完成。

## 构建

推送到 main 或手动运行 Actions，即可在 Actions 的 Artifacts 下载 APK。推送版本标签（例如 v0.1.0）会创建 GitHub Release 并附加 APK。
