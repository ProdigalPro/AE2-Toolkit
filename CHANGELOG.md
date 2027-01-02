# Changelog / 更新日志

## [1.0.0] - 2027-01-02

### 中文说明
- **正式发布 AE2 Toolkit（AE2 通用工具箱）v1.0.0**（Minecraft 1.21.1 / NeoForge / Applied Energistics 2 19.2+），采用 **MIT + No Capture License (MITNC-1.1)** 许可协议。
- **Neural Computing（神经算力网络，`neuralcomputing`）完整动态多方块支持**：
  - **零硬编码动态发现**：运行时自动扫描全部 `ComputeCoreBlock` 与 `CoreTier`（自动适配 Lv1 `3×3×3`、Lv2 `3×4×3`、Lv3 `5×4×5` 及未来任意新增算力核心档位与尺寸）；
  - **参数化配置**：支持自由调节散热格栅数量（强制 ≥ `minVents`）、强化玻璃观察窗、能源输入仓、冷却液输入仓与超节点互联总线；
  - **位置感知合法替换白名单**：严格遵循官方棱边校验（棱边/棱角禁止玻璃，非棱边墙面允许外壳/格栅/玻璃/能源仓/冷却液仓/超节点总线，主核心固定不可替换），并动态吸纳未来新增同类结构块；
  - **全链路集成**：建后立即调用 `revalidateNow()` 自动成型并计算超节点加成；一键拆除通过 `getShellPositions()` / `SHELL_TO_CORE` 精确锁定单座结构（绝不误拆相邻超节点多方块）；ME 诊断仪与 Jade 实时展示尺寸、算力（FLOPS/t）、温度与超节点规模。
- **3D 预览右键替换精准化**：
  - 构筑前 3D 预览右键方块替换弹窗默认锁定为 **仅此单格**，每次右键打开自动重置为单格模式，精准替换所点中的那一格方块（仍可在弹窗顶部按需切换整类替换）；同步修复单格恢复原方块时的优先级边界。
- **独立平滑多方块建造动画**：
  - 点击一键构筑关闭界面后立即启动，完全独立于目标模组自身的成型动画；
  - 服务端按「非主控自底向上逐层环扫 → 主控核心最终落位」平滑缓动放置真实方块，原子扣材、遇阻回滚、关服自动冲刷收尾；
  - 客户端同步渲染 60+ FPS 全息施工外框、自底向上平滑推进的激光扫描能量面、四角进度柱与完工脉冲环（兼容 Sodium / Iris，施工期间自动暂隐静态投影）；全部就位后再统一触发目标模组成型动画、无线 AE 自动入网与开放 API 回调。
- **龙之进化 / 沉浸工程 / AE2 更多机器深度适配**：
  - **龙之进化 (`draconicevolution`)**：能量核心（T1–T8）自动补齐全部稳定器与 3×3 高级稳定器环并建后自动激活；神龙反应堆支持参数化距离（`4–7`）与注入器位置、自动朝向校准与初始化；
  - **沉浸工程 (`immersiveengineering`)**：修复 `UnionMultiblock`（如「挖掘机-斗轮」）全 6 方向自动成型、全部 24 座多方块中文命名、构筑后投影对齐与中心旋转；
  - **AE2 更多机器 (`ae2mm`) & 原版量子环**：精确注入 `QnbFormedState` `ModelData`，构筑后与通电预览完整呈现量子链接仓、线缆与灯条。
- **ME 诊断仪 (`ae2toolkit:diagnostic_tool`)**：
  - 全网节点性能排行（平均/峰值耗时、频率、反复启停震荡、IO 吞吐、待机耗电），内置 `200 µs/tick` 预算切片；
  - 单方块与多方块右键详情页、11 条 AE2 合成卡单因果分析 + 3D 定位与 BFS 寻路指引线、P2P 隧道逻辑管理、全网样板审计与事务性批量换料（Dry-Run + 原子撤销 `/ae2toolkit pattern undo`）、Markdown + JSON 报告导出与 Jade 集成。
