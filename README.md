# CopyCopy（安卓漫画 / 轻小说阅读器）

基于 [sui1559/Copycopy](https://github.com/sui1559/Copycopy)（Kotlin + Jetpack Compose + Material 3，MIT）二次修改的版本。

## 基于上游的修改

- **哔哩轻小说在线源**（linovelib）：首页四个区块（强推榜 / 最近更新 / 月点击榜 / 收藏榜），「最近更新」的查看更多可一路翻到全站书目（约 5500 本）。
- **图库漫画在线源**（tuku.cc）：首页最新更新 / 人气榜，漫画正文需带 Referer（图库 CDN 防盗链，已在 content client 拦截器里补上）。
- 两个来源都在「我的 → 外观与阅读偏好」里与拷贝漫画二选一，设置变更后首页自动刷新。
- **网络节点自动优选**：网络工具箱里一键测速全部预设 API / 镜像节点并自动保存最快节点。
- 性能：图片预加载按屏宽解码、阅读页用 AsyncImage 替代 SubcomposeAsyncImage、章节 HOT/API 并发竞速、漫画下载 3 路并发、图片缓存头改写。
- 崩溃日志：未捕获异常写到 `Android/data/com.purecopy.reader/files/crash/`。

## 构建

```powershell
# 需要 JDK 17 + Android SDK（platform-35 / build-tools 34）
# 项目路径必须是纯 ASCII，否则 AGP 直接拒绝编译
powershell -NoProfile -ExecutionPolicy Bypass -File build_apk.ps1
```

签名走 gradle `-Pandroid.injected.signing.*` 注入，不改项目源码。

## 许可证

上游 MIT，本仓库改动同样以 MIT 发布。
