[English](README.md) | **简体中文**

# Applied Energistics 2 Supergiant (Forge 版)

> **分支说明：** 本仓库（`cy-aqua/Applied-Energistics-2-Supergiant-Forge`）是基于 FormlessDragon 的 Cleanroom 移植版（`Applied-Energistics-2-Supergiant`）及上游 [AppliedEnergistics/Applied-Energistics-2](https://github.com/AppliedEnergistics/Applied-Energistics-2) 的 **Minecraft 1.12.2 Forge + GameFixerUpper (Java 21)** 适配分支，遵循 **LGPL-3.0** 协议开源（详见[开源协议](#开源协议)与 [LICENSE](LICENSE)）。
>
> **运行前置：** Minecraft 1.12.2 + Forge `14.23.5.2860` + **Java 21** + **MixinBooter** + **GameFixerUpper**。
>
> **独立安装：** 本模组**无任何强制前置模组**（无需安装 GTCEu / GTLiteCore / AppliedCompatibility 即可独立运行）。如需与依赖旧版 `appliedenergistics2` / AE2-UEL API 的模组（如 GTCEu 或 GTLiteCore）搭配使用，请同时安装 [AppliedCompatibility (Forge 版)](https://github.com/cy-aqua/AppliedCompatibility-Forge)。
>
> **注意：** 运行时模组 ID（`ae2`）已刻意保留，以确保对现有存档与附属模组的完整兼容性。

## Forge 版主要新增与修复

- **Forge 1.12.2 + Java 21 / GameFixerUpper 运行时适配：** 从 Cleanroom 完整适配至 Forge `14.23.5.2860` + GameFixerUpper，并在生产环境 `-all` shadow jar 中内嵌重定位后的 `ae2.shadow.fastutil` 8.x。
- **GregTech CEu EU P2P 通道：** 原生反射支持 `IEnergyContainer`，提供固定 5% 电压损耗、多输出端分流、单通道防重入保护，并在未安装 IC2 时自动抑制 IC2 EU P2P 注册。
- **整合包配方开关（`enableVanillaAeRecipes`）：** 新增 `AEConfig.GENERAL.enableVanillaAeRecipes`（默认 `true`）与 A/B 类配方隔离——整合包可在保留全部物品/方块 ID 及功能性机制配方的前提下，一键关闭原版 AE2 科技树配方。
- **UI 与终端修复：** 修复样板供应器选择弹窗的 Z 轴层级遮挡、样板供应器 UTF-8 / 中文显示与石英切割刀改名兼容，以及离线终端/合成稳定性问题。

---

# Applied Energistics 2 Supergiant（上游特性说明）

Applied Energistics 2 是一款围绕物质、能量以及用它们征服世界的 Minecraft 模组。

本仓库是 Applied Energistics 2 的 Minecraft 1.12.2 现代化移植版，将 AE2 的存储、网络、自动合成、终端、渲染与附属 API 系统完整适配至目标运行时。

## 自动合成

- **递归样板：** 支持输出同时作为输入之一的样板，只要整条合成链产出大于消耗（例如将中间产物回收利用），即可正常参与合成规划。
- **单请求多样板：** 当同一物品存在多份样板时，计算器会依次使用它们直到满足请求数量，无需手动拆分订单或为每个中间步骤单独编写样板。
- **缺料强制启动：** 按住 `Shift` 点击「开始」即可运行当前已具备材料的部分合成计划；ME 请求器与合成卡同样支持此选项。
- **合成依赖树：** 可在合成计划界面打开完整的依赖树，查看每一步所使用的样板与对应机器，并支持 `Shift + 左键` 在世界中高亮对应机器；还可筛选仅显示缺料分支或保存截图。
- **任务合并：** 当运行中的合成 CPU 拥有足够存储空间时，可将相同最终产物的计划合并到同一任务中；按住 `Ctrl` 则可另起独立任务。
- **计划详情：** 悬停条目可查看材料消耗、实际合成数量、样板调用次数与中间产物数量，支持按缺料数、请求量或占用百分比排序。
- **配方冲突选择：** 当多个配方产出同一物品时，编码前可自由选择具体配方。
- **合成 CPU 列表：** 支持按名称或当前产物搜索，按名称、容量、并行处理器、运行时间或任务优先级排序，以及按空闲状态和自动选择模式筛选；`Shift + 左键` 可在世界中高亮 CPU 结构，支持重命名 CPU 及从列表中指定 CPU 下发计划。

## 终端

- **置顶栏（Pins）：** `Ctrl + 点击` 可将物品固定在终端上方（最多支持 8 行 × 9 格），可选择随列表滚动或固定在顶部网格。
- **冻结显示（Freeze Display）：** 启用后，网络变动时物品保持在列表中的原位不重新排序，仅更新数量；在大型网络或高频合成期间鼠标不再跟丢目标。
- **流量追踪（Flow Tracking）：** 记录每个物品近期的输入与输出速率并在悬停时显示；流量视图仅列出近期发生流动的物品，并支持通过快捷键在世界中高亮近期发生搬运的位置。
- **JEI 集成：** 悬停物品或流体时在 Tooltip 中显示网络存量；`Ctrl + 中键` 从网络提取、`Alt + 中键` 请求合成；支持将配方填入合成终端、在 JEI 中查看存储元件内容（含已用类型、字节与每类型字节），并支持一键将缺料加入书签。
- **查看样板内容：** 悬停已编码样板并按 `P` 键即可直接查看其工作台网格或处理配方，无需放入机器。
- **样板编码访问终端（PEAT）：** 将样板编码终端与样板访问终端合二为一，编写完样板后可直接选择网络中的样板供应器上传。
- **存储管理终端：** 在同一界面集中查看并编辑所有存储元件与存储总线的内部物品、分区与优先级，支持批量分区、元件暂存区与子网总览。
- **ME 请求器（ME Requester）：** 为物品设置目标存量与单批合成量，库存低于阈值时自动触发合成，并实时显示空闲、缺料、无样板、无合成 CPU、合成中、输出中等状态；请求器终端可集中管理网络内所有请求器。
- **数量调节按钮：** 配合 `Shift`、`Ctrl` 与 `Alt` 可切换为 ±16、±64 或乘除步进，并支持算术表达式输入。

## 网络设备

- **样板供应器：** 每张样板扩展卡增加 9 个样板槽位，单屏放不下时自动分页；支持优先发往已有堆叠槽位、优先发往空槽位或仅发往空槽位，支持按类型拆分输出面；已编码样板可查重后上传至网络内指定样板供应器，且单个样板可绑定多个供应器映射。
- **样板供应器 P2P 通道：** 将样板轮流分发至多个 P2P 输出端背后的机器，适用于单机来不及处理的配方。
- **高级内存卡：** 列出网络内全部 P2P 通道，支持按类型与绑定状态筛选、批量绑定/解绑/重命名并在世界中高亮位置。
- **多输入 P2P：** FE、EU、流体、物品与样板供应器 P2P 通道均支持多输入端。
- **输出与存储总线：** ME 定量输出总线可将目标容器维持在设定数量；ME 精确总线将每个配置槽位视为固定数量；ME 阈值输出总线仅在高于或低于库存阈值时工作；矿辞总线与模组总线支持表达式过滤；ME 高级输入输出总线集输入输出于一体且可按资源类型限制。
- **接口分页：** ME 接口配置槽位可扩展至多页（每页 18 格）。
- **网络机器：** 晶体装配器内置处理器、福鲁伊克斯水晶、恩特罗注能锭、升级卡及机器配方，投入材料即可自动加工而无需样板；ME 装罐机支持填充与清空类处理样板；晶体修复器可将受损赛特斯石英与恩特罗化福鲁伊克斯母岩升级至更高阶以提升产出。
- **元件限制：** 可在元件工作台为单个存储元件设置资源总量与类型上限，元件会据此重算可用字节并在达到上限后拒收。
- **虚空元件：** 仅接收分区列表中的物品并将其销毁，可选副产物质球或奇点；便携版可通过快捷键自动拾取并销毁背包内的指定物品；便携元件工作台无需放置即可直接调整元件分区与升级。

## 工具

- **配置修改器：** 对总线配置数量执行加、减、乘、除、定值、上下限钳制与清空等批量运算。
- **优先级调谐器：** 复制、粘贴、递增或递减优先级，并一次性应用到多个目标。
- **样板修改器：** 倍增或倍减样板输入输出数量、替换原料、将物品原料转为流体、克隆目标样板或清空为空白样板，同时支持背包与样板供应器内的样板。
- **无线终端：** 磁铁卡可将附近掉落物吸入背包或直接送入网络，支持拾取与入网黑白名单；补货功能通过快捷键将消耗的物品自动从网络补回；样板编码、样板访问、存储管理与请求器终端均提供无线版本，无线通用终端可整合多个已安装终端并自由切换。

## 大型网络性能

合成计算与存储同步采用缓存与增量更新机制，随着网络规模扩大，打开终端与计算大型合成订单的耗时显著降低。

## 附属模组兼容

本分支不直接兼容依赖 1.12.2 原版 [AppliedEnergistics/Applied-Energistics-2](https://github.com/AppliedEnergistics/Applied-Energistics-2) 或 [AE2-UEL/Applied-Energistics-2](https://github.com/AE2-UEL/Applied-Energistics-2) 的附属模组。对于仅使用上述项目部分 API 的模组，[AppliedCompatibility](https://github.com/FormlessDragon/AppliedCompatibility) 提供了独立的兼容桥接层（建议与本模组搭配安装）。

## 上游项目

本项目基于 [AppliedEnergistics/Applied-Energistics-2](https://github.com/AppliedEnergistics/Applied-Energistics-2) 开发。原版 AE2 仓库仍是设计、行为、许可与署名归属的主要来源。

## 文档

* [API.md](API.md)：本分支的 API 说明
* [上游仓库](https://github.com/AppliedEnergistics/Applied-Energistics-2)

## Maven

```groovy
repositories {
    maven { url 'https://jitpack.io' }
}

dependencies {
    implementation "com.github.FormlessDragon:Applied-Energistics-2-Supergiant:v1.1.1:dev"
}
```

## 集成与参考项目

* [Lapis256/AE2ToggleableViewCell](https://github.com/Lapis256/AE2ToggleableViewCell/tree/1.21.1)：集成可切换视角元件特性（MIT 协议）。
* [Mari023/AE2WirelessTerminalLibrary](https://github.com/Mari023/AE2WirelessTerminalLibrary)：集成 AE2WTL 无线终端行为（MIT 协议；纹理遵循上游声明）。
* [NovaEngineering-Source/AE2CT-Legacy](https://github.com/NovaEngineering-Source/AE2CT-Legacy)：集成 AE2CT-Legacy（LGPL-3.0 协议）。
* [GlodBlock/ExtendedAE](https://github.com/GlodBlock/ExtendedAE)：将部分 EAE 机器、工具、配方、GUI 与资源移植至 `ae2` 命名空间（LGPL-3.0 协议）。
* [GlodBlock/AE2 Network Analyser](https://github.com/GlodBlock/ExtendedAE/tree/analyser/1.21.1-neoforge)：集成 AE2 网络分析器（LGPL-3.0 协议）。
* [pedroksl/AdvancedAE](https://github.com/pedroksl/AdvancedAE)：将部分 AdvancedAE 部件、配方、GUI 与行为移植至 `ae2` 命名空间（LGPL-3.0 协议）。
* [AlmostReliable/merequester](https://github.com/AlmostReliable/merequester)：集成 ME 请求器（LGPL-3.0 协议）。
* [62832/MEGACells](https://github.com/62832/MEGACells)：集成便携元件工作台资源（CC BY-NC-SA 3.0 协议）。
* [yuuki1293/AE2PatternEncodingAccessTerminal](https://github.com/yuuki1293/AE2PatternEncodingAccessTerminal)：集成 AE2PatternEncodingAccessTerminal 代码与资源（MIT 协议）。
* [Aedial/DiskTerminal](https://github.com/Aedial/DiskTerminal)：深度参考其实现（MIT 协议）。

## 开源协议

* Applied Energistics 2 API
  * (c) 2013 - 2020 AlgorithmX2 et al
  * [![License](https://img.shields.io/badge/License-MIT-red.svg?style=flat-square)](http://opensource.org/licenses/MIT)
* Applied Energistics 2
  * (c) 2013 - 2020 AlgorithmX2 et al
  * [![License](https://img.shields.io/badge/License-LGPLv3-blue.svg?style=flat-square)](LICENSE)
* 纹理与模型（Textures and Models）
  * (c) 2020, [Ridanisaurus Rid](https://github.com/Ridanisaurus/), © 2013 - 2020 AlgorithmX2 et al
  * [![License](https://img.shields.io/badge/License-CC%20BY--NC--SA%203.0-yellow.svg?style=flat-square)](https://creativecommons.org/licenses/by-nc-sa/3.0/)
* 文本与翻译（Text and Translations）
  * [![License](https://img.shields.io/badge/License-No%20Restriction-green.svg?style=flat-square)](https://creativecommons.org/publicdomain/zero/1.0/)

## 致谢

感谢 Team Applied Energistics、AlgorithmX2、上游 AE2 贡献者，以及所有参与原项目开发的成员：
[AppliedEnergistics/Applied-Energistics-2](https://github.com/AppliedEnergistics/Applied-Energistics-2)。
