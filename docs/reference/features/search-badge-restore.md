> 归档说明：本 SPEC 原冻结于 `.ai/search-badge-restore/SPEC.md`（commit `10f15c2`，冻结后内容未改），随 v0.12.1 发布归档到 `docs/reference/features/`。

# SPEC: 搜索结果「合集」角标 + 返回恢复搜索状态（v1）

- 任务来源：用户消息 2026-12-02（两个优化）
- 级别：**L2**（理由：`core` 新增模型/契约 + `data` 映射与仓储实现 + `app` UI 跨 3 模块、新增单测；人可推翻）
- 状态：draft → 用户已就两个关键取舍拍板（2026-12-02）：**角标只标合集（单集不显示）**、**允许滚动到可见行才预请求（24h 缓存）**

## 1. 目标（一句话）

搜索结果的每一行能一眼看出是不是「合集」（多 P 视频 / B 站 season 合集），并且从播放页或合集页返回搜索页时，关键词、结果列表、滚动位置、已解析角标全部保持，不再回到「搜索前」的空状态。

## 2. 验收标准（AC，必须可观察、可验证；实现开始后冻结）

| # | 验收标准（用户可观察的行为/结果） | 验证方式（命令 / 测试名 / 手工步骤） | 状态 |
| --- | --- | --- | --- |
| AC1 | 搜索关键词后，结果中**多 P 视频**（如 `BV1o6k4YUEeX`，100 P）与 **season 合集**的行，在元信息行显示「合集」小标签；普通单集视频**不显示**任何类型标签 | 单元测试：`BiliMapper.videoKind` 三态 + `getVideoKind` 仓储；真机：搜索「小酒馆经典民谣」→ `uiautomator dump` 断言含「合集」且单集行无标签；截图 | 未验证 |
| AC2 | 角标是**渐进**出现的：列表先渲染，滚动到可见行才为这些行请求类型；单行解析失败/超时只表现为该行无角标，**不阻塞列表、不弹错误、不崩溃**，搜索与点击继续可用 | 真机：断网后搜索 → 列表正常、无角标、无崩溃/Toast；恢复网络后重搜 → 角标出现；`logcat` 无 `FATAL/Exception` | 未验证 |
| AC3 | **点击语义不变**：点合集结果 → 进入「合集」页（标题 / N 首 / 播放全部 / 添加到歌单）；点单集 → 直接进入播放；类型解析失败时保持旧兜底（Toast「合集解析失败，已按单曲播放」+ 播放该单曲） | 真机：分别点击合集行与单集行，`uiautomator dump`/截图断言；断网点击回归兜底 | 未验证 |
| AC4 | 搜索 → 点某条结果播放 → 返回：搜索页仍显示原关键词、原结果列表、**原滚动位置**、已解析的「合集」角标；**不再出现骨架屏、不重新搜索**（结果与返回前一致） | 真机：搜索 → 滚动 → 播放 → 返回；截图对比返回前/后 + `uiautomator dump` 断言关键词与结果行仍在 | 未验证 |
| AC5 | 搜索 → 点合集行进入合集页 → 返回：恢复效果同 AC4（关键词/结果/滚动/角标都在） | 真机：同上，返回后断言 | 未验证 |
| AC6 | 状态恢复后再次输入**新关键词**搜索：旧结果与旧角标被清除，新结果与新角标正确渲染；再播放再返回仍保留新结果 | 真机：恢复态输入新关键词 → 断言列表替换、无旧角标串行；`adb logcat` 无异常 | 未验证 |
| AC7 | 非目标回归：FULL 门禁 exit 0；既有合集映射/仓储单测（15 个）全绿；`library.json` schema、依赖、CI 配置均无改动；其他列表（首页/排行/历史/收藏夹/歌单等）视觉与行为不变（`TrackRow` 新参数默认 null） | `VALIDATION_FULL`（见 recon §1）exit 0 + `git diff 1867041..HEAD --stat` 审查 + 真机抽查一处其他列表 | 未验证 |

补充约定（实现细节，不单独占 AC）：
- 「合集」判定与现有 `getVideoCollection` 完全一致：season（`sections[].episodes[]` 去空去重 > 1 或 `ep_count` > 1）优先，其次 `pages[] > 1`，否则单集。
- 角标只在前述「合集」行显示，文案固定为「合集」；**不显示集数**（用户 2026-12-02 选择）。
- 预请求只针对**滚动到可见的结果行**触发，同一 BV 只请求一次（进程内去重 + 24h 接口缓存）。
- 恢复范围：关键词输入框、已提交关键词、结果列表、滚动位置、已解析角标；不恢复瞬时状态（loading/error/行内解析中动画）。

## 3. 非目标（明确不做）

- 不显示「合集 · N 集/P」数量（用户选择只标合集）。
- 不改点击解析流程（不把角标结果用于跳过点击时的 `getVideoCollection`）。
- 不给首页/排行榜/历史/收藏夹/稍后再看/UP 主页等其他列表加角标。
- 不做搜索分页 / 加载更多；不做搜索历史跨设备同步。
- 不新增/升级依赖，不改 Gradle/CI 配置默认值，不改任何持久化 schema。
- 不承诺「进程被系统杀死后重新进入 App 自动回到搜索页」的端到端行为（`rememberSaveable` 提供的能力作为附加收益，不在 AC 内强制验证）。

