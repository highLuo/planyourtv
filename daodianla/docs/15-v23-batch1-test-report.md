# 到点啦 v2.3.0 批次1 测试报告 · PIN 安全 + 局域网家长端

> 日期 2026-11-28。范围：批次1（安全+家长端）。批次2（控制+答题+稳定）未开始。
> 设计基线：`E:/AI/ventures/deliveries/20261128-TV定时答题App调研与商机/docs/05-到点啦两端优化设计.md`。

## 1. 本批改动（源码事实）

| 文件 | 改动 |
|---|---|
| `core/PinVault.java`（新增） | PBKDF2WithHmacSHA1（60000 次迭代）+ 随机 salt + 恒定时间比较；12 位恢复码（只存哈希）；5 次失败锁 10 分钟；自写 hex 编码（兼容 minSdk 24，不用 API26 的 Base64） |
| `core/PinGuard.java`（新增） | 门面：首次启动迁移 900408/890408 → 哈希（不失效）；统一校验 + 失败锁定 + 恢复码重置 PIN |
| `core/ParentWebProtocol.java`（新增） | 局域网协议纯函数：token 恒定时间比较、same-origin 校验、命令白名单、JSON 注入防护 |
| `core/ParentWebServer.java`（新增） | ServerSocket 轻量 HTTP 服务（绑定 0.0.0.0:8790，不引入 NanoHTTPD 依赖）；6 个命令（STATUS/TAKE_OVER/STOP_TIMER/START_MANUAL/SET_CURFEW/SET_DAILY_LIMIT）；敏感命令需家长 PIN |
| `core/GuardStore.java` | 新增 10 个 key（PIN 三件套/迁移标记/失败锁定/局域网开关+token）；PIN 与 token 用 commit 落盘 |
| `ui/MainActivity.java` | 6 处 PIN 校验统一改走 PinGuard；首次启动展示一次性恢复码；设置对话框新增「局域网家长端」入口（默认关）；按持久化开关恢复服务；onDestroy 停服务 |
| `AndroidManifest.xml` | 新增 `android.permission.INTERNET`（用户已确认） |
| `app/build.gradle` | versionCode 7→8，versionName 2.2.0→2.3.0 |

## 2. 单测结果（PASS）

执行：`JAVA_HOME=/e/AI/android-sdk/jdk-17 gradle testDebugUnitTest --no-daemon -Dorg.gradle.jvmargs=-Xmx1024m`（在 ASCII 路径 `E:/AI/dao_test_tmp` 执行，规避 Windows 中文路径导致 Gradle 测试 classpath 失败）。

| 测试类 | 用例数 | 结果 |
|---|---|---|
| AppLockEngineTest | 5 | PASS |
| CoreLogicTest | 18 | PASS |
| CurfewAlarmSchedulerTest | 7 | PASS |
| CurfewEngineTest | 14 | PASS |
| ExtensionEngineTest | 8 | PASS |
| **PinVaultTest（新增）** | **10** | **PASS** |
| RevisitEngineTest | 5 | PASS |
| UsageClockEngineTest | 12 | PASS |
| VerdictV2Test | 8 | PASS |
| BuiltinQuestionBankTest | 4 | PASS |
| **ParentWebProtocolTest（新增）** | **7** | **PASS** |

**合计 98/98 PASS，0 failures / 0 errors / 0 skipped**（原 81 + 新增 17）。

## 3. 构建与 APK 核验（PASS）

