# 回复语言跟随对方

只修改当前工作区的 Android 端。App、悬浮窗、设置、按钮、意图与风险说明继续中文；不新增界面语言切换。

## 检测与回退

- `jev/ReplyLanguage.kt` 的 `replyPeerMessages` 先筛选 `side == "other"`，忽略空白、纯表情、图片等占位文本、纯链接/数字，再取最近三条。自己发出的中文和知识库均不参与检测。
- `detectReplyLanguage` 以最新有效文本为准。汉字至少占字母的一半时选择 `zh`（简繁统一；含日语假名/韩文不按中文判断）。拉丁文字使用英/波/捷/匈的小词表；至少命中两个词、覆盖至少一半词语、领先其他词表至少两个命中，才采用本地结果。比较时使用 NFC，不改变传给模型或展示的原文。
- 本地无法确定时，现有起草请求同时识别语言并输出 `reply_language`，支持合法语言简码/BCP-47；模型也不确定则必须返回 `zh` 并起草三条中文。无新增运行时包、JNI、翻译 API 或额外模型请求。
- 空白、纯表情/图片不改变上次成功语言，没有记录则 `zh`。记录仅存在无障碍服务内存，按 App 包名和会话标题隔离，最多保留 64 个会话；无标题不缓存，服务重启后重新检测。
- 设置 → 分析的「回复跟随对方语言」默认开启；关闭时默认 `zh`，不覆盖已记住的语言。悬浮窗的手动选择优先于该默认设置。现有接口地址、密钥、模型的配置及迁移不变。

## 悬浮窗手动选择

候选回复标题下新增「回复语言」选择器，在现有面板内展开两行选项：默认、中文、英语、波兰语、捷克语、匈牙利语。所有选项和说明仍用中文，不新增窗口、不唤起键盘。

- 「默认」按设置显示为「默认（跟随对方）」或「默认（中文）」。手动指定语言后，三条候选都必须用选定语言，自己和对方消息的语言都不能覆盖它。
- 选择后立即移除旧候选及填入回调，保留本次意图/风险判断，只重跑起草和候选排序；生成期间禁用选择器。
- 手动选择在当前会话后续消息中继续生效，切换 App 或会话标题后恢复默认。选择只在服务内存保存，不覆盖自动检测的语言记忆；选回默认可恢复原来的自动行为。
- 使用请求版本排除过期响应；起草比判断先完成时，等待同一次判断后再显示候选。

## 起草、排序和填入

`jev/ReplyClient.kt` 是实际生成入口，调用 `jev/ReplyDraft.kt` 组装提示词并解析内部 JSON：

```json
{
  "reply_language": "pl",
  "replies": [
    {"text": "Jasne, jutro pogadamy.", "chinese_translation": "好，明天再聊。"},
    {"text": "Dobrze, czekam na telefon.", "chinese_translation": "好，我等你的电话。"},
    {"text": "Jutro będzie dobrze.", "chinese_translation": "明天就好了。"}
  ]
}
```

提示词约束三条 `text` 使用同一目标语言，口语化、不总结、不客套、不三段式，不在原文里夹带翻译或语言说明，不编造知识库/上下文外的事实。外语允许一两句，避免中文 40 字限制生硬截短外语。

每条外语候选必须在独立的 `chinese_translation` 字段提供简体中文对照，忠实保留原文的语气、否定、时间、数字及承诺。对照与原文同一次请求生成，无新增翻译接口或额外请求。中文回复该字段可为空，解析后不显示重复对照。

无效 JSON、候选数量不是三条、空候选、语言字段不符、本地可确定的正文语言不符，或外语候选缺少有效中文对照时，沿用悬浮窗原有中文错误提示，不把错误当回复，也不补中文占位句。对照字段检查为非空字符串且包含汉字，语义是否忠实仍依赖模型；离线测试不代表真实模型语言或翻译质量验收。

`JevQuestions.buildState` 和 `rankQuestion` 保留原文；七道判断题的英文 instructions 不变。`JudgeClient` 只把候选 `text` 送去排序，随后按候选索引把原文与对照成对排序，即使两条原文一样也不会错配。`OverlayController.replyCard` 先显示原文，再以较小字号显示「中文对照：……」，但复制和填入回调仍只接收 `r.text`。`ChatCaptureService.setTextRaw` / 剪贴板粘贴不拼接中文、不转写重音字母、不发送。无障碍适配器、节点解析与 OCR 引擎未修改。

## 文件与测试

- 新增 `app/src/main/java/com/jev/probe/jev/ReplyLanguage.kt`、`ReplyDraft.kt`：检测、会话记忆、起草约束、原文解析。
- 修改同目录 `ReplyClient.kt`、`JevClient.kt` 和 `capture/ChatCaptureService.kt`：接入生成、透传会话标识、跨次分析保留语言。
- 修改 `core/Prefs.kt`、`SettingsActivity.kt`：一个默认开启的中文开关。
- 修改 `overlay/OverlayController.kt`：候选区域内的语言选择器及只刷新候选的加载状态；服务层传入本次选择并丢弃过期显示结果。
- 修改 `core/ChatModels.kt`、`jev/ReplyDraft.kt`、`ReplyClient.kt`、`JudgeClient.kt`：候选原文和中文对照分字段保存、生成、校验与成对排序；悬浮窗对照只展示，不进入复制/填入。
- `JevQuestions.kt`、`tools/jev/questions.py`、`tools/jev/TASK.md`：将“保留中文”说明更正为“保留原语言”，不重写判断题。
- `app/build.gradle.kts` 仅新增 JUnit 与 JVM JSON 测试依赖；`app/src/test/java/com/jev/probe/jev/` 覆盖五种语言、简繁/重音、混合语言、本人消息干扰、回退、会话隔离、开关、候选校验、Unicode 和排序 state 原文。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain
```

测试不调用真实模型 API。真机验收需分别用 `Can you call me tomorrow?`、`Jutro dzwonię, ok?`、`Zavolám zítra, jo?`、`Holnap hívlak, oké?`、`明天再打给你` 作为对方最新消息，确认三条回复与输入框原文语言一致、中文 UI 不变，发送仍须手动。中文 OCR 对外语截图的识别能力不在本次改动范围。

2026-09-22 本地验证（含选择器及中文对照）：`:app:testDebugUnitTest :app:assembleDebug --offline` 成功；35 项单测，0 失败、0 错误、0 跳过。覆盖语言选择及恢复默认、原文/对照字段隔离、缺失或错误对照拒绝、中文不重复显示、排序配对（含重复原文）、Unicode/空白/换行保留。未连接 Android 设备，未调用真实模型 API，对照布局、真实翻译质量及按钮操作仍需真机验收。未更新仓库内已有 release APK；构建产物为 `app/build/outputs/apk/debug/app-debug.apk`。