## 4. 约束与现状

- 模块依赖：`app → core/data/playback/lyrics`，`data → core`，`core` 不得依赖 Android。
- 映射集中在 `data/src/main/java/com/bbplayer/android/data/BiliModels.kt`（纯函数、可单测、不联网），单测 fixture 见 `data/src/test/java/.../BiliVideoCollectionMapperTest.kt` + `ContentTestFixtures.kt`。
- 搜索接口实测无合集字段（2026-12-02 抓包）；唯一稳定来源是 `/x/web-interface/view`（24h 缓存，未命中 350ms 节流）。
- `SearchScreen` 状态当前全部为 `remember`；NavHost 2.9.8 用 `SaveableStateProvider` 包裹 back stack entry → `rememberSaveable` 可跨导航恢复。
- 先例：`BiliMapper.videoCollection()`、`BiliMusicRepository.getVideoCollection()`、`TrackRow`/`SaltPill`、`Nu` 无 ViewModel 使用先例（本次不引入 ViewModel，用 rememberSaveable + Saver）。
- 验证命令、环境变量、真机序列见 `.ai/search-badge-restore/recon.md §1`。

## 5. 接口与契约（如涉及）

新增（core，向后兼容，默认实现保证既有测试假实现无需改动）：

```kotlin
// core/src/main/java/com/bbplayer/android/core/model/VideoKind.kt
@Serializable
enum class VideoKind {
    SINGLE,      // 普通单视频（1 P 且不属于多集合集）
    MULTI_PAGE,  // 多 P 视频（同一 BV 多个分 P）
    SEASON,      // B 站「合集」/ season（每集独立 BV）
}

// core/src/main/java/com/bbplayer/android/core/contracts/Contracts.kt · MusicRepository
/**
 * 轻量「视频类型」判定：只读一次 `/x/web-interface/view`（24h 缓存），不做 season 兜底分页。
 * 默认返回 null（未知），既有测试假实现无需改动。
 */
suspend fun getVideoKind(bvid: String): Result<VideoKind?> = Result.success(null)
```

- 语义：正常视频返回 `success(kind)`（含 `SINGLE`）；网络/接口错误返回 `Result.failure(AppException)`；空 bvid 返回 failure（文案「视频ID不能为空」）；默认实现返回 `success(null)` 仅表示「未实现/未知」，UI 视为无角标。
- data 实现：`BiliMapper.videoKind(view): VideoKind` 纯函数 + `BiliMusicRepository.getVideoKind()`；`BiliMapper.videoCollection()` 重构为复用 `videoKind()` 的分支实现，**输入输出行为必须与重构前完全一致**（既有 15 个合集单测是门禁）。
- app：`SearchScreen` 会话状态改为 `SearchUiState`（`@Serializable`）+ `Saver<SearchUiState, String>`（JSON）；`TrackRow` 新增可选参数 `badge: String? = null`（默认 null 时视觉零变化）。
- 调用方：`SearchScreen`（唯一调用 `getVideoKind` 的 UI）；`MusicRepository` 其他实现/假实现无需改动（默认方法）。
- 无本地持久化 schema 变更；无对外 API/文档需要同步（内部契约）。

## 6. 风险与人工门禁

| 风险 | 影响面 | 缓解方式 | 需要人决定？ |
| --- | --- | --- | --- |
| 每行一次 `view` 请求：弱网变慢 / 触发 B 站风控 | 搜索体验、账号安全 | 只在可见行请求；进程内去重；24h 缓存；350ms 全局节流；失败静默；点击主流程不变 | 否（用户 2026-12-02 已同意） |
| 会话状态存入 Bundle 体积 | 进程重建 / 导航恢复 | 只保存 20 条 `Track` JSON（约 <20KB，binder 上限 1MB）；Saver 单测覆盖 roundtrip | 否 |
| 恢复后 `LaunchedEffect` 重跑导致重复请求/闪骨架 | 需求 2 体验 | `completedRequestId` 守卫；中断场景（requestId != completed）才重搜 | 否 |
| `videoCollection` 重构改变既有判定 | 合集功能回归 | `videoKind` 严格按原判定顺序；既有 15 个单测必须全绿 | 否 |
| 真机网络/账号态差异 | 验收 | 匿名状态真机验证；断网路径手工验证 | 否 |

## 7. 待确认问题（阻塞项）

| # | 问题 | 需要谁回答 | 若无人回答，默认假设 |
| --- | --- | --- | --- |
| — | 无（两个关键取舍已由用户拍板：只标合集 / 允许可见行预请求） | — | — |

## 8. 变更记录

| 版本 | 日期 | 变更内容（old → new） | 确认人 |
| --- | --- | --- | --- |
| v1 | 2026-12-02 | 初稿；依据用户答复：角标只标合集（不带集数）、允许滚动可见行预请求（24h 缓存） | 用户（选项确认） |