| 项 | 值 | 结论 |
|---|---|---|
| 构建 | `gradle assembleRelease --no-daemon -Dorg.gradle.jvmargs=-Xmx1024m` | BUILD SUCCESSFUL |
| 产物 | `到点啦-v2.3.0-release.apk`（1.4 MB） | 已交付 |
| 包名/版本 | `com.jay.kidguard` / versionCode=8 / versionName=2.3.0 | PASS（aapt dump badging） |
| minSdk/targetSdk | 24 / 30（兼容小米9Pro Android11，未上 31+） | PASS |
| 新增权限 | `android.permission.INTERNET` | PASS（aapt 确认存在） |
| 应用名 | 到点啦 | PASS |
| 签名 | `CN=Daodian, OU=DaodianApp, O=Daodian, L=Beijing, ST=Beijing, C=CN` | PASS（apksigner verify exit=0） |
| 签名证书 SHA-256 | `9ee16ca488074ef34ce9a7d087d460622d2bdc5db380f0675956ebd4d15995db` | 与 v2.2.0 / TV 版同签名，覆盖安装兼容 |
| APK SHA-256 | `43c63d81bb36be93bb8570e4cfb011bc5565d02cdce79ed1a0aef0434345a3a9` | 留档 |

## 4. 关键行为（源码级确认，非宣称）

1. **PIN 迁移不锁死老用户**：`PinGuard.migrateIfNeeded()` 首次启动把默认 900408/890408 哈希化；`PinGuard.verify()` 已迁移走哈希、未迁移（异常回退）走旧明文常量。单测 `migrationKeepsDefaultPins` 覆盖。
2. **恢复码只显示一次**：生成时内存暂存（`LastRecoveryCode`），落盘只有哈希；关闭弹窗即 clear。重置 PIN 后作废旧码、生成新码。
3. **5 次错误锁定**：`PinVault.recordFailure()` 达 5 次写 `lockUntil=now+10min`，锁定期内失败不延长；单测覆盖边界。
4. **局域网家长端安全**：默认关闭；服务绑定 0.0.0.0:8790；URL 带 32 位随机 token；token 恒定时间比较；Origin 头必须是 `http://<本机IP>:8790` 或为空；命令白名单；6 个命令中 5 个敏感命令需家长 PIN 二次确认；响应带 `Cache-Control: no-store` / `X-Content-Type-Options: nosniff`。

## 5. 未验证项（诚实标注）

- **真机未验证**：`adb devices` 输出为空（无连接设备），以下均标 NOT_RUN，不计 PASS：PIN 迁移在真机覆盖安装后的行为、恢复码弹窗、局域网网页实际访问、5 次锁定 UI 提示、Service 保活。
- **局域网服务未做实机连通性测试**：协议层 7 个单测 PASS，但 `ServerSocket` 绑定、同 WiFi 手机浏览器访问、MIUI 防火墙/省电策略影响未实测。
- **PIN 迁移未做真机备份演练**：设计稿要求「迁移前先备份 SharedPreferences」，本批只在 JVM 单测验证逻辑，真机迁移前请用户自行备份或确认可接受（默认 PIN 不变，风险低）。

## 6. 构建环境（可复核）

- JDK：`/e/AI/android-sdk/jdk-17`（17.0.2）；Gradle 8.5（`/e/AI/tv-quiz-refs/gradle-dist/gradle-8.5`）；SDK 30/34（`/e/AI/android-sdk`）。
- 内存：首轮 `testDebugUnitTest + assembleRelease` 因物理内存不足触发 JVM native OOM（`hs_err_pid27184.log`：`native memory allocation malloc failed`）；降 `-Xmx1024m` 并分步执行后全部通过。**这是环境问题，不是代码问题**，如实记录。
- 中文路径：Gradle 测试/aapt 在中文交付目录会失败，测试与构建在 ASCII 副本 `E:/AI/dao_test_tmp` 执行；源工程保留在交付目录。

## 7. 变更指针

- 设计：`docs/05-到点啦两端优化设计.md`（§0.1 决策、§2.2 家长端方案）
- 备份：`E:/AI/dao_backup_20261128/android-src-backup/`（备份于改动前，42 MB / 39 源文件）
- 下一批：批次2（App 分组 + 单次上限 + 休息间隔；题库导入 + 多选 + 关卡 + 错题本；落盘加固 + 保活自愈）。答题规则严格不变（用户 11-20 确认）。
