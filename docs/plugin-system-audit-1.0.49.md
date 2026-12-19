# UnitMind 系统排查与修复（1.0.49）

日期：2026-10-23。范围：当前根目录的插件工程（包含原有未提交修改），不是 `Generate/` 下的历史副本。
检查了构建和依赖打包、分析与生成后台任务、运行配置导出、编译/JUnit 进程、运行证据、合并和最终写入。
既有 Oracle 与运行证据回归继续作为验证基线。本轮没有修改业务项目、调用付费模型或安装插件到正在使用的 IDE。

## 发现与修复

| 问题 | 触发与影响 | 修复 | 回归 |
| --- | --- | --- | --- |
| 默认包测试路径越界 | `src/main/java/Subject.java` 没有包子目录，原 substring 起点大于终点，测试页推导路径/写入失败 | 从相对源码路径提取可为空的目录，写到 `src/test/java/SubjectTest.java`；文件名限定为 Java 简单类名 | `TestFileWriterGateTest` 默认包实际写入、非法文件名 |
| 写入模式没有完整约束 | 新目标先进入 CREATE_NEW，忽略 CANCEL；已有目标收到 CREATE_NEW 会直接覆盖内容 | 先处理 CANCEL；CREATE_NEW 遇到已有目标明确拒绝，要求选择追加或覆盖 | `TestFileWriterGateTest` 新建取消和已有文件保护 |
| 未保存编辑掩盖磁盘变化 | 编辑器保持未保存内容，验证期间磁盘文件被其他工具修改，原快照只比较编辑器文本，可能覆盖外部修改 | 同时记录编辑器有效文本和磁盘文本的独立指纹；重新合并保留两份原始锁，提交时同时核对 | `TestFileWriterGateTest` 同时保留未保存编辑和外部磁盘修改 |
| 后台结果在排队后失去会话约束 | onSuccess 检查序号后又 invokeLater，在真正更新前切换文件仍可接受旧分析/生成结果 | 所有分析、生成、Mock 和重新生成更新统一在实际 EDT 回调内核对序号、文件、结果身份及项目生命周期 | `TestCodeStateTest` 排队后换上下文、有效回调对照 |
| 生成任务与页面共享可变数据 | 初次生成、Mock 或重新生成直接修改当前 GenerationResult，编辑场景/策略不撤销这些任务；共享服务还持有 JavaParser 和生成器配置 | 后台使用独立场景、策略、告警和文件副本，每个工作流独立服务实例；输入编辑撤销旧任务；Mock 仅发布自身结果 | `TestCodeStateTest` 初次生成无文件、文件/输入/告警隔离、输入编辑撤销回调 |
| 编译/JUnit 取消遗留工作进程 | javac 中断返回环境诊断但未结束进程；版本探测中断可能缓存未知版本；JUnit 仅终止主进程 | 统一有界清理当前进程树；编译和版本探测中断保留中断标志并传播取消，清理后才离开沙箱 | `ProcessCancellationTest` 使用启动器桩和真实子进程，覆盖编译、版本探测、JUnit 取消/超时 |
| Gradle 可以导出其他模块的任务 | 显式 gradleTask 指向其他 project 的 Test 时仍接受其环境，验证条件与当前业务模块不一致 | 导出时核对 selected.project 与生产源码归属的 owner，不一致则明确拒绝 | `BuildRuntimeConfigurationIntegrationTest` 真实多模块 Gradle，包含错误模块反例 |

## 环境与验证边界

初次运行继承的 `JAVA_HOME` 指向 JDK 23，而 Gradle 8.1.1 的嵌套构建在编译导出脚本时报告 `Unsupported class file major version 67`。
这两条失败属于验证环境，本轮最终验证显式使用本机 JDK 17。生产配置保留既有 `buildJavaHome` 的显式覆盖能力，未将构建工具 JDK 强制改成业务模块 SDK。

进程树回归在本机 macOS 使用真实 shell 工作进程执行；不把这些结果表述为 Windows 上的独立执行证明。
JUnit/JaCoCo、Oracle、写入与证据验证结果仅适用于执行过的测试范围，不等于所有模型输出都正确。
本轮不以源码审查替代 IDE 多版本 Plugin Verifier 或用户业务项目的实际操作。

本次纯规则初稿扫描覆盖 14 个开源仓库的 129 个方法，129 个全部编译并进入运行，78 个目标的全部生成测试通过，51 个目标仍有运行失败。
典型原因是参数之间的长度/偏移约束、编码字符串的合法值、构造后对象状态、依赖 fixture，以及异常预期。
这些结果属于初稿质量，不属于最终运行门禁通过的交付结果；失败初稿仍需后续修复与完整执行。
扫描没有启用真实模型，不能据此推断带模型修复后的成功率。明细保存于 `build/reports/unitmind/oss-rule-sweep.md`，最终检查点会另外保留副本。

## 验证记录

- 初始全量检查点：688 项，2 项 Gradle 导出失败，原因是上文 JDK 环境；详细结果保存于 `build/reports/verification-1.0.49/initial-baseline.json`。
- 最终定向回归：39 项通过，失败、错误和跳过均为 0，包括新增 11 项测试。
- 最终全量回归：**699 项通过，失败 0、错误 0、跳过 0**，随后 `buildPlugin` 成功。定向与全量是不同检查点，用例数不相加。
- 验证命令：在 `JAVA_HOME` 指向本机 JDK 17 时执行 `./gradlew test buildPlugin --console=plain`。普通测试不包含付费真实 API 评测。
- 304 个源码、资源、测试及构建配置文件的摘要在定向测试、最终全量测试和打包之间保持一致。摘要清单保存于 `build/reports/verification-1.0.49/tested-source-hashes.json`。
- 发行包：`build/distributions/UnitMind-1.0.49.zip`，23,964,806 字节；SHA-256：`c0caa78a7a6d512a18949aff2b4d323afcd455ac7429f18065e9f3ac3ea77bb3`。
- 包内版本已核对为 1.0.49，五个关键实现类及 Gradle 模块归属检查均存在；两套 Mockito 资源的十个 JAR 与内置 SHA-256 索引一致。插件 classpath 未混入 Mockito/Byte Buddy/Spring/Kotlin stdlib 独立 JAR，也未捆绑 Spring/Kotlin class。
- 完整测试、源码摘要和发行包核验记录：`build/reports/verification-1.0.49/summary.json`；初始、定向和最终 XML 结果分别保留。开源初稿扫描副本保存于同目录 `oss-rule-sweep.md`。

安装包尚未安装到用户 IDE。需要安装 1.0.49 并重新加载插件或重启 IDEA，修复才会在实际 IDE 会话生效。