- **ME 多方块构筑器 (`ae2toolkit:multiblock_builder`) & 开放接口**：
  - 60 FPS 动态 3D 手持模型、真实贴图 GPU VBO 世界全息投影（兼容 Sodium / Iris / Continuity / Athena CTM）、严格无线访问点 AE 链接、18 格工具库、无线 AE 自动连网、安全一键拆除回收、6 套实时切换 UI 主题；
  - 零代码数据驱动 JSON 蓝图（`data/<ns>/ae2toolkit/multiblocks/*.json`）与 13 项线程安全 Java 开放 API（`com.ae2toolkit.api.Ae2ToolkitApi`）。

---

### English Release Notes
- **Official release of AE2 Toolkit v1.0.0** for Minecraft 1.21.1 / NeoForge / Applied Energistics 2 19.2+, licensed under **MIT + No Capture License (MITNC-1.1)**.
- **Full Dynamic Neural Computing (`neuralcomputing`) Multiblock Support**:
  - **Zero-Hardcode Dynamic Discovery**: Reflectively scans `ComputeCoreBlock` & `CoreTier` entries at runtime (automatically supporting Lv1 `3×3×3`, Lv2 `3×4×3`, Lv3 `5×4×5`, and any future tiers/sizes);
  - **Parametric Configuration**: Interactive sliders/toggles for Thermal Vents (`>= minVents`), Reinforced Glass windows, Energy Hatches, Coolant Hatches, and Supernode Interconnect Buses;
  - **Position-Aware Replacement Whitelist**: Strictly mirrors `isValidShellBlock(state, isEdge)`—edges/corners disallow glass while non-edge walls allow all shell blocks, with the Main Core fixed;
  - **End-to-End Integration**: Auto-forms via `revalidateNow()` post-build, isolates single multiblocks during One-Click Dismantle via `getShellPositions()` / `SHELL_TO_CORE` without disturbing adjacent Supernode neighbors, and exposes live compute (FLOPS/t), temperature, and Supernode stats in ME Diagnostic Tool & Jade.
- **Precise Single-Block Right-Click Replacement**:
  - Pre-Build 3D preview right-click replacement now defaults and resets to **Single Pos** on every open so only the clicked block is replaced (with optional `All Same` toggle still available in the popup header).
- **Independent Smooth Multiblock Build Animation**:
  - Starts the moment the Builder UI closes, fully independent of target mods' own formation animations;
  - Server-driven eased bottom-to-top sweep placement (controllers placed last) with upfront atomic material deduction, rollback/refund protection, and automatic flush on server stop;
  - Client-rendered 60+ FPS holographic construction wireframe, smoothly rising laser scan plane, corner progress pillars, and completion pulse ring (Sodium/Iris compatible; temporarily hides overlapping static projection), followed by neighbor updates, native multiblock formation, wireless AE auto-connect, and post-build hooks.
- **Draconic Evolution, Immersive Engineering & AE2 More Machines Enhancements**:
  - Draconic Energy Core (T1–T8) with auto-stabilizers & activation + parametric Draconic Reactor (`4–7` stabilizer distance, auto-facing & init);
  - Immersive Engineering `UnionMultiblock` 6-direction auto-formation, standardized names, centered previews, and aligned formed projections;
  - Accurate `QnbFormedState` `ModelData` rendering for AE2MM Reverse Quantum Ring and vanilla Quantum Bridge.
- **Complete ME Diagnostic Tool, ME Multiblock Builder & Open Developer API**:
  - `200 µs/tick` budgeted lag profiler, 11-rule autocrafting stuck doctor, P2P logical manager, transactional pattern batch replace with atomic undo, Markdown/JSON reports, Jade HUD, real-texture GPU VBO projections, 18-slot Tool Vault, safe One-Click Dismantle, 6 live UI themes, data-driven JSON blueprints, and 13 thread-safe Java APIs (`Ae2ToolkitApi`).
