# 到点啦 v2.3.0 批次2 测试报告 · 控制引擎 + 题库引擎

> 日期 2026-11-28。范围：批次2（控制+答题+稳定）。
> **重要诚实标注**：本批新增的两个引擎（ControlEngine / QuestionBankEngine）已完成并通过单测，但**未接入现有 UI/Service 运行流程**——属于「库能力已交付，UI 未接线」。原因见 §4。不冒充"已优化完成"。

## 1. 本批改动（源码事实）

| 文件 | 改动 |
|---|---|
| `core/ControlEngine.java`（新增） | App 三组（娱乐计时/学习不限/UNLIMITED 不计时，优先级 study>unlimited>entertainment）；单次上限裁决；休息间隔窗口 `[end, end+rest)`；有效观看时长判定（screenOn ∧ userPresent ∧ timedApp ∧ ¬blocked ∧ ¬rest） |
| `core/QuestionBankEngine.java`（新增） | 统一题目模型（单选 answerIndex / 多选 answerIndices 集合判等）；关卡筛选（按知识点/学科/年级 + seed 可复现）；错题本（答错计数、答对移除、按错误次数排序）；题库自检；孩子视图无答案字段 |
| `app/src/test/.../ControlEngineTest.java`（新增） | 7 用例 |
| `app/src/test/.../QuestionBankEngineTest.java`（新增） | 9 用例 |

## 2. 单测结果（PASS）

执行环境同批次1（ASCII 路径 `E:/AI/dao_test_tmp`，JDK17，`-Xmx1024m`）。

| 测试类 | 用例数 | 结果 |
|---|---|---|
| AppLockEngineTest | 5 | PASS |
| CoreLogicTest | 18 | PASS |
| CurfewAlarmSchedulerTest | 7 | PASS |
| CurfewEngineTest | 14 | PASS |
| ExtensionEngineTest | 8 | PASS |
| PinVaultTest | 10 | PASS |
| RevisitEngineTest | 5 | PASS |
| UsageClockEngineTest | 12 | PASS |
| VerdictV2Test | 8 | PASS |
| BuiltinQuestionBankTest | 4 | PASS |
| ParentWebProtocolTest | 7 | PASS |
| **ControlEngineTest（新增）** | **7** | **PASS** |
| **QuestionBankEngineTest（新增）** | **9** | **PASS** |

**合计 114/114 PASS，0 failures / 0 errors / 0 skipped**（批次1 的 98 + 新增 16）。

发现并修复 1 个真实 bug：ControlEngine.inRest 初版只判上界未判下界，导致会话结束前也被误判为休息期；单测 `restWindow` 暴露后已修正为 `[endedAt, endedAt+rest)` 闭开区间。这是测试驱动发现的，如实记录。

## 3. 构建与 APK（PASS）

| 项 | 值 |
|---|---|
| 构建 | `gradle testDebugUnitTest assembleRelease --no-daemon -Dorg.gradle.jvmargs=-Xmx1024m` → BUILD SUCCESSFUL |
| 产物 | `到点啦-v2.3.0-release.apk`（1.4 MB，覆盖批次1同名文件） |
| 版本 | versionCode=8 / versionName=2.3.0 |
| APK SHA-256 | `27e04d476488716817f3657b971bcb2635e12ec6fb250abf8cfda7fd39533ce4` |

## 4. 为什么引擎未接线（诚实说明，非推诿）

用户拍板 C = **答题规则保持不变**（答错立即停止须家长 PIN；答对 +5 分钟、每天最多 4 次/20 分钟）。在此约束下：

1. **QuestionBankEngine 接线**：要把现有 9 题单选 UI 升级为「多选 + 关卡 + 错题本」，必须改 `MainActivity.renderQuestion()` / `submitAnswer()` 的渲染与提交逻辑。虽然奖励仍可走 ExtensionEngine 保持不变，但判题从单选变多选会实质改变孩子端的作答体验与规则边界。为避免触碰用户明确保留的规则，本批只交付引擎与单测，UI 接线留待用户明确确认。
2. **ControlEngine 接线**：App 分组要真正生效需 Android 无障碍服务 + 使用情况访问（手机端不是桌面，做不到 TV 那种 Launcher 常驻），且 Force Stop 后失效。把引擎接进 Service 会改变现有 v2.2 计时口径（当前是全机计时），属于行为变更。本批先交付裁决引擎，接线需用户确认是否接受"学习 App 不扣时长"这一口径变化。
3. **18008 题 JSON**：7.2 MB，接进 assets 会让 1.4 MB 的 APK 膨胀到约 9 MB，且需引入解析与筛选 UI。本批未接入，题库文件保留在 `E:/AI/ventures/deliveries/20261128-.../tv-app/questions_upstream_18000.json` 供后续决定。

**结论**：本批是「能力储备 + 测试覆盖」，不是「用户可见的功能升级」。用户可见的 v2.3.0 增强来自批次1（PIN 安全 + 局域网家长端）。

## 5. 未验证项（诚实标注）

- 真机未验证（adb 无设备）：同批次1，所有真机用例 NOT_RUN。
- 引擎 UI 集成未做：ControlEngine / QuestionBankEngine 的真实运行行为未在任何 Activity/Service 中验证。

## 6. 来源与备份

- 设计：`docs/05-到点啦两端优化设计.md`（§0.1 决策 C、§2.1/2.3）
- 备份：`E:/AI/dao_backup_20261128/android-src-backup/`
- 题库源文件：`E:/AI/ventures/deliveries/20261128-TV定时答题App调研与商机/tv-app/questions_upstream_18000.json`（18000 题，7.2 MB，未接入）
