  CraftEngine 配置集成指南

  1. 必需的行为类型注册

  ChoTenFuns 在启动时向 CraftEngine 注册了以下行为类型，你需要在 CE 方块定义中引用它们：

  ┌───────────────────────────┬────────────────────────────┬─────────────────┐
  │         行为类型          │            用途            │    是否 tick    │
  ├───────────────────────────┼────────────────────────────┼─────────────────┤
  │ chotenfun:power_node      │ 电力网络节点               │ ❌ 否（拓扑型） │
  ├───────────────────────────┼────────────────────────────┼─────────────────┤
  │ chotenfun:machine         │ 电力机器                   │ ✅ 是           │
  ├───────────────────────────┼────────────────────────────┼─────────────────┤
  │ chotenfun:cargo           │ 物流节点（自动推导类别）   │ 视类别          │
  ├───────────────────────────┼────────────────────────────┼─────────────────┤
  │ chotenfun:cargo_hub       │ 物流货运中心               │ ❌ 否           │
  ├───────────────────────────┼────────────────────────────┼─────────────────┤
  │ chotenfun:cargo_link      │ 物流连接（桥/注入器/终端） │ ❌ 否           │
  ├───────────────────────────┼────────────────────────────┼─────────────────┤
  │ chotenfun:cargo_transport │ 物流传输器                 │ ✅ 是           │
  ├───────────────────────────┼────────────────────────────┼─────────────────┤
  │ chotenfun:cargo_storage   │ 物流储存单元               │ 视变体          │
  ├───────────────────────────┼────────────────────────────┼─────────────────┤
  │ chotenfun:cargo_machine   │ 物流加工机                 │ ✅ 是           │
  └───────────────────────────┴────────────────────────────┴─────────────────┘

  2. CraftEngine 方块配置示例

  在你的 CraftEngine 配置目录 plugins/CraftEngine/blocks/ 下创建或修改 .yml 文件：

  2.1 电力机器方块

  # plugins/CraftEngine/blocks/machines.yml
  electric_furnace_block:
    # --- CE 基础配置 ---
    material: furnace              # 基础材质
    display-name: "<#c2a06a>电炉"

    # --- CE 模型/纹理（如果用自定义模型）---
    # item-model: "namespace:item/electric_furnace"
    # block-model: "namespace:block/electric_furnace"

    # --- ChoTenFuns 行为绑定 ---
    behavior:
      type: chotenfun:machine
      machine: electric_furnace      # 对应 plugins/ChoTenFuns/machines/*.yml 中的机器 id

      # 可选: 电力网络角色（默认 consumer）
      node_type: consumer            # consumer/generator/capacitor/hub/none

      # 可选: 电力连接距离（默认读 config.yml 的 power.default-power-distance）
      power_distance: 8

  coal_generator_block:
    material: blast_furnace
    display-name: "<#9a9aa2>燃煤发电机"
    behavior:
      type: chotenfun:machine
      machine: coal_generator        # 对应 machines/generators/basic.yml 中的 coal_generator
      node_type: generator           # 发电机角色
      power_distance: 8

  2.2 纯电力节点（不是机器）

  # plugins/CraftEngine/blocks/power.yml
  power_hub_block:
    material: beacon
    display-name: "<#6fb3b0>电力中枢"
    behavior:
      type: chotenfun:power_node
      node_type: hub                 # 必须：hub/basic_connector/generator/capacitor/consumer
      power_distance: 8

      # 仅 generator 需要
      # generation_rate: 20          # B/tick 注入电网

      # 仅 capacitor 需要
      # energy_capacity: 50000       # B 额外电池容量

  power_connector_block:
    material: lightning_rod
    display-name: "<#9a9aa2>电力连接器"
    behavior:
      type: chotenfun:power_node
      node_type: basic_connector
      power_distance: 16             # 连接器可以更远

  energy_capacitor_block:
    material: battery_block          # 假设你有自定义材质
    display-name: "<#d6c68a>储能电池"
    behavior:
      type: chotenfun:power_node
      node_type: capacitor
      power_distance: 8
      energy_capacity: 100000        # 给网络增加 10 万 B 容量

  2.3 物流节点方块

  # plugins/CraftEngine/blocks/cargo.yml
  cargo_hub_block:
    material: chest
    display-name: "<#6fb3b0>货运中心"
    behavior:
      type: chotenfun:cargo_hub      # 或用 chotenfun:cargo + cargo-type: hub
      cargo: cargo_hub               # 对应 plugins/ChoTenFuns/cargo/*.yml 中的 id
      link-distance: 8               # 可选：覆盖定义中的距离

  cargo_terminal_block:
    material: barrel
    display-name: "<#9a9aa2>物流终端"
    behavior:
      type: chotenfun:cargo_link     # 终端属于 link 类别（不 tick）
      cargo: cargo_terminal

  point_transport_block:
    material: hopper
    display-name: "<#c2a06a>点对点传输器"
    behavior:
      type: chotenfun:cargo_transport
      cargo: cargo_point_transport   # 对应 cargo/transports.yml 中的定义
      link-distance: 8

  storage_unit_block:
    material: shulker_box
    display-name: "<#6d6d76>储存单元"
    behavior:
      type: chotenfun:cargo_storage
      cargo: cargo_unit              # 对应 cargo/units.yml 中的定义

  3. ChoTenFuns 插件配置

  修改 plugins/ChoTenFuns/config.yml：

  # 电力系统配置
  power:
    enabled: true                    # 是否启用电力系统
    default-power-distance: 8        # 默认连接距离（方块未指定时回退）
    recompute-period: 20             # 拓扑重算周期（tick），改小会增加 CPU 开销
    hub-base-capacity: 10000         # 中枢基础容量（B）

  # 物流系统配置（如有）
  cargo:
    tick-period: 20                  # 物流 tick 周期

  # 外部物品源（ItemBridge）
  external-items:
    enabled: true                    # 是否启用第三方物品库集成
    priority:                        # 裸 ID 回退查找顺序
      - craftengine
      - itemsadder
      - oraxen

  # 开发模式（生产环境建议关闭）
  dev-mode: false

  4. 完整部署流程

  # 1. 确保依赖已安装
  plugins/
  ├── CraftEngine.jar              # 必需
  ├── PlaceholderAPI.jar           # 可选（用于占位符）
  └── ChoTenFuns-0.0.1-Premium.jar # 本插件

  # 2. 配置 CraftEngine 方块（在 CE 配置里引用 chotenfun:* 行为）
  plugins/CraftEngine/blocks/
  ├── machines.yml                 # 添加 behavior: type: chotenfun:machine
  ├── power.yml                    # 添加 behavior: type: chotenfun:power_node
  └── cargo.yml                    # 添加 behavior: type: chotenfun:cargo_*

  # 3. 启动服务器（首次启动会释放内置定义到 ChoTenFuns 目录）
  ./start.sh

  # 4. 检查日志
  tail -f logs/latest.log | grep -i "chotenfun\|craftengine"
  # 应看到：
  # [ChoTenFuns] Registering behavior type: chotenfun:machine
  # [ChoTenFuns] Registering behavior type: chotenfun:power_node
  # [ChoTenFuns] Registering behavior type: chotenfun:cargo_hub
  # [CraftEngine] Loaded block: electric_furnace_block

  # 5. 游戏内验证
  /ctf                             # 显示插件信息
  /ctfmenu list                    # 列出所有菜单
  /ctfdebug dump machines          # 查看已注册机器
  /ctfdebug dump cargo             # 查看物流节点

  # 6. 测试方块
  # 给自己一个 CE 方块（由 CE 提供）
  /ce give <player> electric_furnace_block
  # 放置后右键打开机器界面，应显示 ChoTenFuns 的机器 GUI

  5. 常见问题排查

  Q: 方块放置后右键无反应

  # 检查行为类型是否正确注册
  grep "Registering behavior type" logs/latest.log

  # 检查 CE 是否识别到行为
  grep "chotenfun:" plugins/CraftEngine/blocks/*.yml

  # 检查机器定义是否加载
  ls plugins/ChoTenFuns/machines/
  /ctfdebug dump machines

  Q: 电力网络不工作

  # config.yml 确认已启用
  power:
    enabled: true  # 必须为 true

  # CE 方块配置必须有 node_type
  behavior:
    type: chotenfun:power_node
    node_type: hub  # 不能省略

  Q: 物流节点连接不上

  # 检查距离（两个节点的 link-distance 取较小值）
  # 节点 A: link-distance: 8
  # 节点 B: link-distance: 16
  # 实际连接距离 = min(8, 16) = 8

  # 检查是否在同一世界（跨世界永不连接）
  /ctfdebug dump cargo  # 查看网络拓扑

  # 手动触发重算
  /ctf reload

  6. 性能优化建议

  # config.yml 生产环境调优
  power:
    recompute-period: 40           # 大型服务器可改为 40-60（降低 CPU）

  cargo:
    tick-period: 20                # 保持 20（1 秒），不建议改小

  dev-mode: false                  # 生产环境务必关闭

  7. 目录结构总览

  plugins/
  ├── CraftEngine/
  │   └── blocks/
  │       ├── machines.yml         # 你的配置：引用 chotenfun:machine
  │       ├── power.yml            # 你的配置：引用 chotenfun:power_node
  │       └── cargo.yml            # 你的配置：引用 chotenfun:cargo_*
  │
  └── ChoTenFuns/
      ├── config.yml               # 插件主配置
      ├── machines/                # 机器定义（插件提供）
      │   ├── electric.yml
      │   ├── generators/
      │   │   └── basic.yml
      │   └── processing/
      │       └── advanced.yml
      ├── cargo/                   # 物流定义（插件提供）
      │   ├── core.yml
      │   ├── units.yml
      │   └── transports.yml
      ├── menus/                   # 菜单界面
      └── recipes/                 # 配方

  关键点：CraftEngine 配置文件里写 behavior: type: chotenfun:xxx，ChoTenFuns 目录里的 yml
  是机器/物流的内容定义。两者通过 machine: id 或 cargo: id 关联。